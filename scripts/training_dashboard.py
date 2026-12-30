#!/usr/bin/env python3
"""Authenticated HTTPS dashboard and guarded controller for the DroneGCS A10 run."""
import argparse, base64, csv, hmac, json, os, re, signal, ssl, subprocess, time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

ROOT=Path("/home/ubuntu/dronegcs-work")
REPO=Path("/home/ubuntu/DroneGCS")
LAUNCHER=REPO/"yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py"
ACTIVATE=ROOT/"activate.sh"
RUN=ROOT/"run"; LOGS=ROOT/"logs"
PID=RUN/"training-panel-training.pid"; LOG=LOGS/"training-panel-training.log"; PROGRESS=RUN/"training-progress.json"
HTML=r"""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>DroneGCS A10</title>
<style>body{margin:0;background:#0b1220;color:#e8eef8;font:15px system-ui}main{max-width:1000px;margin:auto;padding:18px}.card{background:#131e30;border:1px solid #26364d;border-radius:12px;padding:14px;margin:12px 0}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:10px}button{padding:12px 18px;margin:4px;border:0;border-radius:8px;font-weight:650;background:#2868a8;color:white}button.stop{background:#a53b43}button:disabled{opacity:.45}pre{white-space:pre-wrap;overflow-wrap:anywhere;max-height:65vh;min-height:220px;overflow-y:auto;overflow-x:hidden;overscroll-behavior:contain;background:#080e18;padding:12px;border-radius:8px}#log{height:55vh;min-height:300px;max-height:65vh;white-space:pre;overflow:auto;overflow-anchor:none}.progress-head{display:flex;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:10px}.progress-track{height:14px;background:#080e18;border:1px solid #30445e;border-radius:999px;overflow:hidden}.progress-fill{height:100%;width:0%;background:linear-gradient(90deg,#2386d1,#46c78b);transition:width .25s ease}.progress-foot{display:flex;justify-content:space-between;gap:12px;margin-top:8px}.muted{color:#9aabc2}.value{font-size:22px;font-weight:700}</style></head><body><main><h2>DroneGCS · A10 Training</h2><p class="muted">Управление обучением · обновление каждые 5 секунд</p>
<section class="card"><div class="progress-head"><strong id="epochLabel">Эпоха —</strong><span id="epochDetail" class="muted">Ожидание данных обучения</span></div><div class="progress-track" role="progressbar" aria-label="Прогресс текущей эпохи" aria-valuemin="0" aria-valuemax="100" aria-valuenow="0" id="epochTrack"><div class="progress-fill" id="epochFill"></div></div><div class="progress-foot"><span id="epochBatch" class="muted">Batch — / —</span><strong id="epochPercent">0%</strong></div></section><section class="card"><button id="start" onclick="act('start')">Старт / продолжить</button><button class="stop" id="stop" onclick="act('stop')">Стоп</button><span id="msg" class="muted"></span><p class="muted">Стоп отправляет SIGINT и ждёт штатного завершения. Принудительное убийство процесса не выполняется.</p></section>
<div class="grid" id="cards"></div><section class="card"><h3>Состояние</h3><pre id="state">Загрузка…</pre></section><section class="card"><h3>Последний лог</h3><pre id="log"></pre></section></main>
<script>
async function act(a){if(!confirm(a==='start'?'Запустить/продолжить обучение с recovery checkpoint?':'Остановить обучение?'))return;let b=document.getElementById(a);b.disabled=true;try{let r=await fetch('/api/'+a,{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'});let d=await r.json();document.getElementById('msg').textContent=d.message||d.error||r.status;await refresh()}catch(e){document.getElementById('msg').textContent=String(e)}finally{b.disabled=false}}
async function refresh(){try{let r=await fetch('/api/status',{cache:'no-store'});let d=await r.json();document.getElementById('cards').innerHTML=[['Процесс',d.process.running?'РАБОТАЕТ':'ОСТАНОВЛЕН'],['Epoch',(d.progress&&d.progress.epoch)||d.epoch||'—'],['GPU',d.gpu.name||'нет данных'],['GPU load',d.gpu.util==null?'—':d.gpu.util+'%'],['Температура',d.gpu.temp==null?'—':d.gpu.temp+' °C'],['VRAM',d.gpu.mem||'—']].map(x=>'<div class="card"><div class="muted">'+x[0]+'</div><div class="value">'+String(x[1]).replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]))+'</div></div>').join('');let p=d.progress||{};document.getElementById('state').textContent=(d.process.running?'Обучение активно':'Обучение не обнаружено')+'\nPID: '+(d.process.pid??'—')+'\nЭпоха: '+(p.epoch||d.epoch||'—')+' / '+(p.total_epochs||'—')+'\nBatch: '+(p.batch??'—')+' / '+(p.batches||'—')+'\nПрогресс эпохи: '+(p.percent==null?'—':Number(p.percent).toFixed(1)+'%')+'\nGPU: '+(d.gpu.name||'нет данных')+' · '+(d.gpu.util==null?'—':d.gpu.util+'%')+' · '+(d.gpu.temp==null?'—':d.gpu.temp+' °C')+'\nVRAM: '+(d.gpu.mem||'—')+'\nLoad average: '+(d.system.load||'—');let logEl=document.getElementById('log'),wasBottom=logEl.scrollHeight-logEl.clientHeight-logEl.scrollTop<35,oldTop=logEl.scrollTop;logEl.textContent=d.log||'Лог пока отсутствует';logEl.scrollTop=wasBottom?logEl.scrollHeight:Math.min(oldTop,logEl.scrollHeight);let pct=Number.isFinite(Number(p.percent))?Math.max(0,Math.min(100,Number(p.percent))):0;document.getElementById('epochLabel').textContent=p.epoch?'Эпоха '+p.epoch+' / '+(p.total_epochs||'—'):'Эпоха —';document.getElementById('epochDetail').textContent=p.updated_utc?'Текущая эпоха':'Ожидание данных обучения';document.getElementById('epochBatch').textContent=p.batches?'Batch '+(p.batch||0)+' / '+p.batches:'Batch — / —';document.getElementById('epochPercent').textContent=pct.toFixed(1)+'%';document.getElementById('epochFill').style.width=pct+'%';document.getElementById('epochTrack').setAttribute('aria-valuenow',String(Math.round(pct)));document.getElementById('start').disabled=d.process.running;document.getElementById('stop').disabled=!d.process.running}catch(e){document.getElementById('msg').textContent=String(e)}}
refresh();setInterval(refresh,5000);
</script></body></html>"""
def process():
 # Validate the saved PID, then recover by scanning /proc after dashboard restarts.
 try: pid=int(PID.read_text().strip())
 except (OSError,ValueError): pid=None
 def inspect(candidate):
  try:
   cmd=(Path("/proc")/str(candidate)/"cmdline").read_bytes().replace(b"\0",b" ").decode()
   if str(LAUNCHER) not in cmd:return None
   return {"running":True,"pid":candidate,"command":cmd[:300]}
  except (OSError,ValueError):return None
 if pid is not None:
  found=inspect(pid)
  if found:return found
 try:
  for entry in Path("/proc").iterdir():
   if entry.name.isdigit():
    found=inspect(int(entry.name))
    if found:
     RUN.mkdir(parents=True,exist_ok=True)
     tmp=PID.with_suffix(".tmp");tmp.write_text(str(found["pid"]));os.replace(tmp,PID)
     return found
 except OSError:pass
 return {"running":False,"pid":pid}
def tail():
 try:
  with LOG.open("rb") as f:
   f.seek(0,2);f.seek(max(0,f.tell()-180000));raw=f.read().decode("utf-8","replace")
  raw=re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", raw)
  # tqdm writes progress updates with carriage returns, not newline bytes.
  # Treat both CR and LF as line boundaries so the dashboard retains history.
  lines=[]
  for line in re.split(r"[\r\n]+",raw):
   line=line.strip()
   if line and (not lines or lines[-1]!=line):lines.append(line)
  return "\n".join(lines[-500:])[-30000:]
 except OSError:return ""
def read_progress():
 try:
  data=json.loads(PROGRESS.read_text())
  for key in ("epoch","total_epochs","batch","batches"):
   data[key]=int(data[key])
  data["percent"]=max(0.0,min(100.0,float(data["percent"])))
  return data
 except (OSError,ValueError,KeyError,TypeError):return {}
def stats():
 g={"name":None,"util":None,"temp":None,"mem":None}
 try:
  x=subprocess.run(["nvidia-smi","--query-gpu=name,utilization.gpu,temperature.gpu,memory.used,memory.total","--format=csv,noheader,nounits"],capture_output=True,text=True,timeout=2,check=True).stdout.splitlines()[0].split(",")
  g={"name":x[0].strip(),"util":int(x[1]),"temp":int(x[2]),"mem":x[3].strip()+" / "+x[4].strip()+" MiB"}
 except Exception:pass
 try: load=" / ".join(Path("/proc/loadavg").read_text().split()[:3])
 except OSError:load="n/a"
 return g,{"load":load}
class Server(ThreadingHTTPServer):daemon_threads=True
class H(BaseHTTPRequestHandler):
 def auth(self):
  try:
   scheme,x=self.headers.get("Authorization","").split(" ",1);u,p=base64.b64decode(x,validate=True).decode().split(":",1)
  except Exception:scheme=u=p=""
  ok=scheme.lower()=="basic" and hmac.compare_digest(u,"trainer") and hmac.compare_digest(p,self.server.password)
  if not ok:self.send_response(401);self.send_header("WWW-Authenticate",'Basic realm="DroneGCS A10", charset="UTF-8"');self.end_headers()
  return ok
 def reply(self,obj,code=200):
  b=json.dumps(obj,ensure_ascii=False).encode();self.send_response(code);self.send_header("Content-Type","application/json; charset=utf-8");self.send_header("Cache-Control","no-store");self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b)
 def do_GET(self):
  if not self.auth():return
  path=urlparse(self.path).path
  if path=="/":
   b=HTML.encode();self.send_response(200);self.send_header("Content-Type","text/html; charset=utf-8");self.send_header("Content-Length",str(len(b)));self.end_headers();self.wfile.write(b);return
  if path!="/api/status":self.send_error(404);return
  g,s=stats();log=tail();m=re.findall(r"(?:Epoch\s+|epoch\s*[=:]\s*)(\d+)",log)
  progress=read_progress()
  # Recover live epoch/batch from Ultralytics tqdm output if the atomic JSON
  # progress sidecar is absent or temporarily unreadable.
  if not progress:
   matches=re.findall(r"(\d+)\s*/\s*(\d+).*?(\d+)\s*/\s*(\d+)",log)
   if matches:
    epoch,total_epochs,batch,batches=map(int,matches[-1])
    progress={"epoch":epoch,"total_epochs":total_epochs,"batch":batch,"batches":batches,
              "percent":round(100.0*batch/batches,1) if batches else 0.0}
  self.reply({"process":process(),"epoch":m[-1] if m else None,"progress":progress,"gpu":g,"system":s,"log":log})
 def do_POST(self):
  if not self.auth():return
  # Same-origin check prevents cross-site browser requests using cached Basic credentials.
  origin=self.headers.get("Origin","")
  if origin and urlparse(origin).netloc!=self.headers.get("Host",""):self.reply({"error":"cross-origin request rejected"},403);return
  if urlparse(self.path).path=="/api/start":
   if process()["running"]:self.reply({"message":"Обучение уже запущено","process":process()});return
   if not LAUNCHER.is_file() or not ACTIVATE.is_file():self.reply({"error":"Не найдены launcher или activate.sh"},500);return
   RUN.mkdir(parents=True,exist_ok=True);LOGS.mkdir(parents=True,exist_ok=True);PROGRESS.unlink(missing_ok=True)
   cmd=["bash","-lc",f"set -Eeuo pipefail; cd {REPO}; source {ACTIVATE}; cd {REPO}; export DRONEGCS_MODE=resume; exec python -u {LAUNCHER}"]
   with LOG.open("ab") as out:
    p=subprocess.Popen(cmd,stdin=subprocess.DEVNULL,stdout=out,stderr=subprocess.STDOUT,start_new_session=True,cwd=str(REPO),close_fds=True)
   PID.write_text(str(p.pid))
   time.sleep(2)
   if process()["running"]:self.reply({"message":"Обучение запущено","pid":p.pid})
   else:self.reply({"error":"Процесс завершился при старте; проверьте лог","pid":p.pid},500)
   return
  if urlparse(self.path).path=="/api/stop":
   q=process()
   if not q["running"]:self.reply({"message":"Обучение уже остановлено"});return
   pid=q["pid"]
   try:os.killpg(pid,signal.SIGINT)
   except ProcessLookupError:self.reply({"message":"Процесс уже завершился"});return
   for _ in range(30):
    time.sleep(1)
    if not process()["running"]:
     PID.unlink(missing_ok=True);self.reply({"message":"Процесс штатно остановлен"});return
   self.reply({"error":"SIGINT отправлен, процесс ещё завершает работу. Не запускайте повторно; обновите статус."},202);return
  self.send_error(404)
 def log_message(self,*a):pass
def main():
 p=argparse.ArgumentParser();p.add_argument("--host",default="0.0.0.0");p.add_argument("--port",type=int,default=8765);p.add_argument("--password-file",required=True);p.add_argument("--cert",required=True);p.add_argument("--key",required=True);a=p.parse_args()
 pwd=Path(a.password_file).read_text().strip()
 if len(pwd)<20:raise SystemExit("Password must contain at least 20 characters.")
 srv=Server((a.host,a.port),H);srv.password=pwd
 ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);ctx.load_cert_chain(a.cert,a.key);srv.socket=ctx.wrap_socket(srv.socket,server_side=True)
 print(f"HTTPS dashboard listening on {a.host}:{a.port}",flush=True);srv.serve_forever()
if __name__=="__main__":main()
