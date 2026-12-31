# Step 06. 전환·자동 HA·구성 복원 구현 계획

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 구현·수용 검증 완료 · **선행:** 05
**Goal:** 수동 전환과 관측 기반 HA를 안전한 전환 절차로 연결하고 후속 보호/Replica 수를 복원한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [실험 목적과 결과](../../ha/experiments.md)
**이유 한 줄:** Primary 승격만으로는 백업·복제·접속 정책이 정상화되지 않으므로 전환 후 운영까지 연결한다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 구체적인 구현과 실행 결과는 [Step 06 결과](06-result.md)에 기록한다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `ha/application/{FailoverCoordinator,TransitionService,ProtectionRebinder}.java`, `ha/domain/{FailoverPolicy,ObservationWindow,FailureAssessment,HAPolicy}.java`: 관측 판단과 기존 안전 전환 연결
- 신규 `ha/adapter/SqlPathProbe.java`, `agent-go/internal/application/ha_monitor.go`: 서비스/직접 데이터 경로와 Agent 관리 경로 관측. 기존 Controller 스케줄링 사용, 별도 서비스 추가 없음
- 신규 DB migration: 장애 사건·근거·정책 version·기존 Job 연결과 사건별 Job 유일성
- 수정 `recovery/RecoveryService.java#switchService`, `RecoveryRun.java`: 승인된 복구본의 명시적 전환
- 수정 `agent-go/internal/infra/{replication,routing,runtime}/`: 기존 어댑터로 차단·승격·라우팅
- 수정 `db-fleetops-console/src/pages/{ClusterDetailPage,RecoveryPage,OperationJobDetailPage}.vue`
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/TransitionAcceptanceTest.java`

## Interfaces

입력은 전환 의도(계획 전환/자동 HA/PITR 복구본 반영), source/target ID·topology version·검증/차단 근거다. PITR은 운영자의 명시적 요청과 최신 승인 없이는 진행하지 않는다. 출력은 서비스 재개와 보호 재개의 별도 상태, 새 version과 보존된 과거 lineage다.

자동 판단 입력/출력은 설계 §8.2의 `FailoverPolicy.evaluate(ObservationWindow, HAPolicy): FailureAssessment`다. ObservationWindow는 경로별 기한 내 표본과 대상/version, HAPolicy는 활성 여부·주기/timeout/신선도/연속 횟수·version을 가진다. Job 생성은 FailoverCoordinator가 기존 작업 조정 경로에서 처리한다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 검증 항목(실제 테스트명은 결과 문서 참조) | 필수 assertion |
|---|---|
| `sqlTimeoutAndMissingReportHaveDifferentMeaning` | 기한 내 SQL timeout 보고 3회는 장애 판정, 관측 보고 누락 3회는 UNKNOWN·승격0 |
| `transientFailureDoesNotCreateFailover` | 직접 경로 timeout 1회 후 정상화 2회, 자동 전환 Job0·외부 변경0 |
| `missingOrLateObservationCannotTriggerFailover` | 보고 중단/기한 초과/역순·중복 응답은 실패 횟수 증가0, UNKNOWN에서 승격0 |
| `proxyFailureDoesNotPromoteDatabase` | Proxy만 중단, 직접/관리 SQL 정상 시 ROUTING_FAILURE·DB 승격0 |
| `observedFailureAutomaticallyRestoresService` | 서비스/Primary 직접 데이터 경로 차단·관리 경로 유지, 수동 전환 없이 사건/Job1개·안전 검증 후 실제 commit 재개 |
| `repeatedIncidentKeepsOneJobAcrossRestart` | 반복 보고/Controller 재시작에도 같은 사건 Job1개, 이전 topology 표본 재사용0 |
| `recoveryBeforeMutationCancelsFailover` | 첫 변경 전 정상화 2회면 취소·외부 변경0, 변경 후에는 자동 원복0 |
| `disabledPolicyNeverStartsAutomaticTransition` | 장애를 관측해도 정책 비활성이면 사건만 표시·자동 전환 Job0 |
| `allowedFailoverPreservesAcknowledgedWrites` | 데이터 경로 장애 중 F/차단 확인 후 ACK 유실0·중복0·구 Primary 신규 commit0 |
| `activeWriteTransactionTimeoutAbortsTransition` | 기존 쓰기 트랜잭션을 최대 30초 기다린 뒤 전환 중단·강제 종료0·강제 롤백0·승격0 |
| `writePauseBudgetStopsFurtherTransition` | 첫 쓰기 차단부터 서비스 commit 검증까지 전체 30초 공유·프록시 잠금 포함·시간 초과 시 추가 변경0·자동 원복0·실제 점검 필요 표시 |
| `unreachableHostCannotAuthorizePromotion` | 최종 F/차단 미확인 시 승격0·BLOCKED |
| `pitrCutoverDoesNotReplayRejectedDelete` | 14시 DELETE 후 13시59분 복구본 전환 시 삭제 전 행 보존·최신 F 적용0·구 Primary 신규 commit0·새 쓰기 성공 |
| `pitrApprovalCannotSurviveTargetMutation` | 승인 후 복구본 replay/토폴로지·제외 범위 변경 시 기존 승인으로 전환0 |
| `blockedFailoverIsNotRecoverySuccess` | F 미확인 BLOCKED를 안전 판정과 서비스 미복구로 분리, 성공 RTO 표본 제외·전체 시도 수 유지 |
| `pitrRequiresExplicitCurrentApproval` | 검증만 통과/승인 만료/제외 범위 미확인/부분 스키마로 전체 서비스 대체 시 전환 거부 |
| `backupDuringTransitionKeepsOriginalLineage` | 기존 백업 출처 불변, 취소 불명은 진행 보류 |
| `nextBackupUsesNewPrimary` | 전환 후 실제 새 UUID의 백업·복구 검증, 이전 artifact 출처 불변 |
| `repairRestoresDesiredReplicaCount` | 응답 유실/재시작에도 대체 사본 중복0, 보호 실패는 DEGRADED 표시 |

## Task 6.0: 관측 판단과 자동 요청 생성

**Files:** FailoverPolicy/ObservationWindow/FailureAssessment/HAPolicy, SqlPathProbe, instance_monitor.go, FailoverCoordinator, 사건 migration, ClusterDetailPage, TransitionAcceptanceTest. **Interfaces:** 설계 §8.2와 위 입력/출력 계약을 따른다.

- [x] 위 transient/missing/proxy/observed/repeated/recovery/disabled 수용 테스트와 정책 단위 테스트를 먼저 추가한다. 정책 단위 테스트는 제어된 시계를 사용하고 실제 자동 전환은 네트워크 장애 주입으로만 시작한다.
- [x] 아래 수용 명령으로 신규 요구가 실패함을 확인한다. Docker 부재나 테스트 미발견을 RED로 세지 않는다.
- [x] 경로별 probe와 신선도·연속 횟수 판정, 사건/Job 멱등 생성, 정상화 취소·재시작 재대조를 구현한다. 실제 변경은 Task 6.1/6.2의 안전 게이트로만 연결한다.
- [x] Task 6.1/6.2와 연결 후 수동 전환 호출 없는 실제 commit 재개와 오탐 대조군을 GREEN으로 확인한다. API/UI에서 probe→사건→Job→전환 근거를 대조한다.
- [x] 코드·테스트·실측 결과를 커밋한다. 자동 판단만 통과한 중간 결과를 전체 HA 완료로 표시하지 않는다.

## Task 6.1: 안전 전환 게이트

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `TransitionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 설계 §8/§8.1의 전환 의도별 자격 검증을 구현한다. HA/계획 전환에는 최종 F 포함을 요구하고, PITR에는 승인된 복구 기준점·전체 범위·검증 version·제외 범위/재처리 영향과 명시적 요청을 요구한다. 차단 검증은 공통이며 PITR에 최신 F catch-up을 적용하지 않는다. 의도 자동 변경과 승인 후 데이터 변경은 거부한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 6.2: 실제 접속 전환

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `TransitionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 기존 쓰기/연결을 처리하고 단계별 완료를 기록한다. 승격/라우팅 응답 유실 후 실제 상태를 조회한다. 새 쓰기 이후의 무조건 원복은 금지하고 별도 복구 판단을 요구한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 6.3: 보호 재연결과 사본 수 복원

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `TransitionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 신규 백업 대상·관측·복제 소스/정책 version을 새 Primary로 연결하고 다음 실제 백업과 복구 검증을 수행한다. 구 Primary는 격리, 적격 검증 또는 새 seed 후 Replica로 복귀한다. 부족한 사본은 공통 예약/Runtime으로 보충한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

정책을 활성화한 뒤 전환 버튼을 누르지 않고 서비스/Primary 직접 데이터 경로만 차단한다(Agent 관리 경로 유지). 관측 실패 누적→사건→자동 Job1개→안전 검증→실제 commit 재개를 확인한다. 별도로 단발 지연·보고 중단·Proxy 단독 장애·중복 보고·변경 전 정상화를 주입해 위 assertion과 UI 사유를 대조한다.

허용 장애에서 전환 타임라인·실제 commit·이후 백업 출처와 Replica 보충을 확인한다. 별도로 강제 종료/Agent 단절의 BLOCKED를 확인한다. PITR 복구본은 검증 후 운영자 전환 요청을 보내야 접속점이 바뀌는지 확인한다. 14시 DELETE를 13시59분 복구본으로 되돌린 뒤 삭제 전 행과 신규 쓰기를 직접 조회하고, 최신 F가 재적용되지 않았으며 기존 Primary는 쓰기 불가인지 확인한다.

실제 Docker 수용 검증 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.TransitionAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. 기존 failureTest source set의 platformAcceptanceTest 태스크를 사용한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 전환 API/Coordinator 직접 호출 없이 실제 관측과 장애 주입만으로 자동 Job1개·서비스 commit 재개
- 단발 지연·관측 누락·Proxy 단독 장애·정책 비활성에서 잘못된 자동 전환0
- 중복/오래된 보고·재시작에도 같은 사건 Job1개, 첫 변경 전 정상화는 부작용 없이 취소
- 관측 근거·정책 version·사건·Job·전환 결과를 UI에서 연속 추적

- 데이터 경로 장애 중 F/차단 확인 후 ACK 유실0·중복0·구 Primary 신규 commit0
- 최종 F/차단 미확인 시 승격0·BLOCKED
- PITR에서 승인한 과거 행 보존·최신 F replay0·차단 후 새 쓰기 성공, 대상 변경 시 승인 무효
- BLOCKED는 서비스 복구 성공으로 집계하지 않으며 시도/성공/차단/실패 수 공개
- 검증만 통과/승인 만료/제외 범위 미확인/부분 스키마로 전체 서비스 대체 시 전환 거부
- 기존 백업 출처 불변, 취소 불명은 진행 보류
- 전환 후 실제 새 UUID의 백업·복구 검증, 이전 artifact 출처 불변
- 응답 유실/재시작에도 대체 사본 중복0, 보호 실패는 DEGRADED 표시
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

승인 후보도 라우팅 미연동으로 전환 불가 → 안전한 실제 전환과 후속 보호 → 서비스 RTO와 보호 재개 시간·ACK 유실·정책 출처를 각각 확인한다. 코드 변경·직접 확인 절차·실측 범위는 [Step 06 결과](06-result.md)에 기록한다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-06/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
