# Step 01. PITR 실행 기반 정리와 실시간 관측

**상태:** 구현 미착수 · **선행:** 00

**이유 한 줄:** 기존 PITR로 공통 실행 경계와 자원 식별을 먼저 검증해야 신규 관측·제어를 서로 다른 기반 위에 만드는 재작업을 줄일 수 있다.

**목표:** 기존 PITR 동작을 보존한 채 최소 자산 모델과 공통 Runtime을 적용하고, 그 위에 독립적인 DB·복제 관측을 연결한다.

[전체 계획](../../11-Replication-HA-DR-확장-계획.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

기존 `agent-go/internal/infra/recovery/`의 Docker 호출을 `internal/port/instance_runtime.go`와 `internal/infra/runtime/`로 추출한다. 기존 복구 계획·restore/replay/verify·재시도 제한은 유지하고 이미지·백업 버전을 변경하지 않는다. Runtime은 실제 필요한 생성/조회/중지/정리 등 저수준 실행만 제공하며 복구 시점·승격·배치 정책은 갖지 않는다.

신규 `src/main/java/com/dbfleetops/topology/`, `replication/`; `agent-go/internal/application/replication_monitor.go`, `agent-go/internal/infra/replication/`. 수정 ManagedDatabase와 클러스터 연결 DTO, 새 SQL migration. 콘솔 클러스터 상세 최소 화면 추가.

클러스터 연결된 ManagedDatabase는 논리 서비스이며 실제 백업 출처는 실행 시 instanceId/UUID로 고정한다. snapshot은 UUID·sample/receive time·수집 상태·receiver/applier·GTID·read-only를 포함한다. 초기 관측 2초/SQL timeout 1초/stale 10초는 조정 가능한 실험값이다. GTID는 MySQL 내장 함수로 비교하고 대규모 범용 파서는 만들지 않는다.

호스트별 Agent 모델에 맞춰 ManagedHost(hostId·daemon 식별·Agent 배정·자원 한도), 인스턴스 ownership/purpose/hostId와 볼륨 관계를 추가한다. 외부 DB 등록은 자원 소유권 이전이 아니다. PITR 복구본도 동일 자산 모델에서 출처·기존 recovery ID와 연결한다.

## 반드시 지킬 내부 순서

| 순서 | 작업과 한 줄 근거 | 완료 후 직접 확인 |
|---|---|---|
| 01-A | 기존 PITR의 생성·복원·재생·검증·정리 회귀를 고정한다 — 구조 변경 전 비교 기준이 필요하다. | 동일 백업/목표 시점의 실제 복구 결과·업무 검증·이력을 기준 증거로 저장 |
| 01-B | 최소 hostId·instanceId·ownership 및 볼륨 식별 계약을 정의한다 — 공통 실행기가 변경 가능한 자원을 알아야 한다. | 기존 ID 유지, 외부 원본/관리 복구본 구분, 동일 daemon 중복 등록 거부 |
| 01-C | 기존 PITR 한 경로를 공통 Runtime으로 전환한다 — 신규 HA 코드 전에 실행 경계가 실제 복구를 지원하는지 확인한다. | 01-A와 동일 조건의 실제 PITR 회귀 통과, Recovery의 독립 Docker 생성 경로 제거 |
| 01-D | 같은 자산 모델에 독립 관측과 API/UI를 연결한다 — 실제 자원과 표시 상태를 일치시킨다. | 백업 중 관측 지속, DB 장애/복제 오류/STALE 표시 |

각 앞 단계의 증거를 확인한 뒤 다음 단계로 진행한다. Step 01은 기존 PITR 실행 경계의 추출까지이며 안전한 명령 조정·자원 예약은 Step 02, 신규 Replica 연결과 전체 보존·정리 정책은 Step 03에서 완성한다. 범용 Runtime 프레임워크나 신규 HA 절차를 먼저 만들지 않는다.

## 구현 체크리스트

- [ ] 01-A: 기존 PITR의 정상 복구·실패·재시도 제한·정리 동작을 테스트로 고정하고 실제 DB 기준 결과를 보존한다.
- [ ] 01-B: 아래 자산/소유권 계약을 먼저 적용한 뒤 01-C를 진행한다.

- [ ] 동일 daemon의 중복 호스트 등록과 다른 호스트를 가장한 관측을 거부한다. Agent 재시작 후 hostId를 유지한다.
- [ ] API/UI에 hostId·EXTERNAL/FLEETOPS_MANAGED·서비스/Replica/PITR 목적을 표시한다. 기존 DB/복구 이력 ID를 유지한다.

- [ ] 기존 ID를 보존하는 추가형 schema와 빈 DB/기존 복제본 migration 검증을 작성한다.
- [ ] 동일 논리 DB의 여러 물리 사본 및 Primary 변경에도 이전 백업 출처가 고정되는 테스트를 작성한다.
- [ ] 01-C: 기존 Recovery의 Docker 호출을 공통 Runtime으로 추출하고 동일 백업/목표 시점으로 회귀 검증한다. mock 호출 확인만으로 완료하지 않는다.
- [ ] 01-D: 독립 monitor와 pool/timeout/취소를 구현하고 관측 자격·순서·시각·UUID 검사를 추가한다.
- [ ] Agent 정상/DB 장애, receiver/applier 오류, stale 상태를 API/화면에서 구분한다.
- [ ] 최신 관측의 상한 있는 저장과 이전 보고 거부를 검증한다. 무한 보고 큐를 만들지 않는다.
- [ ] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

아래 명령/테스트/UI는 **이 단계에서 만들어 제공할 수용 확인 수단**이며 현재 구현 완료를 뜻하지 않는다. 신규 `haFailureTest`는 해당 테스트가 실제로 실행되도록 등록한다. 테스트 0개/필수 Docker 미실행/skip만 있는 결과를 PASS로 처리하지 않는다.

```bash
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.RecoveryRuntimeAcceptanceTest"
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.ObservationAcceptanceTest"
```

먼저 기존 PITR을 같은 백업·목표 시점으로 실행해 01-A와 01-C의 데이터/업무 검증 및 이력을 비교한다. 구현할 RecoveryRuntimeAcceptanceTest는 실제 복구가 공통 Runtime을 통과하는지 검사한다. 실제 수행한 Go 회귀 명령과 결과도 완료 보고서에 남긴다.

클러스터 상세를 열고 백업 중 Replica SQL 적용을 중단한다. 수신/적용 상태가 구분되는지 보고, Agent를 유지한 채 DB를 종료해 DB 장애 표시를 확인한다. 보고를 끊으면 STALE로 바뀌어야 한다.

기존 DB와 PITR 복구본 상세에서 소유권·호스트·출처를 확인한다. Agent를 재시작해 hostId가 바뀌지 않고 동일 daemon의 중복 등록이 거부되는지 테스트한다.

최종 결과 README에는 정확한 격리 환경 시작·credential 주입·실행·예상 결과·원복 명령 및 테스트 HTML 위치를 적는다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- 01-A → 01-B → 01-C → 01-D 순서의 증거 확보
- 공통 Runtime 전환 전후 동일 PITR 데이터·업무 검증·기존 실패/재시도 계약 유지
- Recovery가 공통 Runtime을 실제 사용하며 별도 Docker 자원 생성 경로를 중복 유지하지 않음

- 같은 daemon을 여러 물리 호스트로 표시하지 않음
- 외부 원본과 FleetOps PITR 복구본의 소유권·출처를 구분

- 기존 관리 DB/백업/복구 ID 및 회귀 동작 보존
- 관측 누락·lag null·SQL 오류를 정상으로 표시하지 않음
- 20초 백업 중에도 관측 진행; 설정된 stale 경계 초과를 숨기지 않음
- 서비스 접속 대상과 물리 출처를 혼동하지 않음

## 무엇을 바꿨고 어떤 효과가 있었는가

Recovery 내부의 독립 Docker 실행과 Heartbeat 중심 상태 확인 → 기존 PITR을 통과한 공통 Runtime·자산 식별·독립 관측 → 복구 전후 동일 결과와 관측 정확도를 함께 확인. 현재는 **미측정**이다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-01/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
