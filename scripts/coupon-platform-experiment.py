#!/usr/bin/env python3
"""Local coupon evidence collector. Only the fleetops-coupon Compose project is mutated."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
import math
import re
from pathlib import Path
import subprocess
import time
from urllib.request import Request, build_opener, ProxyHandler
from urllib.error import HTTPError

from coupon_reconciliation import seed_sql, GRANT_A, GRANT_B, INCIDENT

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ["docker", "compose", "-f", str(ROOT / "infra/mysql/coupon/compose.yml")]
HTTP = build_opener(ProxyHandler({}))
OUT = None


def now():
    return datetime.now(timezone.utc).isoformat()


def save(name, value):
    path = OUT / name
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def command(args, data=None):
    return subprocess.check_output(args, input=data, cwd=ROOT)


def api(path, method="GET", payload=None):
    req = Request("http://127.0.0.1:8080/api/v1" + path, method=method,
                  data=json.dumps(payload).encode() if payload is not None else None,
                  headers={"Content-Type": "application/json"})
    try:
        response = HTTP.open(req, timeout=20)
    except HTTPError as error:
        body = error.read().decode()
        with (OUT / "api.jsonl").open("a") as stream:
            stream.write(json.dumps(dict(at=now(), method=method, path=path,
                                         status=error.code, response=body), ensure_ascii=False) + "\n")
        raise RuntimeError(f"{method} {path}: HTTP {error.code}: {body}") from error
    with response:
        raw = response.read().decode()
        result = json.loads(raw) if raw else None
        with (OUT / "api.jsonl").open("a") as stream:
            stream.write(json.dumps(dict(at=now(), method=method, path=path,
                                         status=response.status, response=result), ensure_ascii=False) + "\n")
        return result


def mysql_args(game):
    assert game in ("game-a", "game-b", "recovery")
    return COMPOSE + ["exec", "-T", game, "sh", "-ec",
                      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B --unbuffered "$@"', "mysql"]


def sql(game, query, schema="coupon_lab"):
    with (OUT / "sql.jsonl").open("a") as stream:
        stream.write(json.dumps(dict(at=now(), game=game, schema=schema, sql=query), ensure_ascii=False) + "\n")
    return command(mysql_args(game) + ([schema] if schema else []), query.encode()).decode().strip()


@contextmanager
def session(game):
    proc = subprocess.Popen(mysql_args(game) + ["coupon_lab"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
    try:
        yield proc
    finally:
        proc.stdin.close()
        proc.wait(timeout=30)
        if proc.returncode:
            raise RuntimeError(proc.stderr.read())


def send(proc, query):
    proc.stdin.write(query + ";\n")
    proc.stdin.flush()


def line(proc):
    value = proc.stdout.readline().strip()
    if not value:
        raise RuntimeError("MySQL did not return the expected row")
    return value


def setup():
    agents = api("/agents")
    registered = api("/database-instances")
    databases = {}
    for suffix in ("a", "b"):
        game = "game-" + suffix
        name = "coupon-game-" + suffix
        agent = next(a for a in agents if a["agentName"] == name and a["status"] == "ONLINE")
        if not sql(game, "SHOW TABLES"):
            sql(game, seed_sql(10))
            sql(game, "CREATE TABLE request_receipt (request_id INT PRIMARY KEY, recipient INT NOT NULL);"
                "INSERT INTO request_receipt SELECT request_id, recipient FROM grant_record;")
        db = next((d for d in registered if d["name"] == name), None)
        if db is None:
            db = api("/database-instances", "POST", dict(name=name, host=game, port=3306,
                databaseName="coupon_lab", engine="MYSQL", environment="LOCAL", serviceName=name,
                owner="coupon-experiment", description="같은 Mac의 독립 MySQL·Agent 쿠폰 실험",
                username="root", password="coupon-local-experiment", assignedAgentId=agent["agentId"],
                businessVerificationProfileKey="COUPON_GRANT_V1"))
        databases[game] = db
        health = api(f"/database-instances/{db['id']}/health-checks", "POST")
        assert health["connectionSuccess"], health
        assert api(f"/database-instances/{db['id']}/diagnostics/lock-waits") == []
        save(game + "-environment.json", dict(database=db, agent=agent,
             mysql=sql(game, "SELECT @@version, @@server_uuid, @@hostname, @@log_bin")))
    save("databases.json", databases)
    print(json.dumps(databases, ensure_ascii=False), flush=True)


def database(game="game-a"):
    return next(d for d in api("/database-instances") if d["name"] == "coupon-" + game)


def lock(hold):
    db = database()
    endpoint = f"/database-instances/{db['id']}/diagnostics/lock-waits"
    assert api(endpoint) == []
    with session("game-a") as a, session("game-a") as b:
        send(a, "SELECT CONNECTION_ID()")
        aid = int(line(a))
        send(b, "SELECT CONNECTION_ID()")
        bid = int(line(b))
        update = "UPDATE coupon SET owner_id=owner_id WHERE id=1"
        send(a, "START TRANSACTION; " + update + "; SELECT 'held'")
        assert line(a) == "held"
        send(b, f"SET innodb_lock_wait_timeout={hold + 60}; START TRANSACTION; {update}; COMMIT; SELECT 'completed'")
        started = time.monotonic()
        try:
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                pairs = api(endpoint)
                match = next((r for r in pairs if r["waitingThreadId"] == bid and r["blockingThreadId"] == aid), None)
                if match:
                    break
                time.sleep(.2)
            else:
                raise AssertionError("Request connections did not match platform lock wait")
            save("lock-held.json", dict(at=now(), databaseId=db["id"], blockingConnection=aid,
                 waitingConnection=bid, requestSql=update, pair=match, plannedHoldSeconds=hold))
            print(f"촬영 대기: DB {db['id']}, 대기 연결 {bid} → 보유 연결 {aid}; {hold}초 후 해제", flush=True)
            time.sleep(hold)
        finally:
            send(a, "ROLLBACK; SELECT 'released'")
            assert line(a) == "released"
        assert line(b) == "completed"
        rows = api(endpoint)
        assert not any(r["waitingThreadId"] == bid and r["blockingThreadId"] == aid for r in rows)
        save("lock-released.json", dict(at=now(), waitingConnection=bid, blockingConnection=aid,
             elapsedSeconds=time.monotonic()-started, response="completed", lockWaits=rows,
             grants=int(sql("game-a", "SELECT COUNT(*) FROM grant_record"))))
        print("잠금 해제 후 쿠폰 갱신 요청 완료, 같은 세션 쌍 소멸", flush=True)


def benchmark():
    results = []
    db = database()
    for repeat in range(3):
        for same, after in ((False, True), (True, True), (True, False)):
            def request(index):
                started = time.monotonic()
                with session("game-a") as proc:
                    send(proc, "SELECT CONNECTION_ID()")
                    cid = int(line(proc))
                    delay = "DO SLEEP(0.2);"
                    update = f"UPDATE coupon SET owner_id=owner_id WHERE id={1 if same else index+1};"
                    send(proc, "SET innodb_lock_wait_timeout=20; START TRANSACTION;" +
                         (update+delay if after else delay+update) + "COMMIT; SELECT 'completed'")
                    assert line(proc) == "completed"
                return dict(connectionId=cid, elapsedSeconds=time.monotonic()-started, status="completed")
            with ThreadPoolExecutor(max_workers=8) as pool:
                pending = [pool.submit(request, i) for i in range(8)]
                observations = []
                while not all(f.done() for f in pending):
                    observations.append(api(f"/database-instances/{db['id']}/diagnostics/lock-waits"))
                    time.sleep(.05)
                requests = [f.result() for f in pending]
            durations = sorted(r["elapsedSeconds"] for r in requests)
            result = dict(repeat=repeat+1, sameCoupon=same, delayAfterLock=after,
                          concurrency=8, delaySeconds=.2, requests=requests,
                          completed=len(requests), timeouts=0, p95Seconds=durations[math.ceil(.95*len(durations))-1],
                          maxObservedWaits=max(map(len, observations)), lockObservations=observations)
            results.append(result)
            save("benchmark.json", results)
            print(f"반복 {repeat+1}, 동일쿠폰={same}, 잠금후지연={after}: p95={result['p95Seconds']:.3f}s, 대기 최대={result['maxObservedWaits']}", flush=True)


def backup(game, label, registered_db=None):
    db = registered_db or database(game)
    job = api(f"/database-instances/{db['id']}/operations/backups", "POST",
              dict(reason=f"쿠폰 실험 {label}", requestedBy="coupon-experiment"))
    save(label + "-job-created.json", job)
    print(f"{label}: Job {job['jobId']} 생성", flush=True)
    deadline = time.monotonic() + 600
    while time.monotonic() < deadline:
        job = api(f"/jobs/{job['jobId']}")
        if job["status"] in ("SUCCEEDED", "FAILED", "CANCELLED"):
            break
        time.sleep(2)
    else:
        raise TimeoutError(job)
    save(label + "-job.json", job)
    verification = api(f"/jobs/{job['jobId']}/restore-verification")
    position = api(f"/jobs/{job['jobId']}/backup-binlog-position")
    save(label + "-verification.json", verification)
    save(label + "-position.json", position)
    print(json.dumps(dict(job=job, verification=verification, position=position), ensure_ascii=False), flush=True)
    return job, verification, position


def metadata(query):
    return command(["docker", "compose", "exec", "-T", "metadata-mysql", "sh", "-ec",
                    'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B --raw -u "$MYSQL_USER" "$MYSQL_DATABASE"'],
                   query.encode()).decode().strip()


def task_snapshot(job_id):
    raw = metadata("SELECT JSON_OBJECT('taskId',id,'agentId',agent_id,'jobId',operation_job_id,"
                   "'status',status,'attempt',execution_attempt,'startedAt',started_at,"
                   "'leaseExpiresAt',lease_expires_at,'completedAt',completed_at,'errorCode',error_code) "
                   f"FROM operation_task WHERE operation_job_id={int(job_id)} ORDER BY id")
    return [json.loads(row) for row in raw.splitlines()]


def task_evidence():
    results = []
    for label in ("baseline-b", "damaged", "corrected"):
        verification = json.loads((OUT / (label + "-verification.json")).read_text())
        task_id = verification["backupTaskId"]
        result = json.loads(metadata(f"SELECT result_payload_json FROM operation_task WHERE id={int(task_id)}"))
        actual = command(COMPOSE + ["exec", "-T", "agent-b", "cat", result["backupFile"]])
        assert hashlib.sha256(actual).hexdigest() == result["checksumSha256"]
        results.append(dict(label=label, jobId=verification["operationJobId"], taskId=task_id,
                            result=result, checksumMatches=True))
    save("backup-task-chain.json", results)


def environment():
    containers = []
    for service in ("game-a", "game-b", "recovery", "agent-a", "agent-b"):
        cid = command(COMPOSE + ["ps", "-q", service]).decode().strip()
        info = json.loads(command(["docker", "inspect", "--format",
            '{{json .}}', cid]))
        containers.append(dict(service=service, id=info["Id"], image=info["Image"],
            startedAt=info["State"]["StartedAt"], status=info["State"]["Status"],
            nanoCpus=info["HostConfig"]["NanoCpus"], memoryBytes=info["HostConfig"]["Memory"]))
    files = ["scripts/coupon-platform-experiment.py", "scripts/mysql-pitr-rehearsal.py",
             "scripts/coupon_reconciliation.py", "infra/mysql/coupon/compose.yml", "infra/mysql/pitr/compose.yml",
             "db-fleetops-console/src/pages/OperationJobDetailPage.vue",
             "src/main/java/com/dbfleetops/backup/infra/CodeBusinessVerificationProfiles.java",
             "agent-go/internal/infra/backup/mysql_dump_runner.go", "agent-go/internal/infra/restore/mysql_business_verifier.go"]
    save("final-environment.json", dict(at=now(), containers=containers,
        sourceSha256={p: hashlib.sha256((ROOT / p).read_bytes()).hexdigest() for p in files},
        databases=api("/database-instances"), agents=api("/agents")))


def verify_pitr():
    # Copy the already inspected recovery state into a new, explicitly named schema
    # reachable by the Agent. The application still performs dump validation, not PITR.
    dump = command(COMPOSE + ["exec", "-T", "recovery", "sh", "-ec",
                   'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --set-gtid-purged=OFF coupon_lab'])
    assert not sql("game-b", "SHOW DATABASES LIKE 'coupon_pitr'", schema=None)
    sql("game-b", "CREATE DATABASE coupon_pitr", schema=None)
    command(mysql_args("game-b") + ["coupon_pitr"], dump)
    agent = database("game-b")["assignedAgentId"]
    db = api("/database-instances", "POST", dict(name="coupon-pitr", host="game-b", port=3306,
             databaseName="coupon_pitr", engine="MYSQL", environment="LOCAL", serviceName="coupon-recovery",
             owner="coupon-experiment", description="Job 16 덤프와 binlog 8513 직전까지 재생한 복구본 사본",
             username="root", password="coupon-local-experiment", assignedAgentId=agent,
             businessVerificationProfileKey="COUPON_GRANT_V1"))
    before = sql("recovery", "SELECT * FROM grant_record ORDER BY request_id")
    after = sql("game-b", "SELECT * FROM grant_record ORDER BY request_id", schema="coupon_pitr")
    assert before == after
    job, verification, _ = backup("game-b", "pitr-copy", db)
    assert verification["businessVerification"]["status"] == "VERIFIED"
    save("pitr-agent-chain.json", dict(sourceBackupJob=16, pitrEvidence="platform-pitr.json",
         copyDumpSha256=hashlib.sha256(dump).hexdigest(), copiedGrantRows=after,
         verificationJobId=job["jobId"], databaseId=db["id"], sameGrantRows=True))


def agents_trial(fault=False):
    label = "fault" if fault else "overlap"
    a = database("game-a")
    with session("game-a") as blocker:
        send(blocker, "LOCK TABLES coupon WRITE; SELECT 'held'")
        assert line(blocker) == "held"
        job_a = api(f"/database-instances/{a['id']}/operations/backups", "POST",
                    dict(reason="게임 A 백업 중 메타데이터 잠금으로 관측 구간 확보", requestedBy="coupon-experiment"))
        deadline = time.monotonic() + 40
        try:
            while time.monotonic() < deadline:
                tasks = task_snapshot(job_a["jobId"])
                if any(t["status"] == "RUNNING" for t in tasks): break
                time.sleep(1)
            else: raise TimeoutError("Agent A did not start")
            save(label + "-a-running.json", dict(at=now(), job=api(f"/jobs/{job_a['jobId']}"), tasks=tasks,
                 agents=api("/agents"), processlist=sql("game-a", "SHOW FULL PROCESSLIST", schema=None)))
            if fault:
                command(COMPOSE + ["stop", "-t", "1", "agent-a"])
            job_b, _, _ = backup("game-b", label + "-b")
            capture("dashboard", label + "-jobs", f"#{job_b['jobId']}")
            snapshots = []
            captured_expiry = False
            deadline = time.monotonic() + (100 if fault else 30)
            while time.monotonic() < deadline:
                snapshot = dict(at=now(), jobA=api(f"/jobs/{job_a['jobId']}"),
                                jobB=api(f"/jobs/{job_b['jobId']}"), tasksA=task_snapshot(job_a["jobId"]),
                                agents=api("/agents"))
                snapshots.append(snapshot)
                save(label + "-timeline.json", snapshots)
                if fault and not captured_expiry and any(t["status"] == "QUEUED" for t in snapshot["tasksA"]):
                    capture("agents", "fault-heartbeat", "coupon-game-a")
                    captured_expiry = True
                time.sleep(3)
            print(f"{label}: A Job {job_a['jobId']}, B Job {job_b['jobId']}, 관측 완료", flush=True)
        finally:
            send(blocker, "UNLOCK TABLES; SELECT 'released'")
            assert line(blocker) == "released"
            if fault:
                command(COMPOSE + ["start", "agent-a"])
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            final = api(f"/jobs/{job_a['jobId']}")
            if final["status"] in ("SUCCEEDED", "FAILED", "CANCELLED"): break
            time.sleep(2)
        save(label + "-a-final.json", dict(at=now(), job=final, tasks=task_snapshot(job_a["jobId"])))


def capture(route, label, ready_text):
    cli = ["/Users/hanseokjin/.codex/skills/playwright/scripts/playwright_cli.sh", "-s=coupon"]
    command(cli + ["goto", "http://localhost:5173/" + route])
    command(cli + ["snapshot"])
    path = str(OUT.relative_to(ROOT)).replace("/", "-") + "-" + label + ".png"
    code = ("async (page) => { " + f"await page.getByText({json.dumps(ready_text)}, {{exact:true}}).first().waitFor(); "
            f"await page.screenshot({{path:{json.dumps('output/playwright/' + path)}, fullPage:true}});" + " }")
    command(cli + ["run-code", code])
    save(label + "-capture.json", dict(at=now(), url="http://localhost:5173/" + route,
                                       path="output/playwright/" + path))


def incident():
    # Use the platform-produced baseline, not a second independent dump.
    baseline = json.loads((OUT / "baseline-b-verification.json").read_text())
    assert sql("game-b", "SELECT COUNT(*) FROM grant_record WHERE request_id IN (101,102)") == "0"
    sql("game-b", GRANT_A + "; INSERT INTO request_receipt VALUES (101,10001)")
    incident_at = sql("game-b", "SELECT UTC_TIMESTAMP(6)")
    sql("game-b", INCIDENT)
    sql("game-b", GRANT_B + "; INSERT INTO request_receipt VALUES (102,10002)")
    affected = sql("game-b", "SELECT r.request_id,r.recipient,g.recipient FROM request_receipt r "
                   "LEFT JOIN grant_record g ON g.request_id=r.request_id "
                   "WHERE g.request_id IS NULL OR g.recipient<>r.recipient ORDER BY r.request_id")
    save("incident.json", dict(at=incident_at, timeZone="UTC", report="쿠폰 수령자 변경 신고",
         baselineJobId=baseline["operationJobId"], affectedRows=affected,
         grants=int(sql("game-b", "SELECT COUNT(*) FROM grant_record"))))
    assert affected == "101\t10001\t90001", affected
    backup("game-b", "damaged")


def recover():
    baseline = json.loads((OUT / "baseline-b-verification.json").read_text())
    position = json.loads((OUT / "baseline-b-position.json").read_text())
    incident = json.loads((OUT / "incident.json").read_text())
    dump = command(COMPOSE + ["exec", "-T", "agent-b", "cat", baseline["backupFile"]])
    (OUT / "job-16-backup.sql").write_bytes(dump)
    expected = re.search(rb"(?:SOURCE|MASTER)_LOG_FILE='([^']+)', (?:SOURCE|MASTER)_LOG_POS=(\d+)", dump)
    assert expected and expected[1].decode() == position["file"] and int(expected[2]) == position["position"]
    sql("game-b", "FLUSH BINARY LOGS", schema=None)
    archive = command(COMPOSE + ["exec", "-T", "--user", "0", "game-b", "cat", "/var/lib/mysql/" + position["file"]])
    (OUT / position["file"]).write_bytes(archive)
    command(COMPOSE + ["exec", "-T", "recovery", "sh", "-c", "cat > /tmp/coupon-binlog"], archive)
    decoded = command(COMPOSE + ["exec", "-T", "recovery", "mysqlbinlog", "--verify-binlog-checksum",
                      "--base64-output=DECODE-ROWS", "-vv", "/tmp/coupon-binlog"]).decode()
    (OUT / "decoded-binlog.txt").write_text(decoded)
    # Discover a changed recipient from the incident's reconciliation result, then locate
    # the enclosing transaction in decoded logs. No pre-recorded stop position is used.
    request_id, original, damaged = map(int, incident["affectedRows"].split("\t"))
    blocks = re.split(r"(?m)(?=^# at \d+$)", decoded)
    transaction_start = None
    candidates = []
    for block in blocks:
        offset = re.match(r"# at (\d+)", block)
        if not offset: continue
        if "Anonymous_GTID" in block or re.search(r"\bGTID\b", block):
            transaction_start = int(offset[1])
        if ("### UPDATE `coupon_lab`.`grant_record`" in block and
                f"@1={request_id} " in block and f"@3={damaged} " in block):
            candidates.append(dict(stop=transaction_start, eventOffset=int(offset[1]), evidence=block))
    assert len(candidates) == 1 and candidates[0]["stop"] is not None, candidates
    stop = candidates[0]["stop"]
    assert position["position"] < stop
    save("boundary-discovery.json", dict(incident=incident, candidates=candidates,
         selectedStop=stop, start=position, reason="신고 시각 이후 기록을 검토하고 영향 지급 ID의 수령자 변경을 포함하는 트랜잭션 시작 직전까지 재생"))
    replay = command(COMPOSE + ["exec", "-T", "recovery", "mysqlbinlog", "--verify-binlog-checksum",
                     f"--start-position={position['position']}", f"--stop-position={stop}", "/tmp/coupon-binlog"])
    (OUT / "job-16-replay.sql").write_bytes(replay)
    assert not sql("recovery", "SHOW DATABASES LIKE 'coupon_lab'", schema=None), "Recovery schema already exists"
    sql("recovery", "CREATE DATABASE coupon_lab", schema=None)
    command(mysql_args("recovery") + ["coupon_lab"], dump)
    focus = "SELECT request_id,recipient FROM grant_record WHERE request_id IN (101,102) ORDER BY request_id"
    dump_rows = sql("recovery", focus)
    assert dump_rows == ""
    command(mysql_args("recovery") + ["--binary-mode", "coupon_lab"], replay)
    restored = sql("recovery", focus)
    assert restored == f"{request_id}\t{original}", restored
    correction = sql("game-b", f"UPDATE grant_record SET recipient={original} "
                     f"WHERE request_id={request_id} AND recipient={damaged}; SELECT ROW_COUNT()")
    assert correction == "1"
    final = sql("game-b", focus)
    assert final == "101\t10001\n102\t10002"
    save("platform-pitr.json", dict(baselineJobId=baseline["operationJobId"], backupTaskId=baseline["backupTaskId"],
         backupFile=baseline["backupFile"], dumpSha256=hashlib.sha256(dump).hexdigest(),
         dumpBytes=len(dump), binlogBytes=len(archive), binlogSha256=hashlib.sha256(archive).hexdigest(),
         start=position, stop=stop, dumpOnlyRows=dump_rows, pitrRows=restored,
         correctedSourceRows=final, modifiedRows=1))
    backup("game-b", "corrected")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["setup", "lock", "benchmark", "backup", "incident", "recover", "task-evidence", "overlap", "fault", "verify-pitr", "environment"])
    parser.add_argument("--out", required=True)
    parser.add_argument("--hold", type=int, default=120)
    parser.add_argument("--game", choices=["game-a", "game-b"], default="game-a")
    parser.add_argument("--label", default="baseline")
    args = parser.parse_args()
    OUT = ROOT / args.out
    OUT.mkdir(parents=True, exist_ok=True)
    save(args.stage + "-invocation-" + str(time.time_ns()) + ".json", dict(at=now(), args=vars(args),
         gitCommit=command(["git", "rev-parse", "HEAD"]).decode().strip(),
         scriptSha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
         workingTree=command(["git", "status", "--short"]).decode()))
    if args.stage == "setup": setup()
    elif args.stage == "lock": lock(args.hold)
    elif args.stage == "benchmark": benchmark()
    elif args.stage == "incident": incident()
    elif args.stage == "recover": recover()
    elif args.stage == "task-evidence": task_evidence()
    elif args.stage == "verify-pitr": verify_pitr()
    elif args.stage == "environment": environment()
    elif args.stage == "overlap": agents_trial()
    elif args.stage == "fault": agents_trial(True)
    else: backup(args.game, args.label)
