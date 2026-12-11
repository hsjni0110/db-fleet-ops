# Step 02. 단일 Controller와 안전한 관리 실행

**상태:** 구현 미착수 · **선행:** 01-A~D 완료 (PITR 공통 Runtime 회귀와 관측 포함)

**이유 한 줄:** 관측 결과에 따른 판단을 실제 명령으로 연결하되 중복 실행과 불명확한 결과가 충돌을 만들지 않게 해야 한다.

**목표:** 상태 기반 제어 루프와 재시작 가능한 Action 실행 경계를 만든다.

[전체 계획](../../11-Replication-HA-DR-확장-계획.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

Step 01에서 검증한 자산 식별과 공통 Runtime을 재사용하며 기존 PITR 실행 경계를 다시 추출하지 않는다. 이 단계에서는 그 위에 명령 권한·진행 상태·자원 예약을 추가한다.

신규 `ha/application/ClusterReconciler.java`, `ha/domain/ClusterAction.java`, 정책 클래스와 저장 adapter. Go `internal/application/cluster_action_executor.go`, `internal/port/{mysql_admin,traffic_router}.go` 및 MySQL/HAProxy adapter를 추가하고 기존 `instance_runtime.go`와 Docker adapter를 연결한다.

관측+정책+진행 Action → 결정/보류 사유. 클러스터당 변경 Action 1개, commandId/phase/예상 상태를 실행기에 전달한다. 실제 외부 상태를 확인한 결과만 완료로 반영한다. 동일 클러스터 실행기 재배정은 자동 허용하지 않는다. Controller/실행기 자체 다중화는 제외한다.

Controller는 클러스터 변경을 직렬 조정하고 각 단계는 대상 hostId의 Agent에서 실행한다. 호스트별 로컬 잠금은 분산 제어권이 아니다. 명령의 hostId·소유권·Action 단계/버전을 확인하고 이전 실행 종료를 모르면 호스트를 재배정하지 않는다. PITR과 Replica가 사용할 자원 예약/실행 권한 경계를 제공하되 기존 복구 Task 재시도 규칙을 보존한다.

## 구현 체크리스트

- [ ] 잘못된 hostId·소유권·Action 단계의 명령을 거절하고, 외부 DB의 생성/삭제/자동 승격 권한을 기본 거부한다.
- [ ] PITR과 Replica의 호스트 자원 예약을 조건부 갱신으로 처리하고 실패·중지 볼륨의 디스크 점유를 포함한다.

- [ ] 중복 요청, 오래된 명령, 작업 충돌, 실행 완료 후 응답 유실 테스트를 작성한다.
- [ ] 메타데이터 조건부 갱신과 실행기의 배타 잠금/직렬 실행·영속 journal을 구현한다.
- [ ] 타임아웃 결과를 실패 재실행으로 치환하지 않고 RECONCILING 상태에서 Docker/DB/Proxy를 재조회한다.
- [ ] journal의 원격 작업 ID/SQL connection/자식 프로세스를 조회하고 이전 외부 변경이 뒤늦게 완료되지 않도록 종료 또는 결과를 확정한다. 판정 불가면 BLOCKED로 둔다.
- [ ] Controller/Agent 재시작 후 진행 Action부터 재조정한다. 기존 백업 Task lease로 승격을 제어하지 않는다.
- [ ] 생성/복원 중 HA가 필요할 때 진행 프로세스 취소·실제 종료 확인 후 다음 명령을 실행한다.
- [ ] 결정 이유와 입력 snapshot ID를 콘솔 timeline에 기록한다.
- [ ] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

아래 명령/테스트/UI는 **이 단계에서 만들어 제공할 수용 확인 수단**이며 현재 구현 완료를 뜻하지 않는다. 신규 `haFailureTest`는 해당 테스트가 실제로 실행되도록 등록한다. 테스트 0개/필수 Docker 미실행/skip만 있는 결과를 PASS로 처리하지 않는다.

```bash
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.ClusterActionAcceptanceTest"
```

같은 명령을 두 번 보내고 완료 응답을 끊은 뒤 Controller/Agent를 재시작한다. UI 이력의 논리 작업과 실제 컨테이너/DB 변경이 한 번인지 확인한다.

호스트/소유권이 다른 명령을 전송해 거부 이유를 확인한다. 같은 호스트에 복구와 Replica 생성 예약을 동시에 요청해 초과 요청이 BLOCKED인지 확인한다.

최종 결과 README에는 정확한 격리 환경 시작·credential 주입·실행·예상 결과·원복 명령 및 테스트 HTML 위치를 적는다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- 호스트별 실행 권한 위반·외부 자원 무단 변경 0
- 동시 예약이 호스트의 설정된 예산을 초과하지 않음

- 동일 클러스터 상충 변경 동시 실행 0
- 응답 유실·재시작으로 중복 생성/삭제/승격하지 않음
- 결과 불명확 시 다음 변경 중단과 이유 표시
- 관측은 긴 관리 작업과 독립적으로 계속됨

## 무엇을 바꿨고 어떤 효과가 있었는가

일반 Task는 HA 상태 변화의 안전성을 보장하지 않음 → 상태 전이·직렬 실행·재조회 → 충돌/중복 변경 0과 중단 이유 확인. 현재는 **미측정**이다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-02/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
