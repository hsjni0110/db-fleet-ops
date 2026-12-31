# Step 02. 작업 조정과 안전 실행 구현 계획

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 구현·수용 검증 완료 · [결과](02-result.md) · **선행:** 01의 공통 계약·PITR 회귀·최소 관측
**Goal:** 작업 종류별 충돌·권한·자원 예약과 실행 후 재조정 경계를 제공한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [실험 목적과 결과](../../ha/experiments.md)
**이유 한 줄:** 개별 작업이 성공해도 백업·삭제·전환이 충돌하면 데이터를 손상시키므로 실행 전에 조정한다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 현재 구현과 검증 범위는 [결과](02-result.md)에 기록한다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `src/main/java/com/dbfleetops/operation/workflow/application/service/OperationGuard.java` 및 인접 값 타입: 설계 §5/6
- 수정 `operation/task/application/service/{TaskAcquisitionService,ExpiredTaskService}.java`, 기존 backup/recovery workflow: 명령별 재시도 규칙 유지
- 수정 `src/main/java/com/dbfleetops/operation/job/application/execution/ConfigurationApplyJobExecution.java`: 기존 설정 변경도 OperationGuard를 경유해 fencing/전환과 충돌 검사
- 신규 `agent-go/internal/application/managed_operation_executor.go`, 수정 `internal/infra/state/`: 실행 journal·명령 확인
- 수정 `db-fleetops-console/src/pages/OperationJobDetailPage.vue`: BLOCKED/취소/재조정 이유
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/OperationSafetyAcceptanceTest.java`

## Interfaces

입력: OperationIntent(kind/targetIds/expectedVersion/requestId/resourceRequest), ResourceSnapshot(소유권/관측/활성 작업/예약). 출력: OperationDecision(ALLOW 또는 BLOCKED, reason), 원자적으로 확보한 예약, 확인된 단계 결과. 기존 Job ID가 사용자 작업의 기준이다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 검증 항목 | 필수 assertion |
|---|---|
| `sameRequestReturnsSameJob` | 같은 requestId/내용은 Job 1개, 다른 내용 재사용은 충돌 |
| `budgetCannotBeDoubleReserved` | PITR·Replica 동시 예약 합계가 예산 이하, 초과 요청 BLOCKED |
| `lostReplyDoesNotRepeatSideEffect` | 생성/삭제/재생 응답 유실 후 실제 변경 1회 |
| `backupCancellationDoesNotBlockMonitoring` | 백업 취소 중 관측 지속; 취소 미확인 시 전환 BLOCKED |
| `foreignHostAndExternalDeleteAreDenied` | 다른 hostId와 EXTERNAL 자원 파괴 명령 거부 |

## Task 2.1: 권한·충돌표 적용

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `OperationSafetyAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 설계 §6 각 행을 pure OperationGuard assertion으로 고정한다. EXTERNAL 삭제, 충돌하는 read_only 해제, 오래된 topology/명령 version은 거부한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과를 검증하고 해당 상태의 UI 표시와 콘솔 빌드를 확인한다.
- [x] 서로 의존하는 Task 2.1~2.3의 코드·테스트·실제 결과 보고를 함께 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 2.2: 예약과 제한된 실행

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `OperationSafetyAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] metadata transaction에서 운영자가 명시한 CPU·메모리·디스크 예산과 예약을 재검증한다. 미설정은 생성을 차단한다. 관측·Lease/취소는 긴 일반 Task 대기열과 분리하고 일반 worker는 1개로 제한한다. HA 전용 명령은 Step 06에서 연결한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과를 검증하고 해당 상태의 UI 표시와 콘솔 빌드를 확인한다.
- [x] 서로 의존하는 Task 2.1~2.3의 코드·테스트·실제 결과 보고를 함께 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 2.3: 재시작·취소 재조정

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `OperationSafetyAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 응답 유실/timeout 이후 영속 원장과 PITR Docker 자원을 조회한다. SQL 완료가 불명이면 차단한다. Proxy는 후속 단계 범위다. 이전 실행 종료가 불명이면 다른 호스트로 넘기지 않는다. 작업 기록·실제 상태가 함께 완료된 뒤 예약을 정리한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과를 검증하고 해당 상태의 UI 표시와 콘솔 빌드를 확인한다.
- [x] 서로 의존하는 Task 2.1~2.3의 코드·테스트·실제 결과 보고를 함께 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

같은 요청을 두 번 보내고 Agent 완료 응답을 차단한 뒤 재시작한다. Job 1개·실제 자원 1개와 재조정 기록을 확인한다. 용량 부족/소유권 위반 요청의 구체적인 중단 사유를 본다.

현재 실행 가능한 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.OperationSafetyAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. Step 01은 이 태스크를 기존 failureTest source set에 먼저 등록한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 같은 requestId/내용은 Job 1개, 다른 내용 재사용은 충돌
- PITR·Replica 동시 예약 합계가 예산 이하, 초과 요청 BLOCKED
- 생성/삭제/재생 응답 유실 후 실제 변경 1회
- 백업 취소 중 관측 지속; 취소 미확인 시 전환 BLOCKED
- 다른 hostId와 EXTERNAL 자원 파괴 명령 거부
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

개별 Task Lease 중심 → 작업별 충돌·예약·재조정 → 상충 변경/중복 효과 0과 중단 근거를 확인한다. 실제 변경과 효과는 [Step 02 결과](02-result.md)에 기록한다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-02/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
