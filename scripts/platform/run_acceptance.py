#!/usr/bin/env python3
"""제품 API 이력을 수집하고, 테스트가 남긴 원시 행/ACK로 HA와 PITR를 따로 판정한다."""
import argparse
import datetime as dt
import json
from pathlib import Path
import urllib.request


def verify(evidence):
    try:
        for key in ("runId", "databaseId", "mode"):
            if not evidence[key]:
                raise ValueError(f"{key} 누락")
        if evidence["mode"] == "BLOCKED":
            transition = evidence["transition"]
            if not all(isinstance(evidence[key], str) and evidence[key].strip()
                       for key in ("beforePrimary", "afterPrimary")):
                raise ValueError("차단 전후 Primary 식별 누락")
            safe = (transition["state"] == "BLOCKED"
                    and transition["serviceRestored"] is False
                    and transition["serviceRestoredAt"] is None
                    and evidence["beforePrimary"] == evidence["afterPrimary"])
            if not transition["reason"]:
                raise ValueError("차단 근거 누락")
            return {"status": "BLOCKED" if safe else "FAIL", "serviceRestored": False}
        if evidence["mode"] not in ("HA", "PITR"):
            raise ValueError("알 수 없는 판정 기준")
        if not isinstance(evidence["cutoff"], str):
            raise ValueError("cutoff 시각 형식 오류")
        cutoff = dt.datetime.fromisoformat(evidence["cutoff"].replace("Z", "+00:00"))
        if cutoff.tzinfo is None:
            raise ValueError("cutoff 시간대 누락")
        if evidence["quiesced"] is not True or not all(
                isinstance(evidence[key], str) and evidence[key].strip()
                for key in ("sourceUuid", "targetUuid")):
            raise ValueError("비교 시점/출처 증거 누락")
        before, after = rows(evidence["before"]), rows(evidence["after"])
        required = rows(evidence["acknowledged"]) if evidence["mode"] == "HA" else before
        if not required:
            raise ValueError("검증할 트랜잭션이 없음")
        if not required.issubset(before):
            raise ValueError("장애 전 snapshot에 ACK 거래가 없음")
        lost = len(required - after)
        unexpected = len(after - before) if evidence["mode"] == "PITR" else 0
        duplicate = len(evidence["after"]) - len({row[0] for row in evidence["after"]})
        return {"status": "FAIL" if lost or unexpected or duplicate else "PASS",
                "missingOrChanged": lost, "unexpectedPitrRows": unexpected,
                "duplicateEffects": duplicate, "mode": evidence["mode"]}
    except (KeyError, TypeError, ValueError, IndexError) as error:
        return {"status": "INCONCLUSIVE", "reason": str(error)}


def rows(values):
    if not isinstance(values, list) or any(
            not isinstance(row, list) or len(row) != 2
            or any(type(value) is not int for value in row) for row in values):
        raise ValueError("행은 [요청 ID, 결제 금액] 배열이어야 함")
    return {tuple(row) for row in values}


# 자격 증명·작업 payload·SQL·승인 토큰을 수집하지 않는 허용 목록이다.
FIELDS = {"id", "instanceId", "databaseId", "clusterId", "hostId", "agentId", "jobId",
          "targetDatabaseId", "primaryDatabaseId", "targetInstanceId", "sourceInstanceId", "primaryInstanceId",
          "serverUuid", "sourceUuid", "targetUuid", "artifactId", "candidateId", "runId",
          "state", "status", "resultCode", "routingState", "jobType", "intent", "ownership", "topologyVersion", "scope",
          "createdAt", "startedAt", "finishedAt", "observedAt", "completedAt", "confirmedAt", "confirmedFile", "confirmedPosition",
          "eligible", "protectionState", "serviceRestored", "serviceRestoredAt",
          "protectionBackupJobId", "desiredReplicas", "minimumReplicas", "maximumReplicas",
          "attempts", "blocked", "requiresInspection", "inProgress"}


def summary(value):
    if isinstance(value, list):
        return [summary(item) for item in value]
    if isinstance(value, dict):
        return {key: summary(item) for key, item in value.items()
                if key in FIELDS or key in ("incidents", "transitions", "content", "statistics", "assessment")}
    return value


def collect(base_url, database_id, cluster_id):
    paths = [f"/api/v1/database-instances/{database_id}",
             f"/api/v1/database-instances/{database_id}/topology",
             f"/api/databases/{database_id}/protection/artifacts",
             f"/api/v1/database-instances/{database_id}/recoveries",
             "/api/v1/jobs",
             f"/api/clusters/{cluster_id}", f"/api/clusters/{cluster_id}/ha",
             f"/api/clusters/{cluster_id}/replicas"]
    def get(path):
        with urllib.request.urlopen(base_url.rstrip("/") + path, timeout=20) as response:
            return json.load(response)

    result = {"capturedAt": dt.datetime.now(dt.timezone.utc).isoformat(), "api": {}}
    for path in paths:
        value = get(path)
        if path.endswith("/protection/artifacts"):
            page_size = 100
            page = value
            while len(page) == page_size:
                page = get(path + f"?offset={len(value)}")
                value.extend(page)
        if path == "/api/v1/jobs":
            value = [job for job in value if job.get("targetDatabaseId") == database_id]
        result["api"][path] = summary(value)
    if result["api"][f"/api/clusters/{cluster_id}"].get("primaryDatabaseId") != database_id:
        raise ValueError("클러스터와 논리 DB의 연결이 일치하지 않음")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("verify", help="행/ACK 증거를 다시 판정한다. 전체 수용 통과와 별개이다.")
    check.add_argument("evidence", type=Path)
    capture = sub.add_parser("collect", help="이미 실행한 제품 수명의 이력을 읽기 전용으로 수집한다.")
    capture.add_argument("--base-url", required=True)
    capture.add_argument("--database-id", required=True, type=int)
    capture.add_argument("--cluster-id", required=True)
    capture.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if args.command == "verify":
        try:
            result = verify(json.loads(args.evidence.read_text()))
        except (OSError, ValueError) as error:
            result = {"status": "INCONCLUSIVE", "reason": str(error)}
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return {"PASS": 0, "FAIL": 1, "INCONCLUSIVE": 2, "BLOCKED": 3}[result["status"]]
    result = collect(args.base_url, args.database_id, args.cluster_id)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
