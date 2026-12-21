# Step 07 — 읽기 수요에 따른 Replica 자동 증감

## 왜 바꿨는가

기존에는 운영자가 Replica 개수를 직접 정했다. 이제 **애플리케이션이 실제 읽기 요청을 보고하면 FleetOps가 그 수요를 보고 기존 생성·축소 작업을 요청한다.** CPU 상승만으로 쓰기·백업 부하를 읽기 부족으로 오인하지 않기 위한 변경이다.

Controller는 판단을 맡고, 기존 Job/Task와 호스트 Agent가 Docker 작업을 실행한다. 새 실행 엔진이나 Compose 파일은 추가하지 않았다. 기존 PITR·백업과 CPU·메모리·보존 볼륨의 디스크 예산을 공유한다.

## 무엇을 어디서 어떻게 바꿨는가

| 위치 | 변경과 이유 | 확인 방법 |
|---|---|---|
| `ha/domain/ReadScalePolicy.java` | 연속 읽기 수요로 증설 60초·축소 10분·성공 후 5분 대기를 판정한다. 일시적 변동에 따라 컨테이너가 반복 생성·제거되는 것을 막는다. | `ReadScalePolicyTest`: 경계 시각, 누락·중복, 진행 읽기, 최소·최대 수 |
| `ha/application/ReadScalingService.java` | 보고자 인증과 버전을 확인한 뒤 HA·보호·진행 작업·예산을 검사하고 기존 ReplicaService를 호출한다. | `ReadScalingApiTest`: 인증, 중복, DB 영속화, 예산·백업 보류, 자동 Job 출처 |
| `ha/domain/ReadScalingState.java` | 진행 Job과 안정화 대기를 DB에 보존한다. 실패 시 자동 정책을 끄고, 개선이 없으면 추가 증설을 보류한다. | `ReadScalingStateTest`: 무효과·오류·완료 0건을 개선으로 오인하지 않음 |
| `replication/application/ReplicaAdmissionService.java` | 같은 자원 계산으로 자동 정책을 사전 검사한다. 실제 실행권 획득 때 기존 admission이 다시 예약하므로 동시 요청도 예산을 우회하지 못한다. | PITR 예약으로 남는 예산이 없으면 추가 Job 생성 보류 |
| `scripts/ha/read_metrics.py`, `read_application.py`, `workload.py` | 읽기 접수~완료 경계를 계측하고 별도 스레드에서 보고한다. 실험 결과 파일은 정책에 입력하지 않는다. | Python 계측 테스트와 [앱 연동 절차](07-application-metrics.md) |
| `ClusterDetailPage.vue` | 목표·읽기 가능·생성 중 포함 수, 계측 시각, 보류 이유와 Job 링크를 표시한다. | 클러스터 화면의 **읽기 자동 확장** |

Java 경로의 앞부분은 `src/main/java/com/dbfleetops/`, UI 경로는 `db-fleetops-console/src/pages/`다.

## 실제 효과를 어떻게 확인했는가

단일 Mac의 실제 Docker MySQL을 대상으로, 데이터가 있는 읽기 요청을 계속 보내면서 애플리케이션 계측 API를 호출했다. 노드당 처리량을 워밍업 후 세 번 측정하고 그보다 낮은 **운영 예산 200회/초**를 설정했다. 약 286회/초의 일정 도착률로 고정 사본 대조군과 자동 증설을 비교했다. 운영 예산은 실험 정책이며 MySQL의 최대 성능을 뜻하지 않는다.

첫 성공 실험에서는 수동 생성 요청 없이 Replica가 **1개에서 2개로 증가**했다. 생성 중에는 읽기 적격성이 거절되었고, READY 이후 실제 조회가 새 서버 UUID에서 실행되었다. 증가한 것은 화면의 목표 숫자만이 아니라 실제 컨테이너와 읽기 경로다. 모든 측정 구간에서 읽기 오류와 누락은 0이었다.

| 첫 성공 실험의 동일 도착률 구간 | 고정 Replica 1개 | 확장 후 Replica 2개 |
|---|---:|---:|
| 세 구간 완료 처리량 중앙값 | 약 285회/초 | 약 284회/초 |
| 세 구간 p95 중앙값 | 약 4.47ms | 약 3.50ms |

요청량 자체를 고정했으므로 **처리량 증가를 입증한 결과가 아니다.** 지연은 이 실행에서 낮았지만 반복 횟수와 데이터 규모가 작아 일반적인 성능 향상을 보장할 수 없다. 데이터는 1만 행, 연결은 4개, 연결 수명은 10초다. 실험의 최소 사본은 자원을 제한하기 위해 1개로 설정했으며 콘솔 기본값 최소 2개·최대 4개는 유지한다.

같은 Mac의 자원을 나누므로 증설 효과가 없을 수 있다. 운영 정책은 성공 후 안정화 기간이 지난 뒤 비슷한 수요에서 처리량 10% 증가 또는 p95 10% 감소가 확인되지 않으면 추가 증설을 보류한다. 이 효과 판정은 단위 테스트로 확인했으며, 첫 성공 Docker 실험에서는 5분 뒤 효과 판정까지 기다리지 않았다.

## 직접 확인

```bash
./gradlew test
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest \
  --tests '*ReadScalingAcceptanceTest' --tests '*ReplicaLifecycleAcceptanceTest'
(cd agent-go && go test ./...)
(cd db-fleetops-console && npm run build)
.venv-ha/bin/python -m unittest discover -s scripts/ha/tests -p test_read_metrics.py
```

실제 Docker 수용은 자동 증설·새 사본 읽기·미준비 편입 차단과 기존 연결 배출 취소를 확인한다. **10분 저부하에 따른 자동 축소 결정과 5분 대기는 제어된 시계의 정책 테스트**, 실제 축소 실행과 긴 읽기 유지·목표 수 보존은 기존 Docker 수용 테스트로 나누어 확인한다. 자동 축소 전체를 실시간 15분 이상 연속 실행한 것으로 주장하지 않는다.

콘솔에서는 계측을 연결한 뒤 **읽기 자동 확장 → 정책 설정**을 사용한다. 읽기 부하를 올리면 판단 창을 거쳐 Job 링크가 나타난다. 계측 전송을 끊으면 신선도 경고가 나타나고 새 자동 증감은 중단된다. 백업 실패나 예산 부족이면 판단 이유가 표시된다. 토큰은 조회 응답에 노출되지 않는다.

## 범위와 제한

- 클러스터당 하나의 지정 집계 보고자가 전체 읽기 수요를 보고한다. 여러 앱 프로세스의 계측을 합치는 집계 서버는 추가하지 않았다.
- 쓰기·Primary 최신 조회는 자동 확장 입력이 아니다. SQL을 자동 분류하지 않는다.
- 기존 Job 완료 후 정책 상태 반영은 다음 유효한 계측 보고 때 이루어진다. 보고가 없으면 기존 Job은 정상 실행되지만 정책은 새 작업을 만들지 않는다.
- 실패·배출 취소 시 자동 정책을 끈다. 운영자가 실제 상태를 확인하고 다시 활성화해야 한다. 데이터 볼륨은 기존 정책대로 보존한다.
- 배포는 기존 Hibernate `ddl-auto=update` 방식을 유지하며 `ReadScalingState` 테이블을 추가한다. 기존 자산·백업·복구 ID는 바꾸지 않는다.
- 단일 Mac 실험은 물리 호스트 장애 대응을 증명하지 않는다. 외부 API 공개를 위한 운영자 인증·인가는 기존 플랫폼의 별도 범위다.

증거: [실험 파일](../../experiments/platform/STEP-07/20261221-read-scaling/) · 결정: [ADR-0009](../../adr/0009-read-only-autoscaling.md).
