# Step 03. DB 구축·등록·관측 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 구현 미착수 · **선행:** 02
**Goal:** 기존 DB 등록을 보존하면서 Docker 기반 관리 MySQL을 API로 생성·검증·제공한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [전체 계획](../../11-Replication-HA-DR-확장-계획.md)
**이유 한 줄:** 실제로 사용할 DB를 만들고 운영 자산으로 연결해야 플랫폼 전체 수명의 시작점이 완성된다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 아래 신규 클래스/API/테스트는 예정이며 구현 완료를 뜻하지 않는다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `src/main/java/com/dbfleetops/topology/application/InstanceProvisioningService.java`, `topology/api/InstanceController.java`: 구축 Job/자산 연결
- 신규 `agent-go/internal/infra/mysql/bootstrap.go`, 기존 `infra/runtime/docker.go`: 고정 프로필 초기화
- 수정 `database/domain/ManagedDatabase.java`, `health/`, 기존 설정 관리 API: 자산 연결·진단 회귀
- 수정 `db-fleetops-console/src/pages/DatabaseListPage.vue`, `DatabaseDetailPage.vue`, 신규 `src/api/instanceApi.ts`
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/ProvisioningAcceptanceTest.java`

## Interfaces

POST /api/instances 입력은 설계 §4대로 requestId/hostId/profileId/databaseName/credentialRef. 출력은 jobId와 instanceId이며 완료 시 실제 UUID·접속점·볼륨·관측이 연결된다. EXTERNAL 등록 API와 분리한다.

## Review Focus와 수용 assertion

아래 실패 조건은 각 Task의 RED/GREEN에 포함한다. 정상 예시만 구현하고 예외를 후속으로 미루지 않는다.

| 테스트 메서드(예정) | 필수 assertion |
|---|---|
| `createdDatabaseAcceptsRealTraffic` | API 접수 후 실제 SQL 쓰기/조회 성공, UUID/hostId/volumeId 표시 |
| `runningButUninitializedIsNotAvailable` | 컨테이너만 RUNNING일 때 AVAILABLE 금지 |
| `failedBootstrapRetainsOwnedEvidence` | 초기화 실패 자원 추적, 재요청 시 중복 생성/타 자원 삭제 0 |
| `existingRegistrationAndDiagnosticsRemain` | 기존 DB 등록 ID·성능 진단·설정 관리 회귀 유지 |
| `containerRetirementKeepsVolume` | 정리 후 보존 볼륨 유지, 진행 작업 중 무단 정리 0 |

## Task 3.1: 실패를 포함한 멱등 구축

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ProvisioningAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [ ] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [ ] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [ ] 허용 호스트/이미지 프로필/이름/자격 증명을 검증하고 예약→볼륨→컨테이너→MySQL 초기화를 수행한다. response loss와 초기화 실패 시 고아 자원을 추적한다.
- [ ] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [ ] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 3.2: AVAILABLE 게이트

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ProvisioningAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [ ] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [ ] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [ ] 프로세스 생존뿐 아니라 설정·최소 권한·SQL 읽기/쓰기·UUID·관측을 확인한다. 내부 credential은 보호하고 운영자에게 지정된 서비스 접속 정보를 제공한다.
- [ ] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [ ] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 3.3: 기존 자산과 연결

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ProvisioningAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [ ] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [ ] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [ ] 논리 DB ID·진단·설정·작업 이력 연결을 검증한다. retire는 신규 작업 차단/배출 후 진행하고 데이터 볼륨 삭제는 분리한다. 보존 정책 확장은 04다.
- [ ] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [ ] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

콘솔에서 호스트와 프로필을 선택해 DB를 생성하고 표시된 접속점으로 직접 INSERT/SELECT한다. 상태·설정·진단 결과를 확인하고 컨테이너 정리 후 볼륨 보존을 확인한다.

구현 후 제공할 명령(현재는 태스크/클래스가 아직 없음):

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.ProvisioningAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. Step 01은 이 태스크를 기존 failureTest source set에 먼저 등록한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- API 접수 후 실제 SQL 쓰기/조회 성공, UUID/hostId/volumeId 표시
- 컨테이너만 RUNNING일 때 AVAILABLE 금지
- 초기화 실패 자원 추적, 재요청 시 중복 생성/타 자원 삭제 0
- 기존 DB 등록 ID·성능 진단·설정 관리 회귀 유지
- 정리 후 보존 볼륨 유지, 진행 작업 중 무단 정리 0
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

접속 자산 등록 중심 → 실제 구축과 운영 자산 연결 → 생성 시간·사용 가능 판정·실패 잔존 자원 수를 확인한다. 현재 신규 효과는 미측정이다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-03/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
