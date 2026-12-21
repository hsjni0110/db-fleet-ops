# 읽기 자동 확장에 애플리케이션 계측 연결하기

**이유:** DB CPU 사용량만으로는 쓰기·백업 부하와 읽기 수요를 구별할 수 없으므로, 읽기 전용 요청의 실제 접수와 완료를 측정한다.

## 계측 범위

읽기 전용 접속점으로 보내는 모든 요청을 하나의 지정 보고자가 집계한다. Primary 조회와 쓰기는 넣지 않는다. 여러 앱 프로세스가 있으면 전체 요청 수와 지연 분포를 합치는 집계기를 사용한다. 일부 프로세스만 보고하면 과소 측정이므로 자동 정책을 활성화하지 않는다. p95끼리 평균하면 안 된다.

요청이 큐에 들어가기 **전**에 `begin()`을 호출하고 성공·오류와 관계없이 완료할 때 `finish()`를 호출한다. 접수와 완료는 해당 시간 구간의 이벤트 수이므로 이전 구간에서 시작한 요청 때문에 완료 수가 접수 수보다 많을 수 있다. `inFlight`는 구간 끝의 미완료 요청 수다. p95는 그 구간에 성공한 요청의 접수부터 완료까지 지연이다.

표준 라이브러리만 사용하는 참고 계측기는 `scripts/ha/read_metrics.py`다. 실험 파일을 읽지 않는다. 지연 분포는 고정 구간으로 보관하여 메모리가 요청 수만큼 증가하지 않으며, p95는 해당 구간의 상한이다. 이 계측 방식을 사용할 경우 baseline도 같은 방식으로 측정한다.

```python
from read_metrics import ReadMetrics, publish

metrics = ReadMetrics()
started = metrics.begin()  # 읽기 요청 접수 시점
success = False
try:
    result = execute_read_on_replica_endpoint()
    success = True
finally:
    metrics.finish(started, success)

# 별도 주기 루프에서 10초마다 호출한다. SQL 실행 스레드에서 전송하지 않는다.
publish(api_url, cluster_id, reporter_id, token,
        policy_version, topology_version, metrics.snapshot())
```

`policy_version`은 `GET /api/clusters/{id}/read-scaling`, `topology_version`은 `GET /api/clusters/{id}`에서 얻는다. 버전 변경 시 현재 구간을 버리고 새 구간부터 보고한다. 통신 실패를 업무 요청 실패로 전파하지 않으며, 실패 구간을 새 시간으로 바꾸어 재전송하지 않는다. 누락된 구간은 FleetOps가 지속 판단 창에서 제외한다.

## 설정과 확인

1. 클러스터 화면의 **읽기 자동 확장 → 정책 설정**에서 보고자 ID, 32자 이상 전용 토큰, 반복 측정한 노드당 처리량과 목표 p95를 설정한다. 토큰은 조회 응답에 다시 표시되지 않는다.
2. 계측기는 토큰을 `X-Read-Metrics-Token` 헤더에 넣어 `POST /api/clusters/{id}/read-metrics`로 아래 형식의 구간을 보낸다. 토큰은 환경 또는 비밀 저장소로 전달한다.
3. 화면에서 최근 계측 시각·진행 읽기·판단 이유·Job 링크·목표/읽기 가능/생성 중 포함 수를 확인한다.

```json
{
  "reporterId": "orders-read-aggregate",
  "policyVersion": 1,
  "topologyVersion": 3,
  "sample": {
    "start": "2026-12-21T01:00:00Z",
    "end": "2026-12-21T01:00:10Z",
    "offered": 1900,
    "completed": 1850,
    "errors": 0,
    "inFlight": 50,
    "p95Millis": 80
  }
}
```

위 시각은 형식 예시다. 실제 보고는 현재 시각 기준 최대 30초 구간이어야 한다. 겹침·중복·미래·만료 또는 버전 불일치는 거절한다. 시계를 동기화하고 10초 간격으로 보고한다. 설정/조회 API는 기존 로컬 운영 콘솔의 신뢰 경계를 따른다. 외부 인터넷에 공개하는 인증·인가 게이트웨이는 이 단계의 구현 범위가 아니다.

**직접 확인할 성공 기준:** 읽기 보고가 화면에 나타나고, 쓰기만 발생할 때는 증설하지 않으며, 계측을 끊으면 새로운 자동 증감이 멈춘다. 같은 읽기 부하가 판단 창 내내 지속되면 기존 Replica Job이 한 번 실행되고, READY 이후 새 사본에서 실제 읽기가 확인되어야 한다.

## 로컬 예제 앱 실행

`orders.read_items(id, quantity)`에 읽을 데이터가 있는 관리형 클러스터에서 실행한다. 기존 Step 00 전용 Compose를 초기화하거나 업무 데이터를 수정하지 않는다. 토큰과 읽기 비밀번호는 각각 `FLEETOPS_READ_METRICS_TOKEN`, `FLEETOPS_READ_PASSWORD` 환경변수로 전달한다.

```bash
.venv-ha/bin/python scripts/ha/read_application.py \
  --api http://localhost:8080 --cluster <클러스터-ID> \
  --rate 100 --seconds 180 --workers 4
```

예제 앱은 일정 도착률로 읽기를 보내고 큐 진입 전에 계측한다. 연결을 10초마다 갱신하여 새 Replica로 재분산한다. SQL 실행 결과의 최종 요약은 평가용이며 정책 입력으로 재사용하지 않는다. 별도 보고 스레드가 실제 요청 경계의 계측을 10초마다 전송한다. 버전 변경이 걸친 구간은 버리고 다음 구간부터 보고한다. 전송 실패 횟수가 증가하면 연결·토큰·시계·버전을 확인한다.
