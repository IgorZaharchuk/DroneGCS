#!/usr/bin/env python3
"""Authenticated HTTPS dashboard and guarded Start/Stop controller for A10."""
import argparse,base64,csv,hmac,json,os,re,signal,ssl,subprocess,time
from datetime import datetime,timezone
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse
ROOT=Path("/home/ubuntu/dronegcs-work"); REPO=Path("/home/ubuntu/DroneGCS")
LAUNCHER=REPO/"yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py"; ACTIVATE=ROOT/"activate.sh"
RUN=ROOT/"run"; LOGS=ROOT/"logs"; PID=RUN/"training-panel-training.pid"; LOG=LOGS/"training-panel-training.log"
PAGE=r"""<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>DroneGCS A10</title><style>body{background:#0b1220;color:#e8eef8;font:15px system-ui;max-width:950px;margin:25px auto;padding:0 12px}.c{background:#172438;border:1px solid #30435c;border-radius:12px;padding:15px;margin:12px 0}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px}.v{font-size:21px;font-weight:bold}button{padding:12px 18px;border:0;border-radius:8px;margin:4px;background:#24734e;color:white;font-weight:bold}.stop{background:#a33}pre{white-space:pre-wrap;overflow-wrap:anywhere;max-height:400px;overflow:auto}small{color:#9aabc2}</style><h2>DroneGCS · A10 Training</h2><small>Защищённая панель · обновление каждые 5 секунд</small><section class=c><button id=s onclick="act('start')">Старт обучения</button><button class=stop id=t onclick="act('stop')">Стоп обучения</button><p id=m>Подключение…</p><small>Стоп отправляет SIGINT и ждёт штатного выхода до 180 секунд; принудительное завершение не выполняется.</small></section><div class=grid id=c></div><section class=c><b>Метрики</b><pre id=metrics>—</pre></section><section class=c><b>Журнал</b><pre id=log>—</pre></section><script>async function act(a){if(a==='stop'&&!confirm('Остановить обучение?'))return;document.querySelectorAll('button').forEach(b=>b.disabled=true);try{let r=await fetch('/api/action',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action:a})}),d=await r.json();m.textContent=d.message||d.error}catch(e){m.textContent=e.message}refresh()}async function refresh(){try{let r=await fetch('/api/status',{cache:'no-store'}),d=await r.json();c.innerHTML=[['Состояние',d.p.running?'РАБОТАЕТ':'ОСТАНОВЛЕНО'],['PID',d.p.pid||'—'],['Epoch',d.epoch],['GPU',d.g.name||'—'],['GPU load',d.g.util==null?'—':d.g.util+'%'],['Температура',d.g.temp==null?'—':d.g.temp+' °C'],['VRAM',d.g.mem||'—'],['RAM',d.ram]].map(x=>'<div class=c><small>'+x[0]+'</small><div class=v>'+x[1]+'</div></div>').join('');metrics.textContent=(d.metrics.available?('TRAINING METRICS\\nCSV: '+d.metrics.source+'\\nОбновлён: '+d.metrics.updated+'\\nEpoch: '+d.metrics.epoch+'\\n'+Object.entries(d.metrics.training.values).map(([k,v])=>k+': '+(Number.isFinite(v)?v.toFixed(5):v)).join('\\n')):'TRAINING METRICS\\nresults.csv пока не найден или ещё пуст.')+'\\n\\nPER-EPOCH VALIDATION\\n'+d.metrics.validation.reason+'\\n\\nFULL VALIDATION (FINAL)\\n'+(d.full_validation.available?('JSON: '+d.full_validation.source+'\\nОбновлён: '+d.full_validation.updated_utc+'\\nCheckpoint: '+d.full_validation.checkpoint+'\\nImage size: '+d.full_validation.imgsz+'\\n'+Object.entries(d.full_validation.sources).map(([name,v])=>name.toUpperCase()+': images='+v.images+', mAP50='+v.map50.toFixed(5)+', mAP50-95='+v.map5095.toFixed(5)+', precision='+v.precision.toFixed(5)+', recall='+v.recall.toFixed(5)).join('\\n')):d.full_validation.reason);log.textContent=d.log;m.textContent='Обновлено '+d.time;s.disabled=d.p.running||!d.can_start;t.disabled=!d.p.running}catch(e){m.textContent='Ошибка: '+e.message}}refresh();setInterval(refresh,5000)</script>"""
def info():
 try:pid=int(PID.read_text()); cmd=(Path("/proc")/str(pid)/"cmdline").read_bytes().replace(b"\0",b" ").decode()
 except Exception:return {"pid":None,"running":False}
 ok=str(LAUNCHER) in cmd
 return {"pid":pid if ok else None,"running":ok}
def tail():
 try:
  with LOG.open("rb") as f:f.seek(0,2);n=f.tell();f.seek(max(0,n-60000));return f.read(60000).decode("utf8","replace")[-12000:]
 except OSError:return ""
def gpu():
 try:
  x=subprocess.run(["nvidia-smi","--query-gpu=name,utilization.gpu,temperature.gpu,memory.used,memory.total","--format=csv,noheader,nounits"],capture_output=True,text=True,timeout=3,check=True).stdout.splitlines()[0].split(",")
  return {"name":x[0].strip(),"util":int(x[1]),"temp":int(x[2]),"mem":x[3].strip()+" / "+x[4].strip()+" MiB"}
 except Exception:return {"name":None,"util":None,"temp":None,"mem":None}
FULL_VALIDATION_PATH=ROOT/"drive"/"DroneGCS"/"YOLO26n_Hybrid_W8A8_1088"/"full_validation_metrics.json"
def full_validation_metrics():
 try:
  if not FULL_VALIDATION_PATH.is_file():
   return {"available":False,"source":str(FULL_VALIDATION_PATH),"updated_utc":None,"checkpoint":None,"imgsz":None,"sources":{},"reason":"N/A — full_validation_metrics.json появится только после завершения обучения и полной финальной оценки."}
  with FULL_VALIDATION_PATH.open("r",encoding="utf-8") as f:data=json.load(f)
  raw_sources=data.get("sources")
  if not isinstance(raw_sources,dict) or not raw_sources:raise ValueError("missing sources")
  sources={}
  for name in ("visdrone","bdd"):
   item=raw_sources.get(name)
   if not isinstance(item,dict):continue
   values={}
   for key in ("map50","map5095","precision","recall"):
    value=item.get(key)
    if isinstance(value,bool) or not isinstance(value,(int,float)):raise ValueError(f"invalid {name}.{key}")
    values[key]=float(value)
   images=item.get("images")
   if isinstance(images,bool) or not isinstance(images,int) or images<0:raise ValueError(f"invalid {name}.images")
   sources[name]={"images":images,**values}
  if not sources:raise ValueError("no supported validation sources")
  return {"available":True,"source":str(FULL_VALIDATION_PATH),"updated_utc":data.get("updated_utc") or datetime.fromtimestamp(FULL_VALIDATION_PATH.stat().st_mtime,timezone.utc).isoformat(timespec="seconds"),"checkpoint":data.get("checkpoint"),"imgsz":data.get("imgsz"),"sources":sources,"reason":None}
 except (OSError,ValueError,TypeError,json.JSONDecodeError) as exc:
  return {"available":False,"source":str(FULL_VALIDATION_PATH),"updated_utc":None,"checkpoint":None,"imgsz":None,"sources":{},"reason":"Validation JSON недоступен или повреждён: "+str(exc)}
METRICS_CANDIDATES=[
 ROOT/"yolo26n_hybrid_1088"/"runs"/"yolo26n_hybrid_1088"/"results.csv",
 ROOT/"drive"/"DroneGCS"/"YOLO26n_Hybrid_W8A8_1088"/"training_metrics"/"results.csv",
]
def training_metrics():
 for path in METRICS_CANDIDATES:
  try:
   if not path.is_file():continue
   with path.open("r",newline="",encoding="utf-8-sig") as f:
    rows=list(csv.DictReader(f))
   if not rows:continue
   row=rows[-1]
   training_values={}
   for key,value in row.items():
    if value is None:continue
    k=key.strip()
    if k.lower().startswith("train/"):
     try:training_values[k]=float(value.strip())
     except (TypeError,ValueError):continue
   epoch=row.get("epoch","—")
   try:epoch=str(int(float(epoch)))
   except (TypeError,ValueError):epoch="—"
   validation={"available":False,"values":{},"reason":"N/A — per-epoch validation отключена в launcher (val=False). Нулевые validation-поля CSV не являются результатами оценки."}
   return {"available":True,"source":str(path),"updated":datetime.fromtimestamp(path.stat().st_mtime,timezone.utc).isoformat(timespec="seconds"),"epoch":epoch,"training":{"values":training_values},"validation":validation,"values":training_values}
  except (OSError,csv.Error,UnicodeError):
   continue
 return {"available":False,"source":None,"updated":None,"epoch":"—","training":{"values":{}},"validation":{"available":False,"values":{},"reason":"N/A — validation data unavailable."},"values":{}}
def find_launchers():
 found=[]
 try:
  for q in Path("/proc").iterdir():
   if not q.name.isdigit():continue
   try: cmd=(q/"cmdline").read_bytes().replace(b"\0",b" ").decode()
   except OSError:continue
   if str(LAUNCHER) in cmd:found.append(int(q.name))
 except OSError:pass
 return found
def start():
 if os.environ.get("DRONEGCS_PANEL_ALLOW_START","0")!="1":return {"ok":False,"message":"Запуск обучения заблокирован: DRONEGCS_PANEL_ALLOW_START не установлен в 1."}
 RUN.mkdir(parents=True,exist_ok=True);LOGS.mkdir(parents=True,exist_ok=True)
 running=find_launchers()
 if running:return {"ok":False,"message":"Launcher уже запущен (PID "+", ".join(map(str,running))+"); второй процесс не создавался."}
 if not LAUNCHER.is_file() or not ACTIVATE.is_file():return {"ok":False,"message":"Не найден launcher или activate.sh."}
 cmd=["bash","-lc",f"set -e; source {ACTIVATE}; cd {REPO}; export DRONEGCS_MODE=resume; exec python -u {LAUNCHER}"]
 with LOG.open("ab",buffering=0) as f:p=subprocess.Popen(cmd,cwd=REPO,stdin=subprocess.DEVNULL,stdout=f,stderr=subprocess.STDOUT,start_new_session=True,close_fds=True)
 PID.write_text(str(p.pid)+"\n");os.chmod(PID,0o600);time.sleep(2)
 return {"ok":True,"message":f"Запуск отправлен, PID {p.pid}; режим resume."} if info()["running"] else {"ok":False,"message":"Процесс завершился при старте; проверь журнал."}
def stop():
 d=info()
 if not d["running"]:return {"ok":False,"message":"Активный процесс не найден."}
 try:os.killpg(d["pid"],signal.SIGINT)
 except ProcessLookupError:return {"ok":False,"message":"Процесс уже завершился."}
 end=time.monotonic()+180
 while time.monotonic()<end:
  if not info()["running"]:PID.unlink(missing_ok=True);return {"ok":True,"message":"Процесс завершился после SIGINT. Проверь журнал для подтверждения сохранения checkpoint."}
  time.sleep(1)
 return {"ok":False,"message":"SIGINT отправлен, процесс ещё работает; принудительно не завершал."}
class H(BaseHTTPRequestHandler):
 def auth(self):
  try:s,v=self.headers.get("Authorization","").split(" ",1);u,p=base64.b64decode(v,validate=True).decode().split(":",1)
  except Exception:s=u=p=""
  ok=s.lower()=="basic" and hmac.compare_digest(u,"trainer") and hmac.compare_digest(p,self.server.password)
  if not ok:self.send_response(401);self.send_header("WWW-Authenticate",'Basic realm="DroneGCS A10", charset="UTF-8"');self.send_header("Content-Length","0");self.end_headers()
  return ok
 def out(self,d,code=200):
  b=json.dumps(d,ensure_ascii=False).encode();self.send_response(code);self.send_header("Content-Type","application/json; charset=utf-8");self.send_header("Cache-Control","no-store");self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b)
 def do_GET(self):
  if not self.auth():return
  if self.path=="/":
   b=PAGE.encode();self.send_response(200);self.send_header("Content-Type","text/html; charset=utf-8");self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b);return
  if self.path!="/api/status":self.out({"error":"not found"},404);return
  log=tail();m=re.findall(r"Epoch\s+(\d+)\s*/\s*(\d+)",log,re.I);ram="—";metrics=training_metrics()
  try:
   z={x.split(":")[0]:int(x.split(":")[1].split()[0]) for x in Path("/proc/meminfo").read_text().splitlines() if ":" in x};ram=f"{(z['MemTotal']-z['MemAvailable'])//1024}/{z['MemTotal']//1024} MiB"
  except Exception:pass
  epoch=(metrics["epoch"] if metrics["available"] else (m[-1][0]+" / "+m[-1][1] if m else "—"))
  self.out({"time":datetime.now(timezone.utc).isoformat(timespec="seconds"),"p":info(),"g":gpu(),"ram":ram,"epoch":epoch,"metrics":metrics,"full_validation":full_validation_metrics(),"can_start":os.environ.get("DRONEGCS_PANEL_ALLOW_START","0")=="1","log":log})
 def do_POST(self):
  if not self.auth():return
  if self.path!="/api/action" or not self.headers.get("Origin") or urlparse(self.headers["Origin"]).netloc!=self.headers.get("Host",""):self.out({"error":"request rejected"},403);return
  n=int(self.headers.get("Content-Length","0"))
  if n>1024:self.out({"error":"too large"},413);return
  try:a=json.loads(self.rfile.read(n))
  except Exception:self.out({"error":"invalid JSON"},400);return
  r=start() if a.get("action")=="start" else stop() if a.get("action")=="stop" else {"ok":False,"message":"unsupported action"}
  self.out(r,200 if r["ok"] else 409)
 def log_message(self,*a):pass
def main():
 a=argparse.ArgumentParser();a.add_argument("--port",type=int,default=8443);a.add_argument("--password-file",required=True);a.add_argument("--cert",required=True);a.add_argument("--key",required=True);x=a.parse_args()
 pw=Path(x.password_file).read_text().strip()
 if len(pw)<24:raise SystemExit("Password must contain 24+ characters")
 s=ThreadingHTTPServer(("0.0.0.0",x.port),H);s.password=pw;c=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);c.minimum_version=ssl.TLSVersion.TLSv1_2;c.load_cert_chain(x.cert,x.key);s.socket=c.wrap_socket(s.socket,server_side=True);print("HTTPS panel listening on 0.0.0.0:"+str(x.port),flush=True);s.serve_forever()
if __name__=="__main__":main()
