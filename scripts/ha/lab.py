"""고정된 실험 프로젝트만 관리하는 MySQL 3노드 실행 도구."""
import argparse
from datetime import datetime, timezone
from functools import cache
import json
import hashlib
from pathlib import Path
import subprocess
import time
import uuid

import pymysql
from pymysql.constants import COMMAND

ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ROOT / 'infra/mysql/ha/compose.yml'
SERVICES = ('primary', 'replica-a', 'replica-b')
DATABASE = 'fleetops_ha_lab'
PROJECT = 'fleetops-ha-step00'


def compose(*args):
    return subprocess.check_output(['docker', 'compose', '-p', PROJECT, '-f', str(COMPOSE), *args],
                                   text=True, timeout=240)


@cache
def port(service):
    if service not in SERVICES:
        raise ValueError('실험 대상이 아닌 서비스')
    return int(compose('port', service, '3306').strip().rsplit(':', 1)[1])


def connect(service, role='admin', database=DATABASE):
    user, password = {'admin': ('root', 'lab-only-root'),
                      'writer': ('lab_writer', 'lab-only-writer'),
                      'reader': ('lab_reader', 'lab-only-reader')}[role]
    return pymysql.connect(host='127.0.0.1', port=port(service), user=user, password=password,
                           database=database, autocommit=True, connect_timeout=5,
                           read_timeout=70, write_timeout=15, charset='utf8mb4',
                           cursorclass=pymysql.cursors.DictCursor)


def sql(conn, statement, args=None):
    with conn.cursor() as cursor:
        cursor.execute(statement, args)
        return cursor.fetchall()


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, default=str) + '\n')


def new_run(label):
    run_id = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ') + '-' + uuid.uuid4().hex[:8]
    directory = ROOT / 'docs/experiments/ha/STEP-00' / (label + '-' + run_id)
    directory.mkdir(parents=True, exist_ok=False)
    return run_id, directory


def manifest(run_id):
    files = [*sorted((ROOT / 'scripts/ha').glob('*.py')), ROOT / 'scripts/ha/schema.sql',
             ROOT / 'scripts/ha/requirements.txt', COMPOSE, COMPOSE.parent / 'mysql.cnf']
    return {'run_id': run_id,
            'commit': subprocess.check_output(['git', '-C', str(ROOT), 'rev-parse', 'HEAD'], text=True).strip(),
            'image': json.loads(compose('config', '--format', 'json'))['services']['primary']['image'],
            'source_sha256': {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in files},
            'docker_resources': subprocess.check_output(['docker', 'info', '--format', '{{json .NCPU}} {{json .MemTotal}}'], text=True).strip(),
            'topology': require_ready()}


def wait_replicas():
    with connect('primary') as source:
        gtid = sql(source, 'SELECT @@GLOBAL.gtid_executed AS gtid')[0]['gtid']
    for service in SERVICES[1:]:
        with connect(service) as replica:
            result = sql(replica, 'SELECT WAIT_FOR_EXECUTED_GTID_SET(%s, 30) AS ready', (gtid,))[0]['ready']
            if result != 0:
                raise RuntimeError(f'{service}: GTID 적용 대기 실패')
    return gtid


def inspect_topology():
    result = {}
    for service in SERVICES:
        with connect(service) as conn:
            row = sql(conn, '''SELECT @@server_uuid AS uuid, @@server_id AS server_id,
                @@version AS version, @@gtid_mode AS gtid_mode, @@GLOBAL.gtid_executed AS executed_gtid,
                @@sync_binlog AS sync_binlog, @@innodb_flush_log_at_trx_commit AS flush_at_commit,
                @@GLOBAL.read_only AS read_only, @@GLOBAL.super_read_only AS super_read_only''')[0]
            if service != 'primary':
                status = sql(conn, 'SHOW REPLICA STATUS')[0]
                for field in ('Replica_IO_Running', 'Replica_SQL_Running', 'Retrieved_Gtid_Set',
                              'Seconds_Behind_Source', 'Last_IO_Errno', 'Last_SQL_Errno', 'Auto_Position'):
                    row[field] = status[field]
                filters = [value for key, value in status.items() if key.startswith('Replicate_') and value]
                if filters:
                    raise RuntimeError('실험에서 복제 필터를 허용하지 않음')
            result[service] = row
    return result


def require_ready():
    topology = inspect_topology()
    if len({r['uuid'] for r in topology.values()}) != 3:
        raise RuntimeError('UUID 중복')
    for service, row in topology.items():
        if row['gtid_mode'] != 'ON' or row['sync_binlog'] != 1 or row['flush_at_commit'] != 1:
            raise RuntimeError(f'{service}: 내구성/GTID 설정 불일치')
        if service != 'primary' and (row['Replica_IO_Running'] != 'Yes' or row['Replica_SQL_Running'] != 'Yes'
                                     or row['super_read_only'] != 1):
            raise RuntimeError(f'{service}: 정상 Replica가 아님')
    return topology


def start():
    compose('up', '-d', '--wait', '--wait-timeout', '180')
    port.cache_clear()
    with connect('primary', database=None) as conn:
        sql(conn, "CREATE USER IF NOT EXISTS 'lab_repl'@'%' IDENTIFIED BY 'lab-only-repl'")
        sql(conn, "GRANT REPLICATION SLAVE ON *.* TO 'lab_repl'@'%'")
        for statement in (ROOT / 'scripts/ha/schema.sql').read_text().split(';'):
            if statement.strip():
                sql(conn, statement)
    for service in SERVICES[1:]:
        with connect(service, database=None) as conn:
            sql(conn, 'SET PERSIST super_read_only=ON')
            status = sql(conn, 'SHOW REPLICA STATUS')
            if not status:
                sql(conn, """CHANGE REPLICATION SOURCE TO SOURCE_HOST='primary', SOURCE_PORT=3306,
                    SOURCE_USER='lab_repl', SOURCE_PASSWORD='lab-only-repl',
                    SOURCE_AUTO_POSITION=1, GET_SOURCE_PUBLIC_KEY=1""")
            sql(conn, 'START REPLICA')
    # 새 Replica의 스키마는 복제로 만들어지므로 DB 선택 전에 먼저 기다린다.
    with connect('primary') as conn:
        gtid = sql(conn, 'SELECT @@GLOBAL.gtid_executed AS gtid')[0]['gtid']
    for service in SERVICES[1:]:
        with connect(service, database=None) as conn:
            if sql(conn, 'SELECT WAIT_FOR_EXECUTED_GTID_SET(%s, 60) AS ready', (gtid,))[0]['ready'] != 0:
                raise RuntimeError('초기 복제 동기화 실패')
    print(json.dumps(require_ready(), ensure_ascii=False, indent=2))


def reset(run_id):
    # 이 도구의 고정 스키마만 초기화한다. 기존 배포 스키마는 접속 대상이 아니다.
    require_ready()
    with connect('primary') as conn:
        conn.begin()
        for table in ('effects', 'processed_requests', 'inventory', 'experiment'):
            sql(conn, 'DELETE FROM ' + table)
        sql(conn, 'INSERT INTO inventory VALUES (1, 10000)')
        sql(conn, 'INSERT INTO experiment VALUES (1, %s, 10000)', (run_id,))
        conn.commit()
        if sql(conn, 'SELECT COUNT(*) AS n FROM read_items')[0]['n'] != 100000:
            sql(conn, 'DELETE FROM read_items')
            with conn.cursor() as cursor:
                for first in range(1, 100001, 1000):
                    cursor.executemany('INSERT INTO read_items VALUES (%s, %s)',
                                       [(i, i % 100) for i in range(first, first + 1000)])
    wait_replicas()


def commit_without_reply(conn):
    # 테스트 전용: COMMIT을 전송하되 OK 패킷을 읽지 않고 외부 연결로 실제 commit을 확인한다.
    rid = sql(conn, 'SELECT request_id FROM processed_requests')[0]['request_id']
    conn._execute_command(COMMAND.COM_QUERY, 'COMMIT')
    try:
        with connect('primary') as observer:
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                if sql(observer, 'SELECT request_id FROM processed_requests WHERE request_id=%s', (rid,)):
                    break
                time.sleep(0.01)
            else:
                raise RuntimeError('COMMIT 완료를 별도 연결에서 확인하지 못함')
    finally:
        conn._force_close()
    raise pymysql.OperationalError(2013, '실험에서 COMMIT 응답을 읽기 전에 연결 차단')


def poison_replica(service, rid):
    if service not in SERVICES[1:]:
        raise ValueError('오류 주입은 격리 Replica에만 허용')
    with connect(service) as conn:
        sql(conn, 'STOP REPLICA')
        sql(conn, 'SET GLOBAL super_read_only=OFF')
        sql(conn, 'SET SESSION sql_log_bin=0')
        conn.begin()
        qty = sql(conn, 'SELECT quantity FROM processed_requests WHERE request_id=%s', (rid,))[0]['quantity']
        sql(conn, 'DELETE FROM effects WHERE request_id=%s', (rid,))
        sql(conn, 'DELETE FROM processed_requests WHERE request_id=%s', (rid,))
        sql(conn, 'UPDATE inventory SET stock=stock+%s WHERE id=1', (qty,))
        conn.commit()
        sql(conn, 'SET GLOBAL super_read_only=ON')


def restore_poisoned_replica(service, original):
    if service not in SERVICES[1:]:
        raise ValueError('실험 Replica만 복구 가능')
    with connect(service) as conn:
        sql(conn, 'SET GLOBAL super_read_only=OFF')
        sql(conn, 'SET SESSION sql_log_bin=0')
        conn.begin()
        for row in original['requests']:
            sql(conn, 'INSERT IGNORE INTO processed_requests VALUES (%s,%s,%s,%s)',
                (row['request_id'], row['payload_hash'], row['quantity'], json.dumps({'quantity': row['quantity']})))
        sql(conn, 'DELETE FROM effects')
        for row in original['effects']:
            sql(conn, 'INSERT INTO effects(effect_id,request_id,quantity) VALUES (%s,%s,%s)',
                (row['effect_id'], row['request_id'], row['quantity']))
        sql(conn, 'UPDATE inventory SET stock=%s WHERE id=1', (original['stock'],))
        conn.commit()
        sql(conn, 'SET GLOBAL super_read_only=ON')


def resume_replica(service):
    if service not in SERVICES[1:]:
        raise ValueError('Replica만 재개 가능')
    with connect(service) as conn:
        sql(conn, 'SET GLOBAL super_read_only=ON')
        sql(conn, 'START REPLICA')
    wait_replicas()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['up', 'status', 'down'])
    args = parser.parse_args()
    if args.command == 'up': start()
    elif args.command == 'status': print(json.dumps(require_ready(), ensure_ascii=False, indent=2))
    else:
        # 고정 프로젝트의 실험 볼륨만 제거한다. 사용자가 명시적으로 down을 실행한다.
        print(compose('down', '--volumes'))


if __name__ == '__main__':
    main()
