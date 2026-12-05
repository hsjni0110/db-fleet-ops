"""Repair the local Compose target credential if needed and verify its live lock API."""
import argparse
from getpass import getpass
from contextlib import contextmanager
import json
import os
from pathlib import Path
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener
import uuid

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ["docker", "compose", "exec", "-T"]
LOCAL_HTTP = build_opener(ProxyHandler({}))


def api(url, method="GET", payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    request = Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    with LOCAL_HTTP.open(request, timeout=8) as response:
        return json.load(response)


def repair_if_needed(url, database):
    result = api(url + "/health-checks", "POST")
    if result["connectionSuccess"]:
        return
    if result["message"] not in {
        "Unsupported encrypted credential format.",
        "저장된 접속 비밀번호의 형식을 읽을 수 없습니다. 현재 비밀번호로 접속 정보를 다시 저장하세요.",
    }:
        raise RuntimeError("연결 점검 실패: " + result["message"])
    # Keep the account that is already registered. Never replace a restricted user with root.
    username = subprocess.check_output(
        COMPOSE + ["metadata-mysql", "sh", "-ec",
                   'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE"'],
        input=f"SELECT username FROM database_credential WHERE database_id={int(database['id'])};\n",
        text=True, cwd=ROOT).strip()
    if not username or "\n" in username:
        raise RuntimeError("대상 DB에 연결된 계정 하나를 확인할 수 없습니다.")
    if username == "root":
        password = subprocess.check_output(
            COMPOSE + ["target-mysql", "sh", "-ec", 'printf %s "$MYSQL_ROOT_PASSWORD"'],
            text=True, cwd=ROOT)
    else:
        password = getpass(f"{username} 계정의 현재 MySQL 비밀번호: ")
    fields = ("name", "host", "port", "databaseName", "engine", "environment", "serviceName",
              "owner", "description", "assignedAgentId", "businessVerificationProfileKey")
    payload = {field: database[field] for field in fields}
    api(url, "PATCH", dict(payload, username=username, password=password))
    if not api(url + "/health-checks", "POST")["connectionSuccess"]:
        raise RuntimeError("접속 정보 갱신 후 연결 점검 실패")


@contextmanager
def mysql_session(schema):
    command = COMPOSE + ["target-mysql", "sh", "-ec",
                         'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --unbuffered --batch '
                         '--skip-column-names --user=root --database="$1"', "mysql", schema]
    with subprocess.Popen(command, cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          text=True, bufsize=1) as proc:
        try:
            yield proc
        finally:
            proc.stdin.close()
            proc.wait(timeout=30)
            if proc.returncode:
                raise RuntimeError("MySQL 실험 세션 종료 오류")


def send(session, sql):
    session.stdin.write(sql + ";\n")
    session.stdin.flush()


def number(session):
    return int(session.stdout.readline().strip())


def verify(url, schema):
    lock_url = url + "/diagnostics/lock-waits"
    api(lock_url)  # Check the deployed query and its permissions before starting transactions.
    table = "fleetops_lock_probe_" + uuid.uuid4().hex
    with mysql_session(schema) as control:
        send(control, f"CREATE TABLE {table} (id INT PRIMARY KEY) ENGINE=InnoDB")
        send(control, f"INSERT INTO {table} VALUES (1)")
        send(control, "SELECT 1")
        if number(control) != 1:
            raise RuntimeError("실험 테이블 초기화 실패")
        try:
            with mysql_session(schema) as blocker, mysql_session(schema) as waiter:
                hold = f"SELECT id FROM {table} WHERE id=1 FOR UPDATE"
                send(blocker, "START TRANSACTION")
                send(blocker, hold)
                if number(blocker) != 1:
                    raise RuntimeError("실험 행 잠금 실패")
                send(blocker, "SELECT CONNECTION_ID()")
                blocking = number(blocker)
                try:
                    send(waiter, "SET SESSION innodb_lock_wait_timeout=15")
                    send(waiter, "SELECT CONNECTION_ID()")
                    waiting = number(waiter)
                    send(waiter, "START TRANSACTION")
                    send(waiter, hold)
                    deadline = time.monotonic() + 10
                    while time.monotonic() < deadline:
                        rows = api(lock_url)
                        pair = next((r for r in rows if (r["waitingThreadId"], r["blockingThreadId"])
                                     == (waiting, blocking)), None)
                        if pair:
                            print("경합 중 HTTP 200", json.dumps(pair, ensure_ascii=False), flush=True)
                            break
                        time.sleep(0.15)
                    else:
                        raise RuntimeError("두 CONNECTION_ID()와 일치하는 잠금 대기를 확인하지 못했습니다.")
                finally:
                    send(blocker, "ROLLBACK")
                if number(waiter) != 1:
                    raise RuntimeError("잠금 해제 후 대기 쿼리가 완료되지 않았습니다.")
                send(waiter, "ROLLBACK")
            if any((r["waitingThreadId"], r["blockingThreadId"]) == (waiting, blocking)
                   for r in api(lock_url)):
                raise RuntimeError("롤백 후에도 같은 세션 쌍이 조회됩니다.")
            print(f"해제 후 HTTP 200: 대기 {waiting} → 보유 {blocking} 관계 사라짐")
        finally:
            send(control, f"DROP TABLE {table}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database-id", type=int, default=1)
    parser.add_argument("--api-port", type=int, default=int(os.getenv("API_PORT", "8080")))
    args = parser.parse_args()
    url = f"http://127.0.0.1:{args.api_port}/api/v1/database-instances/{args.database_id}"
    try:
        database = api(url)
        if (database["host"], database["port"], database["engine"]) != ("target-mysql", 3306, "MYSQL"):
            raise RuntimeError("이 실험은 로컬 Compose target-mysql:3306 전용입니다.")
        repair_if_needed(url, database)
        print("연결 점검 성공", flush=True)
        verify(url, database["databaseName"])
    except HTTPError as error:
        sys.exit(f"{error.geturl()} HTTP {error.code}: {error.read().decode()}")
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
