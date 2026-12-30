# ADR-0019. 현재 HA 관측과 전환 이력을 분리해서 표시한다

**상태:** 채택 · **날짜:** 2026-12-24

## 목적과 결정

운영자가 Primary·Replica·HAProxy의 관계와 전환의 진행·중단 근거를 화면에서 확인할 수 있도록 한다. 현재 토폴로지는 고정 배치 연결도로, 특정 전환은 영속 이벤트와 실제 기록된 단계 시각으로 표시한다. 현재 연결도를 과거 시점의 토폴로지로 표시하지 않는다.

화면은 서버의 판단을 표시하며 승격 가능 여부를 재판정하지 않는다. 관측이 만료되거나 조회가 실패하면 마지막 정보를 현재 정상으로 표시하지 않는다. 서버가 평가 시각과 실제 만료 시각을 제공하고, 화면은 요청 시작부터의 경과 시간을 차감한다. Replica는 복제와 라우팅 관측 중 먼저 만료되는 시각을 사용한다. 서비스 복원과 백업·Replica 보호 복원은 별도 상태다. 요청부터 복원까지의 시간을 Application RTO로 표시하지 않는다.

Vue와 SVG를 사용하고 새 그래프 라이브러리를 추가하지 않는다. 노드는 키보드로 선택할 수 있으며 상태는 색상과 텍스트로 함께 표시한다. 소수 노드의 고정 배치는 현재 지원 범위에 적합하다. 여러 호스트의 자동 배치는 실제 지원 시 확장한다.

화면은 Primary·Replica·HAProxy, 토폴로지, 헬스 체크, 엔드포인트, Failover·Switchover 등의 통용 용어를 사용한다. 기본 용어의 반복 설명은 생략하고, 관측 만료·데이터 손실 가능성·실행 제한처럼 운영 판단에 필요한 정보는 유지한다.

## 책임

페이지는 클러스터 선택과 운영 요청을 연결한다. 공유 조회 로직은 요청 취소·갱신·오류를 담당하고, 화면 모델은 API 응답을 표시 데이터로 변환한다. 연결도·노드 상세·전환 로그는 전달받은 데이터만 표시한다. 기존 운영 요청과 확인 절차는 유지한다.

서버의 전환 상태 변경은 기존 트랜잭션 안에서 이벤트를 함께 기록한다. Agent가 이미 보고하는 `stages` 시각은 재사용하고, 알려진 단계만 구조화한 조회 API로 제공한다. 반복 보고는 이력을 중복 생성하지 않는다. 기존 전환에는 실제 남아 있는 시각만 표시하며 기록되지 않은 시점을 추정하지 않는다.

현재 관측의 연속 이력은 저장하지 않으므로 전체 노드의 과거 가동 시간이나 장애 당시 연결도 재생은 제공하지 않는다. 전환 로그는 선택한 전환에 기록된 사건을 보여준다. 출처별 시각으로 정렬하되 서로 다른 시계 사이의 시간 차이를 소요 시간으로 계산하지 않는다. 관측 기록을 장기 보관하는 기능은 별도 보존 정책이 필요하다.

## 전환 로그 탐색

담당자의 조사 순서는 중단된 이벤트 찾기 → 원문과 결과 필드 확인 → 앞뒤 진행 경위 확인이다. 이를 위해 최신 전환 로그를 처음부터 표시하고, 중단·점검 이벤트를 우선 선택한다. 선택한 행의 필드는 오른쪽에 항상 표시하며 좁은 화면에서는 목록 아래로 배치한다. 설명 카드, 완료 체크리스트, 상세 펼치기는 사용하지 않는다.

메시지·이벤트·인스턴스 ID 검색, 출처 필터, 중단·점검 필터를 조합한다. `앞뒤 로그`는 필터와 무관하게 선택한 행 전후 두 건을 표시하며 원래 검색으로 돌아갈 수 있다. 상태는 저장된 값이며 ERROR 같은 가상 로그 레벨을 만들지 않는다. 백업·Replica 보호 복원 이벤트는 제외하고 전체 작업은 작업 링크로 연결한다.

조회 API는 전환과 양쪽 서버 식별자가 일치하는 결과에서 허용한 진단 필드만 제공한다. 결과 근거는 전환 단위 스냅샷이며 개별 이벤트 당시의 측정값이 아니다. `false`, 빈 문자열, 누락을 구분하고 미확인 GTID로 데이터 무손실을 추정하지 않는다. 이 화면은 FleetOps의 구조화된 전환 이벤트를 조회하며 MySQL·Docker 원시 로그 수집기는 아니다.

참고한 로그 탐색 UI와 적용한 동작:

| 레퍼런스 | 적용 |
| --- | --- |
| [Grafana Explore Logs](https://grafana.com/docs/grafana/latest/visualizations/explore/logs-integration/) | 로그 행 중심 검색과 출처 필터 |
| [Datadog Log Side Panel](https://docs.datadoghq.com/logs/explorer/side_panel/) | 선택한 로그 옆의 필드 패널 |
| [Elastic Discover](https://www.elastic.co/docs/explore-analyze/discover/inspect-documents) | 이벤트 필드에서 검색 범위 좁히기 |
| [CloudWatch Logs Insights](https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/AnalyzingLogData.html) | 필터 밖의 앞뒤 로그 조회 |
| [Sentry Logs](https://docs.sentry.io/product/logs/) | 메시지와 구조화된 속성을 연결한 조사 |

자동 전환 작업을 만들 때 `FailureIncident`에 판단 사유와 시각을 고정하고, `TransitionRun` 생성 시 영속 타임라인에 복사한다. 이후 정상 관측이나 실패 결과가 당시 판단을 덮어쓰지 않는다. 기존 이력의 누락은 현재 상태로 추정하지 않고 미기록으로 표시한다. [009 스키마 변경](../migrations/009-failover-decision-evidence.sql)은 두 nullable 컬럼을 추가한다. `ddl-auto=update`로 이미 추가된 경우 SQL을 중복 실행하지 않는다.

## 검증

오래된 관측·API 실패·클러스터 변경 중 늦은 응답은 현재 정상으로 표시되지 않아야 한다. 단계가 없거나 시계 순서가 어긋나면 소요 시간을 만들어내지 않는다. 이벤트는 새 조회·재시작 이후에도 보존되고, 중복 보고·롤백·다른 클러스터의 조회를 테스트한다. 실제 화면에서 정상·미확인·전환 중단·보호 복원 대기를 확인한다.

## GTID 진행 및 후보 선정 관측

Agent와 콘솔의 기존 5초 관측·갱신 루프를 사용한다. Replica의 executed/received를 읽고 Primary의 executed 스냅샷을 확보한 뒤, 같은 스냅샷을 SQL `GTID_SUBTRACT`의 기준으로 사용한다. 미수신은 `Primary − (executed ∪ received)`, 수신 후 적용 대기는 `received − executed`, 전체 미적용은 `Primary − executed`다. Seed로 이미 적용한 GTID가 received에 없다는 이유로 미수신으로 계산하지 않는다. 이 비교는 순차 관측이므로 지속 쓰기 중 생긴 차이를 포함하며 데이터 유실량이나 원자적인 동시 스냅샷을 뜻하지 않는다.

신원·관측 유효성·비교 성공 여부를 모두 확인한 경우에만 기준 GTID 적용 완료를 표시한다. 관측 만료·오류·Primary 변경 시 저장값은 현재 진행 상태로 판정하지 않는다. 운영 중 움직이는 기준과 전환 결과의 고정된 최종 GTID를 구분하며, 실시간 스트리밍 대신 주기적 관측을 제공한다.

후보 선정기는 선택 결과와 판단 이벤트를 함께 반환한다. BEST_EFFORT는 모든 현재 후보를 검증하고 executed/received 합집합의 포함 관계를 후보별로 기록한다. 모든 집합을 포함하는 후보 중 ID 오름차순 첫 후보를 선택한다. LOSSLESS의 기존 동작은 Ready/Catching-up 후보 중 ID 오름차순 선택 후 Agent의 최종 GTID 검증이며, 최신성 순위 선출로 표현하지 않는다. 제외된 Replica도 상태·출처 조건과 함께 기록한다. 이 기록은 전환과 동일한 트랜잭션에 저장하며 기존 이력은 소급 생성하지 않는다.

전환 로그 상단의 상태·전략·정책 버전·작업 번호·요약 문구는 표시하지 않는다. 후보 선정 필터와 로그 행의 인스턴스 ID로 조사하고, 세부 정책·식별자는 상세 필드에서 확인한다.

## 복제 진행과 전환 로그 표시

- Replica 선택 시 적용률과 미수신·적용 대기·전체 미적용 트랜잭션 수를 먼저 표시한다. GTID 원문은 펼쳐서 확인한다. 관측 만료·신원 불일치·조회 실패 시 적용률을 표시하지 않으며 마지막 관측값과 현재 상태를 구분한다.
- 접속 경로별 성공·실패 횟수와 반복되는 Docker 호스트 안내는 개요에서 제거한다. 헬스 체크 수집과 장애 판단은 유지한다.
- 전환 단계는 저장된 이벤트의 최초 관측 순서대로 탐색한다. 후보별 GTID 원문·포함 관계, Fencing 대상, 승격 후 read_only 상태, Proxy 대상, 서비스 검증 requestId를 로그에 기록한다. 기록 없는 단계를 완료로 추정하지 않는다.
- Agent 단계 원장은 실행 중 로컬에 기록된다. 현재 서버 전환 로그는 Agent 결과가 보고된 뒤 해당 원장을 표시한다. 따라서 이 화면은 실행 중 각 Agent 단계를 즉시 스트리밍한다고 보장하지 않는다.
- 기본 색상은 회색, 실패 로그는 적색으로 제한한다. HA 설정에는 선택 전략의 실행 순서를 표시하고 실제 결과는 전환 로그에서 조회한다.

| 참고 | 적용한 방식 |
| --- | --- |
| [Percona PMM Semi-Sync Summary](https://www.percona.com/blog/percona-monitoring-and-management-mysql-semi-sync-summary-dashboard/) | 수신과 데이터 적용을 별도 지표로 표시 |
| [Grafana Logs Drilldown](https://grafana.com/docs/grafana/latest/visualizations/simplified-exploration/logs/view-logs/) | 원문 검색·필드 상세·앞뒤 로그 탐색 |
| [Jaeger Trace View](https://www.jaegertracing.io/docs/2.dev/features/) | 실행 단계 선택 후 해당 근거 확인. 실제 span 시간이 없으므로 Gantt 소요 시간은 만들지 않음 |
| [orchestrator recovery audit](https://github.com/openark/orchestrator/blob/master/docs/topology-recovery.md) | 후보 선정과 복구 판단을 이력으로 추적. 보관된 프로젝트의 UI·감사 개념만 참고 |

## 노드 부하 관측과 화면 구성 (2026-12-29)

CPU·메모리·디스크 I/O는 Agent가 소유권을 확인한 컨테이너의 Docker Engine 통계에서 읽는다. MySQL의 `Com_select`와 `Threads_connected`는 서버 UUID를 대조한 연결에서 읽는다. 별도 5초 수집 루프와 3초 타임아웃을 사용하며, 실패를 HA 장애 판정으로 전달하지 않는다. API는 인증된 Agent의 호스트·런타임·서버 UUID와 관측 시각을 검증하고 노드별 마지막 값만 저장한다.

CPU 100%는 코어 하나를 사용한 값이다. 디스크 I/O는 누적 바이트 차이를 관측 간격으로 나눈 B/s이며, 메모리는 비활성 파일 캐시를 제외한 컨테이너 사용량이다. 최초 수집, 재시작, 카운터 감소, 20초 이상 수집 단절에서는 속도를 계산하지 않는다. API의 관측 유효시간은 15초이며 만료·미수집은 `—`로 표시한다. Docker가 블록 I/O 통계를 제공하지 않는 환경도 0으로 대체하지 않는다.

SELECT/s는 `Com_select` 증가량이다. 직접 접속·모니터링 쿼리를 포함하므로 애플리케이션 요청 수나 HAProxy의 라우팅 비율이라고 부르지 않는다. 토폴로지 카드는 CPU·메모리·Disk I/O를 표시하고 전체 SELECT/s는 노드 상세에서만 확인한다. 자동 확장은 관측 계정을 제외한 사용자 SELECT 활동과 자원 부하를 사용한다([ADR-0009](0009-read-only-autoscaling.md)).

연결도 카드는 역할·상태·부하를 보여주고, UUID와 수집 오류는 선택한 노드 상세에 둔다. CPU와 SELECT 처리 비율은 막대로, 디스크 읽기·쓰기는 초당 전송량으로 비교한다. HA 정책은 자동 전환과 헬스 체크 항목으로 나눈다. 저장 충돌 방지를 위한 정책 버전은 API에 유지하고 화면에서는 제거한다.

참고: [PMM Nodes Overview](https://docs.percona.com/percona-monitoring-and-management/2/details/dashboards/dashboard-nodes-overview.html), [PMM MySQL Instances Overview](https://docs.percona.com/percona-monitoring-and-management/3/reference/dashboards/dashboard-mysql-instances-overview.html), [Docker Engine API](https://docs.docker.com/reference/api/engine/version-history/).

### 로컬 검증

읽기 엔드포인트에서 `SELECT COUNT(*) FROM lesson_orders`를 초당 20회, 10초 실행했다. 조회 200회가 모두 성공했고 실행 서버 기록은 모두 Replica였다. 같은 구간에 Replica의 SELECT/s가 증가하는 것을 `/api/clusters/{clusterId}/telemetry`에서 확인했다. 부하 생성기가 각 요청의 실행 서버를 확인하는 SELECT도 실행하므로, 이 지표는 부하 생성기의 요청 QPS보다 높게 나타난다. 값 자체의 출처를 구분하기 위해 화면에서는 `요청/s`가 아닌 `SELECT/s`를 사용한다.

직접 확인하려면 클러스터 화면을 열고 모의 테스트에서 읽기 엔드포인트 또는 특정 Replica를 선택해 SELECT를 실행한다. 해당 노드의 CPU·Disk I/O를 비교하고 상세에서 전체 SELECT/s를 확인한다. CPU와 디스크 I/O는 쿼리 종류·캐시 적중 여부에 따라 증가하지 않을 수도 있다. 노드를 클릭하면 수집 시각과 오류 원문을 확인할 수 있다.

### 부하 색상 기준

CPU·메모리, Disk I/O, SELECT/s를 노드 카드 안에서 구분한다. CPU는 코어당 사용률, 메모리는 컨테이너 메모리 제한 대비 비율을 표시한다. 기본 색상 기준은 CPU 주의 70%·위험 90%, 메모리 주의 75%·위험 90%이며 주의~위험 구간에서 점진적으로 붉게 표시한다. 이는 화면 표시용 기준이며 장애 판정·알람·자동 확장 조건이 아니다.

Disk I/O·SELECT/s의 처리 한계를 임의로 가정하지 않는다. 기본값은 미설정이며 중립색으로 표시한다. `색상 기준`에서 주의·위험 값을 지정할 수 있고 Disk I/O 입력 단위는 MiB/s다. 설정은 브라우저의 클러스터별 로컬 저장소에 보관한다. 미수집 값은 항상 중립색이다. CPU·메모리 기준도 같은 화면에서 변경할 수 있다.
