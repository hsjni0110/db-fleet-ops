#!/usr/bin/env python3
"""Compare a logical restore against position-based recovery on disposable MySQL servers."""

import argparse
import hashlib
import json
from datetime import datetime, timezone
from coupon_reconciliation import FOCUS, GRANT_A, GRANT_B, INCIDENT, MISMATCH, SIZES, seed_sql
from functools import cache
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

COMPOSE_FILE = Path(__file__).resolve().parents[1] / "infra/mysql/pitr/compose.yml"
DATABASE = "pitr_rehearsal"
BACKUP_POSITION = re.compile(
    rb"^-- CHANGE (?:REPLICATION SOURCE TO SOURCE|MASTER TO MASTER)_LOG_FILE="
    rb"'(mysql-bin\.\d+)', (?:SOURCE|MASTER)_LOG_POS=(\d+);\r?$", re.MULTILINE
)


class InvalidReplay(ValueError):
    """A replay range or artifact failed preflight."""


@cache
def compose_command():
    for command in (("docker", "compose"), ("docker-compose",)):
        try:
            subprocess.run([*command, "version"], capture_output=True, check=True, timeout=10)
        except (FileNotFoundError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            continue
        return command
    raise SystemExit("Docker Compose is required. Check `docker compose version` or `docker-compose version`.")


def compose(*args, data=None, timeout=120):
    return subprocess.run(
        [*compose_command(), "-f", str(COMPOSE_FILE), *args],
        input=data, stdout=subprocess.PIPE, check=True, timeout=timeout,
    ).stdout


def exec_mysql(service, *args, data=None):
    return compose("exec", "-T", service, "mysql", "-uroot", "--batch",
                   "--skip-column-names", *args, data=data)


def master_position():
    file, offset, *_ = exec_mysql("source", "-e", "SHOW MASTER STATUS").split(b"\t")
    return file.decode("ascii"), int(offset)


def dump_position(dump):
    match = BACKUP_POSITION.search(dump)
    if match is None:
        raise InvalidReplay("dump snapshot does not contain a supported binary log position")
    return match[1].decode("ascii"), int(match[2])


def prepare_replay(archive, digest, start, stop):
    if start[0] != stop[0] or archive.name != start[0] or not 4 <= start[1] < stop[1]:
        raise InvalidReplay("invalid or rotated binary log range")
    if not archive.is_file():
        raise InvalidReplay("binary log is missing")
    log_bytes = archive.read_bytes()
    if hashlib.sha256(log_bytes).digest() != digest:
        raise InvalidReplay("binary log checksum mismatch")
    if stop[1] >= len(log_bytes):
        raise InvalidReplay("binary log stop position is outside the archive")
    remote = "/tmp/pitr-input-binlog"
    compose("exec", "-T", "recovery", "sh", "-c", 'cat > "$1"', "sh", remote, data=log_bytes)
    decoded = compose("exec", "-T", "recovery", "mysqlbinlog",
                      "--verify-binlog-checksum", "--base64-output=DECODE-ROWS", "-v", remote)
    boundaries = {int(offset) for offset in re.findall(rb"^# at (\d+)\s*$", decoded, re.MULTILINE)}
    if not {start[1], stop[1]}.issubset(boundaries):
        raise InvalidReplay("replay positions must identify binary log event boundaries")
    return compose(
        "exec", "-T", "recovery", "mysqlbinlog", "--verify-binlog-checksum",
        f"--start-position={start[1]}", f"--stop-position={stop[1]}", remote,
    )


def restore(dump, replay=b""):
    exec_mysql("recovery", "-e", f"DROP DATABASE IF EXISTS {DATABASE}; CREATE DATABASE {DATABASE}")
    start = time.monotonic()
    exec_mysql("recovery", DATABASE, data=dump)
    dump_seconds = time.monotonic() - start
    replay_start = time.monotonic()
    if replay:
        exec_mysql("recovery", "--binary-mode", data=replay)
    rows = exec_mysql("recovery", DATABASE, "-e", FOCUS)
    return rows, time.monotonic() - start, dump_seconds, time.monotonic() - replay_start


def require_rejected(label, action):
    try:
        action()
    except InvalidReplay as error:
        print(f"PASS {label}: {error}")
    else:
        raise AssertionError(f"{label} replay was accepted")


def run(scratch, size):
    started_at = datetime.now(timezone.utc).isoformat()
    compose("up", "-d", "--wait", "--wait-timeout", "90", timeout=600)
    try:
        version = compose("exec", "-T", "recovery", "mysqlbinlog", "--version")
    except subprocess.CalledProcessError as error:
        raise SystemExit("The recovery container cannot run mysqlbinlog. Check the image and platform.") from error
    print(f"Recovery tool: {version.decode().strip()}", flush=True)
    source_uuid = exec_mysql("source", "-e", "SELECT @@server_uuid")
    recovery_uuid = exec_mysql("recovery", "-e", "SELECT @@server_uuid")
    if not source_uuid.strip() or not recovery_uuid.strip() or source_uuid == recovery_uuid:
        raise RuntimeError("source and recovery server must be distinct")
    exec_mysql("source", "-e", f"CREATE DATABASE {DATABASE}")
    exec_mysql("source", DATABASE, data=seed_sql(size).encode())
    issued = int(exec_mysql("source", DATABASE, "-e", "SELECT COUNT(*) FROM coupon"))
    if issued != size:
        raise AssertionError("coupon seed count mismatch")
    dump_start = time.monotonic()
    dump = compose("exec", "-T", "source", "mysqldump", "-uroot",
                   "--single-transaction", "--source-data=2", "--set-gtid-purged=OFF",
                   "--databases", DATABASE)
    start = dump_position(dump)
    dump_seconds = time.monotonic()-dump_start
    (scratch / "backup.sql").write_bytes(dump)
    exec_mysql("source", DATABASE, "-e", "ANALYZE TABLE coupon, grant_record")
    sizes = exec_mysql("source", "-e", "SET SESSION information_schema_stats_expiry=0; SELECT TABLE_NAME, TABLE_ROWS, DATA_LENGTH, INDEX_LENGTH "
                       f"FROM information_schema.TABLES WHERE TABLE_SCHEMA='{DATABASE}'")
    print(f"Issued {issued} coupons; dump {len(dump)} bytes in {dump_seconds:.3f}s")
    exec_mysql("source", DATABASE, "-e", GRANT_A)
    stop = master_position()
    exec_mysql("source", DATABASE, "-e", INCIDENT)
    exec_mysql("source", DATABASE, "-e", GRANT_B)
    after_incident = master_position()
    if start[0] != stop[0] or after_incident[0] != stop[0] or stop[1] >= after_incident[1]:
        raise InvalidReplay("binary log rotated or incident did not advance the log")
    damaged = exec_mysql("source", DATABASE, "-e", FOCUS)
    if damaged != b"101\t90001\n102\t10002\n" or int(exec_mysql("source", DATABASE, "-e", MISMATCH)) != 1:
        raise AssertionError(f"unexpected incident data: {damaged!r}")
    exec_mysql("source", "-e", "FLUSH BINARY LOGS")
    archive = scratch / start[0]
    # Read the mounted data directory from inside the container.
    log_bytes = compose("exec", "-T", "--user", "0", "source", "cat", f"/var/lib/mysql/{start[0]}")
    digest = hashlib.sha256(log_bytes).digest()
    archive.write_bytes(log_bytes)
    require_rejected("missing log", lambda: prepare_replay(scratch / "missing" / archive.name, digest, start, stop))
    require_rejected("invalid position", lambda: prepare_replay(archive, digest, start, start))
    require_rejected("position inside an event",
                     lambda: prepare_replay(archive, digest, start, (stop[0], stop[1] + 1)))
    require_rejected("different log", lambda: prepare_replay(archive, digest, start, ("mysql-bin.999999", stop[1])))
    corrupt = scratch / "corrupt" / archive.name
    corrupt.parent.mkdir()
    corrupt.write_bytes(archive.read_bytes()[:-1])
    require_rejected("corrupt log", lambda: prepare_replay(corrupt, digest, start, stop))
    baseline, baseline_seconds, _, _ = restore(dump)
    replay_start = time.monotonic()
    replay = prepare_replay(archive, digest, start, stop)
    preparation = time.monotonic() - replay_start
    (scratch / "replay.sql").write_bytes(replay)
    recovered, recovery_seconds, replay_dump_seconds, replay_seconds = restore(dump, replay)
    if baseline or recovered != b"101\t10001\n":
        raise AssertionError(f"unexpected grants: dump={baseline!r}, PITR={recovered!r}")
    print(f"Binlog {start} -> {stop}; dump restore {baseline_seconds:.3f}s; "
          f"log preparation {preparation:.3f}s; restore with replay {recovery_seconds:.3f}s")
    print("Incident rows:", damaged.decode().strip(), "PITR rows:", recovered.decode().strip(), sep="\n")
    # Only correct the known bad value on this disposable source. Preserve post-cutoff grant 102.
    recipient = int(recovered.split()[1])
    exec_mysql("source", DATABASE, "-e",
               f"UPDATE grant_record SET recipient={recipient} WHERE request_id=101 AND recipient=90001")
    final = exec_mysql("source", DATABASE, "-e", FOCUS)
    rule_start = time.monotonic()
    violations = int(exec_mysql("source", DATABASE, "-e", MISMATCH))
    rule_seconds = time.monotonic() - rule_start
    if final != b"101\t10001\n102\t10002\n" or violations:
        raise AssertionError(f"unexpected reconciliation: {final!r}, violations={violations}")
    print("Corrected rows:", final.decode().strip(), "PASS recipient mismatches=0", sep="\n")
    result = dict(startedAt=started_at, completedAt=datetime.now(timezone.utc).isoformat(),
                  issued=issued, grants=int(exec_mysql("source", DATABASE, "-e", "SELECT COUNT(*) FROM grant_record")),
                  mysqlVersion=exec_mysql("source", "-e", "SELECT @@version").decode().strip(),
                  recoveryTool=version.decode().strip(), tableBytes=sizes.decode(),
                  dumpBytes=len(dump), binlogBytes=len(log_bytes), replaySqlBytes=len(replay),
                  dumpSha256=hashlib.sha256(dump).hexdigest(), binlogSha256=digest.hex(),
                  start=start, stop=stop, dumpSeconds=dump_seconds,
                  baselineRestoreSeconds=baseline_seconds, logPreparationSeconds=preparation,
                  pitrDumpRestoreSeconds=replay_dump_seconds, logReplayAndReadSeconds=replay_seconds,
                  ruleSeconds=rule_seconds, baseline=baseline.decode(), recovered=recovered.decode(),
                  corrected=final.decode(), violations=violations,
                  codeCommit=subprocess.check_output(["git", "rev-parse", "HEAD"]).decode().strip())
    (scratch / "result.json").write_text(json.dumps(result, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--coupons", type=int, choices=SIZES, default=10)
    parser.add_argument("--evidence", type=Path, help="New directory for persistent dump, binlog, replay and metrics")
    args = parser.parse_args()
    print(f"Compose command: {' '.join(compose_command())}", flush=True)
    with tempfile.TemporaryDirectory(prefix="dbfleet-pitr-") as directory:
        os.environ["COMPOSE_PROJECT_NAME"] = Path(directory).name.lower().replace("_", "-")
        try:
            compose("ps", "--quiet")
        except subprocess.CalledProcessError as error:
            raise SystemExit("Docker Compose could not reach the Docker engine. Check `docker info`.") from error
        try:
            evidence = args.evidence or Path(directory)
            if args.evidence:
                evidence.mkdir(parents=True, exist_ok=False)
            run(evidence, args.coupons)
        finally:
            compose("down", "--timeout", "5")
