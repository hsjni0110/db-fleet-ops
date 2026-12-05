#!/usr/bin/env python3
"""Cross-check saved experiment artifacts without contacting or modifying databases."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / "docs/experiments/coupon-20261205"


def read(name):
    return json.loads((EVIDENCE / name).read_text())


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify():
    checks = []
    held, released = read("lock-held.json"), read("lock-released.json")
    assert held["waitingConnection"] == held["pair"]["waitingThreadId"] == released["waitingConnection"]
    assert held["blockingConnection"] == held["pair"]["blockingThreadId"] == released["blockingConnection"]
    assert released["response"] == "completed" and released["lockWaits"] == []
    checks.append("쿠폰 요청 연결 ID와 API 차단 관계가 일치하고 해제 후 완료·관계 소멸 확인")
    benchmarks = read("benchmark.json")
    assert len(benchmarks) == 9
    assert all(r["completed"] == 8 and r["timeouts"] == 0 for r in benchmarks)
    assert all(r["maxObservedWaits"] > 0 for r in benchmarks if r["sameCoupon"] and r["delayAfterLock"])
    checks.append("세 조건 각 3회, 각 8건 완료·타임아웃 0건, 잠금 후 지연의 차단 관측 확인")
    pitr = read("platform-pitr.json")
    assert digest(EVIDENCE / "job-16-backup.sql") == pitr["dumpSha256"]
    assert digest(EVIDENCE / pitr["start"]["file"]) == pitr["binlogSha256"]
    chain = read("backup-task-chain.json")
    assert chain[0]["jobId"] == pitr["baselineJobId"] and chain[0]["taskId"] == pitr["backupTaskId"]
    assert chain[0]["result"]["checksumSha256"] == pitr["dumpSha256"]
    assert read("boundary-discovery.json")["selectedStop"] == pitr["stop"]
    assert pitr["dumpOnlyRows"] == "" and pitr["pitrRows"] == "101\t10001"
    assert pitr["correctedSourceRows"] == "101\t10001\n102\t10002"
    checks.append("플랫폼 Job→Task→덤프 해시·시작 위치→발견한 종료 경계→101 복구·102 보존 연결 확인")
    damaged, corrected = read("damaged-verification.json"), read("corrected-verification.json")
    assert damaged["totalRowCount"] == corrected["totalRowCount"] == 13
    assert damaged["technicalStatus"] == corrected["technicalStatus"] == "VERIFIED"
    assert damaged["businessVerification"]["ruleResults"][0]["violationCount"] == 1
    assert corrected["businessVerification"]["ruleResults"][0]["violationCount"] == 0
    assert read("pitr-copy-verification.json")["businessVerification"]["status"] == "VERIFIED"
    checks.append("같은 13행의 오류 1건·교정 0건과 별도 PITR 복구본 Agent 검증 확인")
    for size in (100000, 1000000):
        for repeat in (3, 4):
            prefix = f"scale-{size}-r{repeat}"
            r = read(prefix + "/result.json")
            assert r["issued"] == size and r["grants"] == size // 10 + 2
            assert r["violations"] == 0 and r["recovered"] == "101\t10001\n"
            assert r["corrected"] == "101\t10001\n102\t10002\n"
            assert digest(EVIDENCE / prefix / "backup.sql") == r["dumpSha256"]
            assert digest(EVIDENCE / prefix / r["start"][0]) == r["binlogSha256"]
    checks.append("MySQL 10만·100만 각 2회 최종 반복의 건수·덤프·binlog 해시·복구·교정 결과 확인")
    for folder, label in (("", "overlap"), ("", "fault"),
                          ("overlap-captured-r2/", "overlap"), ("fault-captured/", "fault")):
        a = read(folder + label + "-a-final.json")["job"]
        b = read(folder + label + "-b-job.json")
        assert a["status"] == b["status"] == "SUCCEEDED"
        assert a["startedAt"] < b["createdAt"] < b["finishedAt"] < a["finishedAt"]
        if label == "fault":
            timeline = read(folder + label + "-timeline.json")
            assert any(any(t["status"] == "QUEUED" for t in s["tasksA"]) for s in timeline)
            assert read(folder + label + "-a-final.json")["tasks"][0]["attempt"] == 2
    checks.append("동시 작업·장애 실험 각각 2회에서 A 구간 안의 B 완료, 장애 후 Task 재대기·2차 성공 확인")
    heartbeat = "heartbeat-fix-r2/"
    before, offline, recovered = (read(heartbeat + name + ".json")
                                  for name in ("before", "offline", "recovered"))
    assert before["a"]["status"] == "ONLINE"
    assert offline["a"]["status"] == offline["detail"]["status"] == "OFFLINE"
    assert offline["a"]["heartbeatDelaySeconds"] >= 60
    assert recovered["a"]["status"] == recovered["detail"]["status"] == "ONLINE"
    assert recovered["a"]["lastHeartbeatAt"] > before["a"]["lastHeartbeatAt"]
    assert all(row["b"]["status"] == "ONLINE" for row in (before, offline, recovered))
    heartbeat_result = read(heartbeat + "result.json")
    assert heartbeat_result["passed"]
    assert all((ROOT / p).exists() for p in heartbeat_result["screenshots"])
    checks.append("heartbeat 60초 만료 후 목록·상세 OFFLINE, 재시작 후 새 신호로 ONLINE, B ONLINE 유지 확인")
    document = ROOT / "docs/experiments/coupon-recovery.md"
    links = re.findall(r"\]\(([^)]+)\)", document.read_text())
    for link in links:
        if not link.startswith(("http:", "https:", "#")):
            assert (document.parent / link.split("#")[0]).exists(), link
    checks.append("기준 문서의 모든 로컬 이미지·코드·원본 로그 링크 존재 확인")
    result = dict(at=datetime.now(timezone.utc).isoformat(), passed=True, checks=checks)
    (EVIDENCE / "evidence-verification.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    verify()
