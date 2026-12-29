#!/usr/bin/env python3
"""Read-only authenticated dashboard for DroneGCS A10 training."""
import argparse,base64,csv,hmac,json,os,re,subprocess,time
from datetime import datetime,timezone
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse
ROOT=Path("/home/ubuntu/dronegcs-work"); LOGS=ROOT/"logs"; PID=ROOT/"run"/"dronegcs-adaptive-resume.pid"
WORK=ROOT/"yolo26n_hybrid_1088"; OUT=ROOT/"drive"/"DroneGCS"/"YOLO26n_Hybrid_W8A8_1088"
HTML=r"""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>DroneGCS A10</title>
<style>
:root{color-scheme:dark;--bg:#0b1220;--panel:#131e30;--muted:#91a2ba;--line:#26364d;--fg:#e8eef8;--ok:#39d98a;--warn:#f4bd50}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:15px system-ui}main{max-width:1180px;margin:auto;padding:20px}
header{display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap}h1{font-size:22px;margin:0}h2{font-size:16px;margin:0 0 10px}
small,.muted,.k{color:var(--muted)}.pill{border:1px solid var(--line);border-radius:20px;padding:6px 11px;font-size:12px}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(165px,1fr));gap:12px;margin:18px 0}.card{background:var(--panel);border:1px solid var(--line);border-radius:13px;padding:14px;min-width:0}
.k{font-size:12px;margin-bottom:8px}.v{font-size:22px;font-weight:650;overflow-wrap:anywhere}.sub{font-size:12px;color:var(--muted);margin-top:5px}
.split{display:grid;grid-template-columns:1fr 1fr;gap:12px;margin:12px 0}table{width:100%;border-collapse:collapse;font-size:13px}td{padding:7px;border-bottom:1px solid var(--line);overflow-wrap:anywhere}td:first-child{color:var(--muted);width:42%}
pre{white-space:pre-wrap;overflow-wrap:anywhere;max-height:430px;overflow:auto;background:#08101c;border:1px solid var(--line);border-radius:10px;padding:12px;font:12px ui-monospace,monospace;line-height:1.5}
button{background:#20324c;color:var(--fg);border:1px solid var(--line);padding:8px 12px;border-radius:8px}@media(max-width:700px){main{padding:13px}.split{grid-template-columns:1fr}}
</style></head><body><main><header><div><h1>DroneGCS · A10 Training</h1><small>Read-only live monitor · refreshes every 5 seconds</small></div><div><span id="state" class="pill">Connecting…</span> <button onclick="refresh()">Refresh</button></div></header>
<div class="grid" id="cards"></div><div class="split"><section class="card"><h2>Training process</h2><table id="process"></table></section><section class="card"><h2>Latest validation metrics</h2><table id="metrics"></table></section></div>
<section class="card"><h2>Recent training log</h2><pre id="log">Loading…</pre></section><small id="updated" class="muted"></small></main>
<script>
const esc=s=>String(s??'—').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
function rows(o){return Object.entries(o||{}).map(([k,v])=>'<tr><td>'+esc(k)+'</td><td>'+esc(v)+'</td></tr>').join('')}
function card(k,v,s){return '<div class="card"><div class="k">'+esc(k)+'</div><div class="v">'+esc(v)+'</div><div class="sub">'+esc(s||'')+'</div></div>'}
async function refresh(){try{const r=await fetch('/api/status',{cache:'no-store'});if(!r.ok)throw Error('HTTP '+r.status);const d=await r.json();const active=d.process.running;
document.querySelector('#state').textContent=active?'TRAINING PROCESS ACTIVE':'PROCESS NOT RUNNING';document.querySelector('#state').style.color=active?'var(--ok)':'var(--warn)';
document.querySelector('#cards').innerHTML=card('Epoch',d.training.epoch||'—',d.training.epoch_line||'latest log marker')+card('GPU',d.gpu.name||'Not detected',d.gpu.utilization!=null?d.gpu.utilization+'% · '+(d.gpu.temperature??'—')+' °C':'nvidia-smi unavailable')+card('GPU memory',d.gpu.memory||'—','')+card('System load',d.system.load||'—','1 / 5 / 15 min')+card('RAM used',d.system.ram||'—','')+card('Disk free',d.system.disk||'—','work volume');
document.querySelector('#process').innerHTML=rows({'PID':d.process.pid||'—','State':active?'running':'stopped','Started':d.process.started||'—','Log file':d.log_file||'—','Checkpoint':d.checkpoint||'—','Last update':d.timestamp});
document.querySelector('#metrics').innerHTML=rows(d.metrics);document.querySelector('#log').textContent=d.log||'No training log found yet.';document.querySelector('#updated').textContent='Updated '+d.timestamp;
}catch(e){document.querySelector('#state').textContent='Connection error: '+e.message}}
refresh();setInterval(refresh,5000);
</script></body></html>"""
def latest_log():
 try:
  f=list(LOGS.glob("dronegcs-adaptive-resume-*.log"));return max(f,key=lambda x:x.stat().st_mtime) if f else None
 except OSError:return None
def tail(p):
 try:
  with p.open("rb") as f:f.seek(0,2);n=f.tell();f.seek(max(0,n-140000));return "\n".join(f.read(140000).decode("utf-8","replace").splitlines()[-160:])
 except OSError:return ""
def proc():
 try:pid=int(PID.read_text().strip())
 except (OSError,ValueError):return {"pid":None,"running":False,"started":None}
 try:
  q=Path("/proc")/str(pid);cmd=(q/"cmdline").read_bytes().replace(b"\0",b" ").decode()
  if "DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py" not in cmd:return {"pid":pid,"running":False,"started":None}
  st=(q/"stat").read_text();ticks=int(st.rsplit(")",1)[1].split()[19]);boot=float(Path("/proc/uptime").read_text().split()[0])
  start=datetime.fromtimestamp(time.time()-boot+ticks/os.sysconf("SC_CLK_TCK"),timezone.utc).isoformat(timespec="seconds")
  return {"pid":pid,"running":True,"started":start}
 except (OSError,ValueError,IndexError):return {"pid":pid,"running":False,"started":None}
def gpu():
 try:
  s=subprocess.run(["nvidia-smi","--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu","--format=csv,noheader,nounits"],capture_output=True,text=True,timeout=2,check=True).stdout.strip().splitlines()[0].split(",")
  s=[x.strip() for x in s];return {"name":s[0],"utilization":int(s[1]),"memory":s[2]+" / "+s[3]+" MiB","temperature":int(s[4])}
 except (OSError,subprocess.SubprocessError,IndexError,ValueError):return {"name":None,"utilization":None,"memory":None,"temperature":None}
def system():
 try:load=" / ".join(Path("/proc/loadavg").read_text().split()[:3])
 except OSError:load="N/A"
 try:
  m={}
  for line in Path("/proc/meminfo").read_text().splitlines():k,v=line.split(":",1);m[k]=int(v.strip().split()[0])
  ram=str((m["MemTotal"]-m["MemAvailable"])//1024)+" / "+str(m["MemTotal"]//1024)+" MiB"
 except (OSError,KeyError,ValueError):ram="N/A"
 try:s=os.statvfs(ROOT);disk=f"{s.f_bavail*s.f_frsize/1024**3:.1f} GiB"
 except OSError:disk="N/A"
 return {"load":load,"ram":ram,"disk":disk}
def metrics():
 roots=[OUT/"training_metrics",ROOT/"training_metrics",ROOT/"runs",WORK/"runs",WORK/"train"];fs=[]
 for b in roots:
  if not b.exists():continue
  if b.is_file() and b.suffix==".csv":fs.append(b)
  else:
   try:fs.extend(x for x in b.glob("**/results.csv") if x.is_file())
   except OSError:pass
 if not fs:return {"source":"results.csv not found"}
 p=max(fs,key=lambda x:x.stat().st_mtime)
 try:
  with p.open(newline="",encoding="utf-8") as f:rr=list(csv.DictReader(f))
  if not rr:return {"source":str(p),"status":"CSV empty"}
  row=rr[-1];out={"source":str(p)}
  for k in ("epoch","metrics/precision(B)","metrics/recall(B)","metrics/mAP50(B)","metrics/mAP50-95(B)","train/box_loss","train/cls_loss","train/dfl_loss","val/box_loss","val/cls_loss","val/dfl_loss","lr/pg0"):
   if row.get(k):
    try:v=float(row[k]);out[k]=str(int(v)) if k=="epoch" else f"{v:.5f}"
    except ValueError:out[k]=row[k]
  return out
 except (OSError,csv.Error):return {"source":str(p),"status":"unable to read CSV"}
def epoch(log):
 for line in reversed(log.splitlines()):
  m=re.search(r"Epoch\s+(\d+)\s*/\s*(\d+)",line,re.I) or re.search(r"Resuming training .* from epoch (\d+) to (\d+)",line)
  if m:return {"epoch":m.group(1)+" / "+m.group(2),"epoch_line":line.strip()[-180:]}
 return {"epoch":None,"epoch_line":None}
def checkpoint():
 a=[]
 for d in (WORK/"recovery",WORK/"weights"):
  if d.exists():a.extend(d.glob("*.pt"))
 return max(a,key=lambda x:x.stat().st_mtime).name if a else None
class H(BaseHTTPRequestHandler):
 server_version="DroneGCSTrainingDashboard/1.0"
 def auth(self):
  try:scheme,x=self.headers.get("Authorization","").split(" ",1);u,p=base64.b64decode(x,validate=True).decode().split(":",1)
  except (ValueError,UnicodeDecodeError):scheme=u=p=""
  ok=scheme.lower()=="basic" and hmac.compare_digest(u,"trainer") and hmac.compare_digest(p,self.server.password)
  if not ok:self.send_response(401);self.send_header("WWW-Authenticate",'Basic realm="DroneGCS A10 training", charset="UTF-8"');self.send_header("Content-Length","0");self.end_headers()
  return ok
 def do_GET(self):
  if not self.auth():return
  if urlparse(self.path).path in ("/","/index.html"):body=HTML.encode();ct="text/html; charset=utf-8";code=200
  elif urlparse(self.path).path=="/api/status":
   lp=latest_log();log=tail(lp) if lp else ""
   data={"timestamp":datetime.now(timezone.utc).isoformat(timespec="seconds"),"process":proc(),"gpu":gpu(),"system":system(),"metrics":metrics(),"training":epoch(log),"log_file":str(lp) if lp else None,"log":log,"checkpoint":checkpoint()}
   body=json.dumps(data,ensure_ascii=False).encode();ct="application/json; charset=utf-8";code=200
  else:body=b"Not found";ct="text/plain";code=404
  self.send_response(code);self.send_header("Content-Type",ct);self.send_header("Cache-Control","no-store");self.send_header("Content-Length",str(len(body)));self.end_headers();self.wfile.write(body)
 def log_message(self,*a):pass
def main():
 p=argparse.ArgumentParser();p.add_argument("--host",default="127.0.0.1");p.add_argument("--port",type=int,default=8765);p.add_argument("--password-file",required=True);a=p.parse_args()
 if a.host not in ("127.0.0.1","localhost","::1"):raise SystemExit("Refusing non-loopback bind; use SSH tunnel or HTTPS reverse proxy.")
 pwd=Path(a.password_file).read_text().strip()
 if len(pwd)<20:raise SystemExit("Password must contain at least 20 characters.")
 s=ThreadingHTTPServer((a.host,a.port),H);s.password=pwd;print("Dashboard listening on "+a.host+":"+str(a.port),flush=True);s.serve_forever()
if __name__=="__main__":main()
