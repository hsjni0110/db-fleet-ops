# Step 01. 공통 계약과 기존 실행 기반 구현 계획

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 완료 — [실측 결과와 확인 방법](01-result.md) · **선행:** 00
**Goal:** 구축·백업·복구·HA가 공유할 계약을 정하고 기존 PITR을 첫 적용 사례로 실제 검증한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [실험 목적과 결과](../../ha/experiments.md)
**이유 한 줄:** 기존 기능을 보존한 자산·결과·실행 경계 위에 신규 기능을 쌓아 재작업을 줄인다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 구현 범위와 실제 테스트 대응은 결과 문서에 기록한다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 기존 `agent-go/internal/infra/{backup,restore,recovery}/`, `src/main/java/com/dbfleetops/{database,backup,recovery}/`: 현행 동작과 이력 보존
- 신규 `agent-go/internal/port/instance_runtime.go`, `agent-go/internal/infra/runtime/docker.go`: 좁은 자원 실행 경계
- 신규 `src/main/java/com/dbfleetops/topology/domain/{ManagedHost,DatabaseInstance,ManagedVolume}.java`: 최소 식별/소유권
- 수정 `build.gradle`, 신규 `src/failureTest/java/com/dbfleetops/failure/platform/FoundationAcceptanceTest.java`: 필수 Docker 수용 태스크
- 수정 `agent-go/internal/application/agent_service.go`, 신규 `instance_monitor.go`: 백업과 독립된 최소 관측

## Interfaces

입력: 기존 DB/Job/Task/Recovery ID와 Docker 자원. 출력: 설계 §3의 안정적인 자산 식별, §4의 작업 산출물 계약, §5의 InstanceRuntime. 백업 범위/출처 계약은 여기서 고정하고 전체 artifact 영속화는 04에서 구현한다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 테스트 메서드(예정) | 필수 assertion |
|---|---|
| `existingRecoverySurvivesRuntimeExtraction` | 동일 백업·목표 시점의 행/업무 결과와 기존 ID가 전후 동일 |
| `ownershipAndHostIdentityStayStable` | Agent 재시작 후 hostId 유지, 동일 daemon 중복 등록 거부, 외부 원본 소유권 불변 |
| `backupScopeIsNotInstanceSeed` | 단일 스키마 산출물의 범위가 SCHEMA이며 INSTANCE_USER_DATA로 오인하지 않음 |
| `observationContinuesDuringBackup` | 20초 백업 중에도 관측 진행, 관측 누락은 정상 표시 금지 |
| `requiredDockerCannotSkip` | Docker 미실행/0개 실행/skip-only를 성공 완료로 인정하지 않음 |

## Task 1.1: 기존 전체 회귀 기준

먼저 기존 failureTest source set에 `platformAcceptanceTest`(tag `platform-acceptance`)와 FoundationAcceptanceTest 실행 틀을 등록한다. Docker 필수 조건과 테스트 미발견 실패를 확인한 뒤 신규 동작의 RED를 검증한다. 이 등록 작업은 본 Task의 수용 검증에 필요한 구성으로 함께 커밋한다.

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `FoundationAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 백업→임시 스키마 복원 검증 및 PITR→재생→업무 검증의 실제 결과를 저장한다. 성능 진단/설정 API와 Job/Task의 기존 테스트도 실행한다. 기존 테스트가 통과하는 것은 baseline이며 신규 테스트의 RED를 대신하지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 1.2: 최소 계약과 PITR 첫 적용

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `FoundationAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] hostId/instanceId/volumeId/ownership과 결과의 출처·범위를 먼저 정의한다. 기존 PITR Docker 호출을 InstanceRuntime으로 전환하고 기존 8.0 이미지/백업 및 복구 이력을 보존한다. 임시 스키마 복원을 억지로 컨테이너 작업으로 바꾸지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 1.3: 독립 관측과 수용 등록

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `FoundationAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 기본 DB/Agent 상태·UUID·관측 시각을 같은 자산에 연결한다. 최소 API 표시와 기존 화면 연결 후 Task 1.1에서 등록한 플랫폼 수용 태스크로 전체 계약을 검증한다. 상세 복제 지표는 05에서 추가한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

기존 백업/PITR을 같은 입력으로 실행해 결과를 비교한다. DB 상세에서 hostId·소유권·실제 UUID를 보고 Agent 재시작 후 식별이 유지되는지 확인한다.

실행 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.FoundationAcceptanceTest"
```

Expected: 필수 Docker 수용 테스트 통과, 선택된 테스트 0개/skip 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. 백업 범위와 실패 자원은 Go 테스트 및 실제 복구 수용에서, 동시 host 연결은 Java 테스트에서 함께 검증한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 동일 백업·목표 시점의 행/업무 결과와 기존 ID가 전후 동일
- Agent 재시작 후 hostId 유지, 동일 daemon 중복 등록 거부, 외부 원본 소유권 불변
- 단일 스키마 산출물의 범위가 SCHEMA이며 INSTANCE_USER_DATA로 오인하지 않음
- 20초 백업 중에도 관측 진행, 관측 누락은 정상 표시 금지
- Docker 미실행/0개 실행/skip-only를 성공 완료로 인정하지 않음
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

기존 독립 Docker 호출과 접속 정보 중심 식별 → 기존 PITR을 통과한 공통 실행 경계·안정적 출처 → 회귀 결과와 관측 간격으로 확인한다. 실측 결과는 [Step 01 결과](01-result.md)를 따른다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-01/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
