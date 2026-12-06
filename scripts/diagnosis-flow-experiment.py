#!/usr/bin/env python3
"""Reproduce diagnostics in ONLY fleetops-diagnosis-lab, using local API :8092.
Start an isolated mysql:8.0 container on :3319 and the API before running.
Touch /tmp/fleet-diagnosis-release to finish the simulated external call.
No production app logs are used: all spans are measured by this synthetic client.
"""
import json
import subprocess
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.request import Request, urlopen

OUT = Path('docs/experiments/diagnosis-20261206')
OUT.mkdir(parents=True, exist_ok=True)
RELEASE = Path('/tmp/fleet-diagnosis-release')
RELEASE.unlink(missing_ok=True)
Path('/tmp/fleet-diagnosis-stop').unlink(missing_ok=True)
BASE = 'http://127.0.0.1:8092/api/v1/database-instances'
def now(): return datetime.now(timezone.utc).isoformat()
def api(path='', data=None):
    req=Request(BASE+path, data=None if data is None else json.dumps(data).encode(), headers={'Content-Type':'application/json'})
    with urlopen(req,timeout=60) as r: return json.load(r)
def save(name,data): (OUT/name).write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n')
class Session:
    def __init__(self):
        self.p=subprocess.Popen(['docker','exec','-i','fleetops-diagnosis-lab','sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B --unbuffered coupon_lab'],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True,bufsize=1)
    def query(self,sql):
        self.p.stdin.write(sql+"; SELECT 'FLEET_END';\n"); self.p.stdin.flush()
        rows=[]
        while True:
            line=self.p.stdout.readline().strip()
            if line=='FLEET_END': return rows
            if not line and self.p.poll() is not None: raise RuntimeError(self.p.stderr.read())
            rows.append(line.split('\t'))
    def close(self): self.p.stdin.close(); self.p.wait(timeout=10)

control=Session()
control.query('CREATE TABLE IF NOT EXISTS coupon (id INT PRIMARY KEY, owner_id INT NOT NULL, note INT NOT NULL DEFAULT 0)')
control.query('CREATE TABLE IF NOT EXISTS digits (n INT PRIMARY KEY)')
control.query('INSERT IGNORE INTO digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)')
control.query('INSERT IGNORE INTO coupon (id,owner_id) SELECT a.n+10*b.n+100*c.n+1000*d.n+10000*e.n+1,a.n+10*b.n+100*c.n+1000*d.n+10000*e.n+1 FROM digits a CROSS JOIN digits b CROSS JOIN digits c CROSS JOIN digits d CROSS JOIN digits e')
if control.query("SELECT INDEX_NAME FROM information_schema.statistics WHERE TABLE_SCHEMA='coupon_lab' AND TABLE_NAME='coupon' AND INDEX_NAME='idx_coupon_owner'"):
    control.query('DROP INDEX idx_coupon_owner ON coupon')
existing=api()
db=next((d for d in existing if d['name']=='coupon-mysql-local' and d['status']=='ACTIVE'),None)
if not db:
    db=api(data=dict(name='coupon-mysql-local',host='127.0.0.1',port=3319,databaseName='coupon_lab',engine='MYSQL',environment='LOCAL',username='root',password='diagnosis-lab-local'))
id=db['id']; path=f'/{id}/investigations'
blocker,waiter,scan=Session(),Session(),Session()
blocker_acquired=now(); b=int(blocker.query('SELECT CONNECTION_ID()')[0][0]); w=int(waiter.query('SELECT CONNECTION_ID()')[0][0]); scan_id=int(scan.query('SELECT CONNECTION_ID()')[0][0])
server=control.query('SELECT @@server_uuid')[0][0]
thread=int(control.query(f'SELECT THREAD_ID FROM performance_schema.threads WHERE PROCESSLIST_ID={b}')[0][0])
scan_start=now(); scan.query('UPDATE coupon SET note=note+1 WHERE owner_id=98000'); scan_end=now()
blocker.query('START TRANSACTION'); update_start=now(); blocker.query('UPDATE coupon SET note=note+1 WHERE id=1'); update_end=now(); external_start=now()
waiter.query('SET SESSION innodb_lock_wait_timeout=1800')
waiter_start=now()
t=threading.Thread(target=lambda:waiter.query('UPDATE coupon SET note=note+1 WHERE id=1')); t.start()
time.sleep(1)
observed=api(path,{})
save('lock-observation.json',observed)
save('context.json',dict(databaseId=id,observationId=observed['id'],blocker=b,waiter=w,scan=scan_id,serverUuid=server,threadId=thread,startedAt=waiter_start))
print(json.dumps(dict(databaseId=id,observationId=observed['id'],blocker=b,waiter=w,scan=scan_id)),flush=True)
while not RELEASE.exists(): time.sleep(.5)
external_end=now(); commit_start=now(); blocker.query('COMMIT'); commit_end=now(); t.join(timeout=10)
trace=dict(requestId='coupon-blocker-request',traceId='coupon-trace-commit-delay',serverUuid=server,threadId=thread,sessionId=b,connectionAcquiredAt=blocker_acquired,connectionReleasedAt=now(),spans=[
 dict(name='요청 시작',startedAt=blocker_acquired,endedAt=blocker_acquired,detail='실험 클라이언트에서 측정한 합성 요청'),
 dict(name='DB 연결 획득',startedAt=blocker_acquired,endedAt=update_start,detail='전용 실험 연결'),
 dict(name='SQL 실행',startedAt=update_start,endedAt=update_end,detail='coupon.id=1 UPDATE 완료 후에도 트랜잭션 유지'),
 dict(name='외부 호출 대기 (실험)',startedAt=external_start,endedAt=external_end,detail='해제 신호를 기다리는 실험 클라이언트 대기. 실제 결제 API 호출이 아님.'),
 dict(name='COMMIT',startedAt=commit_start,endedAt=commit_end,detail='대기가 끝난 뒤 COMMIT 실행'),
 dict(name='응답',startedAt=commit_end,endedAt=now(),detail='실험 요청 완료')])
api(path+'/request-traces',trace); save('request-trace.json',trace)
after=api(path,{}); save('released-observation.json',after)
# Same literal SQL and data, index added only in the isolated experiment.
control.query('CREATE INDEX idx_coupon_owner ON coupon(owner_id)')
scan.query('UPDATE coupon SET note=note+1 WHERE owner_id=98000')
improved=api(path,{}); save('improved-observation.json',improved)
print('Released, trace ingested, indexed execution captured',flush=True)
# Keep connection mapping available while screenshots are taken; stop via /tmp/fleet-diagnosis-stop.
while not Path('/tmp/fleet-diagnosis-stop').exists(): time.sleep(1)
for s in (blocker,waiter,scan,control): s.close()
