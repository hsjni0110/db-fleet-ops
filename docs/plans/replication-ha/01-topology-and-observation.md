# Step 01. 최소 Topology와 실시간 관측

**상태:** 구현 미착수 · **선행:** 00

**이유 한 줄:** 무엇을 제어하는지와 관측이 믿을 만한지 알아야 잘못된 전환이나 증설을 막을 수 있다.

**목표:** 서비스 접속점과 물리 사본을 구분하고 백업과 독립적으로 실제 복제 상태를 표시한다.

[전체 계획](../../11-Replication-HA-DR-확장-계획.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

신규 `src/main/java/com/dbfleetops/topology/`, `replication/`; `agent-go/internal/application/replication_monitor.go`, `agent-go/internal/infra/replication/`. 수정 ManagedDatabase와 클러스터 연결 DTO, 새 SQL migration. 콘솔 클러스터 상세 최소 화면 추가.

클러스터 연결된 ManagedDatabase는 논리 서비스이며 실제 백업 출처는 실행 시 instanceId/UUID로 고정한다. snapshot은 UUID·sample/receive time·수집 상태·receiver/applier·GTID·read-only를 포함한다. 초기 관측 2초/SQL timeout 1초/stale 10초는 조정 가능한 실험값이다. GTID는 MySQL 내장 함수로 비교하고 대규모 범용 파서는 만들지 않는다.

호스트별 Agent 모델에 맞춰 ManagedHost(hostId·daemon 식별·Agent 배정·자원 한도), 인스턴스 ownership/purpose/hostId와 볼륨 관계를 추가한다. 외부 DB 등록은 자원 소유권 이전이 아니다. PITR 복구본도 동일 자산 모델에서 출처·기존 recovery ID와 연결한다.

## 구현 체크리스트

- [ ] 동일 daemon의 중복 호스트 등록과 다른 호스트를 가장한 관측을 거부한다. Agent 재시작 후 hostId를 유지한다.
- [ ] API/UI에 hostId·EXTERNAL/FLEETOPS_MANAGED·서비스/Replica/PITR 목적을 표시한다. 기존 DB/복구 이력 ID를 유지한다.

- [ ] 기존 ID를 보존하는 추가형 schema와 빈 DB/기존 복제본 migration 검증을 작성한다.
- [ ] 동일 논리 DB의 여러 물리 사본 및 Primary 변경에도 이전 백업 출처가 고정되는 테스트를 작성한다.
- [ ] 독립 monitor와 pool/timeout/취소를 구현하고 관측 자격·순서·시각·UUID 검사를 추가한다.
- [ ] Agent 정상/DB 장애, receiver/applier 오류, stale 상태를 API/화면에서 구분한다.
- [ ] 최신 관측의 상한 있는 저장과 이전 보고 거부를 검증한다. 무한 보고 큐를 만들지 않는다.
- [ ] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

아래 명령/테스트/UI는 **이 단계에서 만들어 제공할 수용 확인 수단**이며 현재 구현 완료를 뜻하지 않는다. 신규 `haFailureTest`는 해당 테스트가 실제로 실행되도록 등록한다. 테스트 0개/필수 Docker 미실행/skip만 있는 결과를 PASS로 처리하지 않는다.

```bash
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.ObservationAcceptanceTest"
```

클러스터 상세를 열고 백업 중 Replica SQL 적용을 중단한다. 수신/적용 상태가 구분되는지 보고, Agent를 유지한 채 DB를 종료해 DB 장애 표시를 확인한다. 보고를 끊으면 STALE로 바뀌어야 한다.

기존 DB와 PITR 복구본 상세에서 소유권·호스트·출처를 확인한다. Agent를 재시작해 hostId가 바뀌지 않고 동일 daemon의 중복 등록이 거부되는지 테스트한다.

최종 결과 README에는 정확한 격리 환경 시작·credential 주입·실행·예상 결과·원복 명령 및 테스트 HTML 위치를 적는다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- 같은 daemon을 여러 물리 호스트로 표시하지 않음
- 외부 원본과 FleetOps PITR 복구본의 소유권·출처를 구분

- 기존 관리 DB/백업/복구 ID 및 회귀 동작 보존
- 관측 누락·lag null·SQL 오류를 정상으로 표시하지 않음
- 20초 백업 중에도 관측 진행; 설정된 stale 경계 초과를 숨기지 않음
- 서비스 접속 대상과 물리 출처를 혼동하지 않음

## 무엇을 바꿨고 어떤 효과가 있었는가

Heartbeat만으로 DB 상태를 알기 어려움 → 물리 관측과 신선도 표시 → 백업 중 수집 간격·오류 분류 정확도 확인. 현재는 **미측정**이다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-01/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
