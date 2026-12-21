"""관리형 읽기 접속점용 예제 앱. 계측 전송과 부하 평가 결과는 별개다."""
import argparse
import json
import os
import threading
from urllib.request import urlopen
from urllib.error import HTTPError, URLError

import lab
from read_metrics import ReadMetrics, publish
from workload import read_load


def main():
    parser = argparse.ArgumentParser(description='read_items 테이블을 조회하며 운영 계측을 보고한다')
    parser.add_argument('--api', default='http://localhost:8080')
    parser.add_argument('--cluster', required=True)
    parser.add_argument('--rate', type=float, required=True)
    parser.add_argument('--seconds', type=float, default=180)
    parser.add_argument('--workers', type=int, default=4)
    args = parser.parse_args()
    if args.rate <= 0 or args.seconds < 10 or not 1 <= args.workers <= 64:
        parser.error('양수 rate, 10초 이상 seconds, 1~64 workers가 필요합니다.')
    token = os.environ['FLEETOPS_READ_METRICS_TOKEN']
    password = os.environ['FLEETOPS_READ_PASSWORD']
    base = args.api.rstrip('/')

    def get(suffix):
        with urlopen(f'{base}/api/clusters/{args.cluster}{suffix}', timeout=5) as response:
            return json.load(response)

    cluster = get('')
    policy = get('/read-scaling')
    if not policy['reporterId']:
        parser.error('콘솔에서 보고자와 정책을 먼저 설정하세요.')
    metrics = ReadMetrics()
    stop = threading.Event()
    deliveries = {'accepted': 0, 'rejected_or_unavailable': 0, 'changed_version_windows': 0}
    initial = (policy['policyVersion'], cluster['topologyVersion'])

    def report_loop():
        version = initial
        while not stop.wait(10):
            sample = metrics.snapshot()
            try:
                current_policy, current_cluster = get('/read-scaling'), get('')
                current = (current_policy['policyVersion'], current_cluster['topologyVersion'])
                if current != version:
                    version = current
                    deliveries['changed_version_windows'] += 1
                    continue
                publish(base, args.cluster, current_policy['reporterId'], token, *version, sample)
                deliveries['accepted'] += 1
            except (HTTPError, URLError, TimeoutError, OSError):
                deliveries['rejected_or_unavailable'] += 1

    thread = threading.Thread(target=report_loop, daemon=True)
    thread.start()
    try:
        result = read_load('managed-read-endpoint', args.rate, args.seconds, args.workers,
                           metrics=metrics, connection_factory=lambda: lab.pymysql.connect(
                               host='127.0.0.1', port=cluster['readPort'], user=cluster['readUsername'],
                               password=password, database='orders', autocommit=True,
                               connect_timeout=3, read_timeout=5,
                               cursorclass=lab.pymysql.cursors.DictCursor))
        # 샘플별 결과는 실험 평가용이며 자동 정책 API에 보내지 않는다.
        print(json.dumps({key: value for key, value in result.items() if key != 'samples'}, ensure_ascii=False))
    finally:
        stop.set()
        thread.join(timeout=16)
        print(json.dumps({'metric_delivery': deliveries}, ensure_ascii=False))


if __name__ == '__main__':
    main()
