"""최소 재고 트랜잭션, 독립 원장 및 쓰기 정지 후 데이터 수집."""
from datetime import datetime, timezone
import hashlib
import json
import os
import threading
import uuid

import lab


class Ledger:
    def __init__(self, path, run_id):
        self.path = path
        self.file = path.open('x')
        self.lock = threading.Lock()
        self.attempts = 0
        self.closed = False
        self.append({'type': 'start', 'run_id': run_id})

    def append(self, event):
        with self.lock:
            event = dict(event, at=datetime.now(timezone.utc).isoformat())
            self.file.write(json.dumps(event) + '\n')
            self.file.flush()
            os.fsync(self.file.fileno())
            if event['type'] == 'request':
                self.attempts += 1

    def close(self):
        if not self.closed:
            self.append({'type': 'end', 'attempts': self.attempts})
            self.file.close()
            self.closed = True

    def events(self):
        with self.lock:
            return [json.loads(line) for line in self.path.read_text().splitlines()]


def purchase(conn, ledger, request_id, quantity, commit=None):
    if not isinstance(request_id, str) or not 1 <= len(request_id) <= 64 or type(quantity) is not int or quantity <= 0:
        raise ValueError('요청 ID와 양수 수량이 필요함')
    digest = hashlib.sha256(json.dumps({'quantity': quantity}, sort_keys=True).encode()).hexdigest()
    attempt = uuid.uuid4().hex
    ledger.append({'type': 'request', 'attempt_id': attempt, 'request_id': request_id,
                   'quantity': quantity, 'payload_hash': digest})
    status = 'ACK'
    conn.begin()
    try:
        try:
            lab.sql(conn, 'INSERT INTO processed_requests VALUES (%s,%s,%s,%s)',
                    (request_id, digest, quantity, json.dumps({'quantity': quantity})))
        except lab.pymysql.IntegrityError as error:
            if error.args[0] != 1062:
                raise
            # 중복 INSERT가 잡은 공유 잠금을 먼저 해제하고 확정된 불변 결과를 읽는다.
            conn.rollback()
            row = lab.sql(conn, 'SELECT payload_hash,result_json FROM processed_requests WHERE request_id=%s', (request_id,))[0]
            status = 'ACK' if row['payload_hash'] == digest else 'REJECTED'
            if status == 'ACK' and json.loads(row['result_json']) != {'quantity': quantity}:
                status = 'UNKNOWN'
        else:
            with conn.cursor() as cursor:
                cursor.execute('UPDATE inventory SET stock=stock-%s WHERE id=1 AND stock>=%s', (quantity, quantity))
                if cursor.rowcount != 1:
                    conn.rollback()
                    status = 'REJECTED'
                else:
                    cursor.execute('INSERT INTO effects(request_id,quantity) VALUES (%s,%s)', (request_id, quantity))
                    (commit or (lambda c: c.commit()))(conn)
    except lab.pymysql.OperationalError:
        # COMMIT 응답 유실을 실패로 단정하거나 같은 연결에서 자동 재실행하지 않는다.
        try:
            conn.rollback()
        except lab.pymysql.MySQLError:
            pass
        status = 'UNKNOWN'
    except Exception:
        conn.rollback()
        raise
    ledger.append({'type': 'result', 'attempt_id': attempt, 'status': status})
    return status


def snapshot(service, run_id, ledger, frozen_gtid=None):
    # 전용 실험에서만 사용한다. 쓰기를 차단한 시점의 GTID까지 적용하고 비교한다.
    with lab.connect('primary') as source:
        previous = lab.sql(source, 'SELECT @@GLOBAL.read_only AS ro, @@GLOBAL.super_read_only AS sro')[0]
        try:
            lab.sql(source, 'SET SESSION lock_wait_timeout=10')
            lab.sql(source, 'SET GLOBAL super_read_only=ON')
            fence = lab.sql(source, 'SELECT @@GLOBAL.super_read_only AS fenced, @@GLOBAL.gtid_executed AS gtid')[0]
            required = frozen_gtid or fence['gtid']
            # 이후 재시도 ACK가 과거 유실 판정에 섞이지 않도록 원장의 위치를 고정한다.
            position = sum(e['type'] in ('request', 'result') for e in ledger.events())
            with lab.connect(service) as conn:
                ready = lab.sql(conn, 'SELECT WAIT_FOR_EXECUTED_GTID_SET(%s, 30) AS ready', (required,))[0]['ready']
                lab.sql(conn, 'SET TRANSACTION ISOLATION LEVEL REPEATABLE READ')
                lab.sql(conn, 'START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY')
                meta = lab.sql(conn, 'SELECT run_id,initial_stock FROM experiment WHERE id=1')[0]
                if meta['run_id'] != run_id:
                    raise RuntimeError('다른 실험의 데이터')
                result = dict(meta, required_gtid=required, gtid_wait=ready, ledger_position=position,
                              quiesced=fence['fenced'] == 1, primary_super_read_only_at_capture=fence['fenced'],
                              stock=lab.sql(conn, 'SELECT stock FROM inventory WHERE id=1')[0]['stock'],
                              requests=lab.sql(conn, 'SELECT request_id,quantity,payload_hash,result_json FROM processed_requests ORDER BY request_id'),
                              effects=lab.sql(conn, 'SELECT effect_id,request_id,quantity FROM effects ORDER BY effect_id'))
                for row in result['requests']:
                    row['result_json'] = json.loads(row['result_json'])
                conn.commit()
                return result
        finally:
            lab.sql(source, 'SET GLOBAL super_read_only=%s', (previous['sro'],))
            lab.sql(source, 'SET GLOBAL read_only=%s', (previous['ro'],))


def summarize_reads(samples, duration):
    import math
    values = sorted(s['latency_ms'] for s in samples if s['status'] == 'OK')
    return {'offered': len(samples), 'completed': len(values),
            'dropped': sum(s['status'] == 'DROPPED' for s in samples),
            'errors': sum(s['status'] == 'ERROR' for s in samples),
            'completed_rps': len(values) / duration,
            'p50_ms': values[math.ceil(len(values) * .5) - 1] if values else None,
            'p95_ms': values[math.ceil(len(values) * .95) - 1] if values else None,
            'max_ms': values[-1] if values else None}


def read_load(service, rate, seconds, workers=4, metrics=None, connection_factory=None):
    import concurrent.futures
    import time
    if rate <= 0 or seconds <= 0 or workers <= 0:
        raise ValueError('부하·시간·worker 수는 양수여야 함')
    # ponytail: 고정 worker와 제한된 대기열만 사용한다. 대규모 분산 부하는 후속 범위다.
    slots = threading.BoundedSemaphore(workers * 2)
    local = threading.local()
    connections, samples, futures = [], [], []
    start = time.monotonic()

    def read(scheduled, index, metric_start):
        success = False
        try:
            if hasattr(local, 'conn') and time.monotonic() - local.connected_at >= 10:
                local.conn.close()
                with lock:
                    connections.remove(local.conn)
                del local.conn
            if not hasattr(local, 'conn'):
                local.conn = connection_factory() if connection_factory else lab.connect(service, 'reader')
                local.connected_at = time.monotonic()
                with lock:
                    connections.append(local.conn)
            query_start = time.monotonic()
            lab.sql(local.conn, 'SELECT SUM(quantity) AS total FROM read_items WHERE id >= %s', (1 + index % 1000,))
            success = True
            return {'status': 'OK', 'latency_ms': (time.monotonic() - scheduled) * 1000,
                    'query_ms': (time.monotonic() - query_start) * 1000}
        except lab.pymysql.MySQLError as error:
            return {'status': 'ERROR', 'code': error.args[0]}
        finally:
            if metrics:
                metrics.finish(metric_start, success)
            slots.release()

    lock = threading.Lock()
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            for index in range(round(rate * seconds)):
                scheduled = start + index / rate
                time.sleep(max(0, scheduled - time.monotonic()))
                metric_start = metrics.begin() if metrics else None
                if time.monotonic() - scheduled > 1 / rate or not slots.acquire(blocking=False):
                    samples.append({'status': 'DROPPED'})
                    if metrics:
                        metrics.finish(metric_start, False)
                else:
                    futures.append(pool.submit(read, scheduled, index, metric_start))
            samples.extend(f.result() for f in futures)
    finally:
        for conn in connections:
            conn.close()
    elapsed = max(seconds, time.monotonic() - start)
    return dict(summarize_reads(samples, elapsed), service=service, target_rps=rate,
                offered_seconds=seconds, elapsed_seconds=elapsed, workers=workers, samples=samples)


def main():
    import argparse
    parser = argparse.ArgumentParser(description='읽기 부하 기준선 측정: 제품 자동 확장 기능이 아님')
    parser.add_argument('--rates', default='10,100,500')
    parser.add_argument('--seconds', type=float, default=10)
    parser.add_argument('--workers', type=int, default=4)
    args = parser.parse_args()
    rates = [float(value) for value in args.rates.split(',')]
    if not rates or min(rates) <= 0 or args.seconds <= 0 or not 1 <= args.workers <= 64:
        parser.error('양수 rate/seconds와 1~64 workers가 필요함')
    run_id, directory = lab.new_run('read-baseline')
    lab.reset(run_id)
    manifest = dict(lab.manifest(run_id), rates=rates, seconds=args.seconds,
                    query='SUM(quantity), 100000 rows, id >= 1..1000',
                    limits={'per_node_cpu': 1, 'per_node_memory_mib': 768, 'workers': args.workers},
                    scope='단일 Mac/단일 Replica/전용 읽기 부하; 운영 SLA나 최대 처리량 보장 아님')
    lab.save(directory / 'manifest.json', manifest)
    results = []
    for rate in rates:
        result = read_load('replica-a', rate, args.seconds, args.workers)
        lab.save(directory / f'read-{rate:g}.json', result)
        results.append({k: v for k, v in result.items() if k != 'samples'})
        print(json.dumps(results[-1], ensure_ascii=False), flush=True)
    light = results[0]
    target = light['p95_ms'] * 2 if light['p95_ms'] is not None else None
    sustainable = [r['completed_rps'] for r in results if r['errors'] == 0 and r['dropped'] == 0
                   and target is not None and r['p95_ms'] <= target]
    report = {'results': results, 'exploratory_p95_target_ms': target,
              'highest_tested_sustainable_rps': max(sustainable, default=None),
              'note': '목표는 저부하 p95의 2배인 탐색값. 생산 용량 정책으로 확정하지 않음.'}
    lab.save(directory / 'read-baseline.json', report)
    print('결과:', directory)


if __name__ == '__main__':
    main()
