# Step 06. 전환·자동 HA·구성 복원 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 구현 미착수 · **선행:** 05
**Goal:** 수동 전환과 관측 기반 HA를 안전한 전환 절차로 연결하고 후속 보호/Replica 수를 복원한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [전체 계획](../../11-Replication-HA-DR-확장-계획.md)
**이유 한 줄:** Primary 승격만으로는 백업·복제·접속 정책이 정상화되지 않으므로 전환 후 운영까지 연결한다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 아래 신규 클래스/API/테스트는 예정이며 구현 완료를 뜻하지 않는다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `ha/application/{FailoverCoordinator,TransitionService,ProtectionRebinder}.java`, `ha/domain/FailoverPolicy.java`
- 수정 `recovery/RecoveryService.java#switchService`, `RecoveryRun.java`: 승인된 복구본의 명시적 전환
- 수정 `agent-go/internal/infra/{replication,routing,runtime}/`: 기존 어댑터로 차단·승격·라우팅
- 수정 `db-fleetops-console/src/pages/{ClusterDetailPage,RecoveryPage,OperationJobDetailPage}.vue`
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/TransitionAcceptanceTest.java`

## Interfaces

입력은 전환 의도(계획 전환/자동 HA/PITR 복구본 반영), source/target ID·topology version·검증/차단 근거다. PITR은 운영자의 명시적 요청과 최신 승인 없이는 진행하지 않는다. 출력은 서비스 재개와 보호 재개의 별도 상태, 새 version과 보존된 과거 lineage다.

## Review Focus와 수용 assertion

아래 실패 조건은 각 Task의 RED/GREEN에 포함한다. 정상 예시만 구현하고 예외를 후속으로 미루지 않는다.

| 테스트 메서드(예정) | 필수 assertion |
|---|---|
| `allowedFailoverPreservesAcknowledgedWrites` | 데이터 경로 장애 중 F/차단 확인 후 ACK 유실0·중복0·구 Primary 신규 commit0 |
| `unreachableHostCannotAuthorizePromotion` | 최종 F/차단 미확인 시 승격0·BLOCKED |
| `pitrRequiresExplicitCurrentApproval` | 검증만 통과/승인 만료/제외 범위 미확인/부분 스키마로 전체 서비스 대체 시 전환 거부 |
| `backupDuringTransitionKeepsOriginalLineage` | 기존 백업 출처 불변, 취소 불명은 진행 보류 |
| `nextBackupUsesNewPrimary` | 전환 후 실제 새 UUID의 백업·복구 검증, 이전 artifact 출처 불변 |
| `repairRestoresDesiredReplicaCount` | 응답 유실/재시작에도 대체 사본 중복0, 보호 실패는 DEGRADED 표시 |

## Task 6.1: 안전 전환 게이트

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `TransitionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [ ] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [ ] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [ ] 설계 §8의 최종 F·전체 seed·외부 차단 순서를 구현한다. 승인된 PITR은 의도적 제외 데이터 범위를 별도로 확인하고 무손실 HA로 계산하지 않는다. 애플리케이션 재처리 영향을 확인할 수 없는 전환은 중단한다.
- [ ] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [ ] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 6.2: 실제 접속 전환

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `TransitionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [ ] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [ ] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [ ] 기존 쓰기/연결을 처리하고 단계별 완료를 기록한다. 승격/라우팅 응답 유실 후 실제 상태를 조회한다. 새 쓰기 이후의 무조건 원복은 금지하고 별도 복구 판단을 요구한다.
- [ ] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [ ] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 6.3: 보호 재연결과 사본 수 복원

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `TransitionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [ ] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [ ] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [ ] 신규 백업 대상·관측·복제 소스/정책 version을 새 Primary로 연결하고 다음 실제 백업과 복구 검증을 수행한다. 구 Primary는 격리, 적격 검증 또는 새 seed 후 Replica로 복귀한다. 부족한 사본은 공통 예약/Runtime으로 보충한다.
- [ ] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [ ] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

허용 장애에서 전환 타임라인·실제 commit·이후 백업 출처와 Replica 보충을 확인한다. 별도로 강제 종료/Agent 단절의 BLOCKED를 확인한다. PITR 복구본은 검증 후 운영자 전환 요청을 보내야 접속점이 바뀌는지 확인한다.

구현 후 제공할 명령(현재는 태스크/클래스가 아직 없음):

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.TransitionAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. Step 01은 이 태스크를 기존 failureTest source set에 먼저 등록한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 데이터 경로 장애 중 F/차단 확인 후 ACK 유실0·중복0·구 Primary 신규 commit0
- 최종 F/차단 미확인 시 승격0·BLOCKED
- 검증만 통과/승인 만료/제외 범위 미확인/부분 스키마로 전체 서비스 대체 시 전환 거부
- 기존 백업 출처 불변, 취소 불명은 진행 보류
- 전환 후 실제 새 UUID의 백업·복구 검증, 이전 artifact 출처 불변
- 응답 유실/재시작에도 대체 사본 중복0, 보호 실패는 DEGRADED 표시
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

승인 후보도 라우팅 미연동으로 전환 불가 → 안전한 실제 전환과 후속 보호 → 서비스 RTO와 보호 재개 시간·ACK 유실·정책 출처를 각각 확인한다. 현재 신규 효과는 미측정이다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-06/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
