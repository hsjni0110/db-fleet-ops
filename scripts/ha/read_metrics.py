"""읽기 전용 앱의 요청 접수~완료 경계를 계측한다. 실험 결과 파일은 읽지 않는다."""
from datetime import datetime, timezone
import bisect
import json
import math
import threading
import time
from urllib.request import Request, urlopen


class ReadMetrics:
    # 지연 원본을 무제한 보관하지 않고 구간 상한으로 p95를 보고한다.
    BOUNDS = (1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 30000, 60000)

    def __init__(self):
        self._lock = threading.Lock()
        self._start = datetime.now(timezone.utc).isoformat()
        self._inflight = 0
        self._reset()

    def _reset(self):
        self._offered = self._completed = self._errors = 0
        self._counts = [0] * (len(self.BOUNDS) + 1)
        self._maximum = 0.0

    def begin(self):
        with self._lock:
            self._offered += 1
            self._inflight += 1
        return time.monotonic()

    def finish(self, started, success):
        elapsed = max(0, (time.monotonic() - started) * 1000)
        with self._lock:
            if self._inflight <= 0:
                raise ValueError('접수하지 않은 읽기를 완료할 수 없습니다.')
            self._inflight -= 1
            self._completed += 1
            if not success:
                self._errors += 1
            else:
                self._counts[bisect.bisect_left(self.BOUNDS, elapsed)] += 1
                self._maximum = max(self._maximum, elapsed)

    def snapshot(self):
        with self._lock:
            end = datetime.now(timezone.utc).isoformat()
            remaining = math.ceil((self._completed - self._errors) * .95)
            p95 = None
            if remaining:
                for index, count in enumerate(self._counts):
                    remaining -= count
                    if remaining <= 0:
                        p95 = self.BOUNDS[index] if index < len(self.BOUNDS) else self._maximum
                        break
            result = dict(start=self._start, end=end, offered=self._offered,
                          completed=self._completed, errors=self._errors,
                          inFlight=self._inflight, p95Millis=p95)
            self._start = end
            self._reset()
            return result


def publish(base_url, cluster_id, reporter_id, token, policy_version, topology_version, sample):
    """호출자는 10초마다 전송한다. 실패 구간을 새 시간으로 위장해 재전송하지 않는다."""
    payload = dict(reporterId=reporter_id, policyVersion=policy_version,
                   topologyVersion=topology_version, sample=sample)
    request = Request(f'{base_url.rstrip("/")}/api/clusters/{cluster_id}/read-metrics',
                      data=json.dumps(payload).encode(), method='POST',
                      headers={'Content-Type': 'application/json', 'X-Read-Metrics-Token': token})
    with urlopen(request, timeout=5) as response:
        return response.status
