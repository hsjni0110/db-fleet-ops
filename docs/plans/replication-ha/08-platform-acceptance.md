# Step 08. 전체 수명과 운영 인수 구현 계획

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 완료 · [실제 결과](08-result.md) · **선행:** 01~07
**Goal:** 운영자가 제품 API/UI로 전체 수명과 차단 사례를 재현하고 변경 이유·효과를 확인한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [실험 목적과 결과](../../ha/experiments.md)
**이유 한 줄:** 기능별 통과만으로 구축부터 전환 후 보호·정리까지의 연결을 증명할 수 없다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 구현과 실제 검증 범위는 [결과 보고](08-result.md)에 연결한다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `scripts/platform/run_acceptance.py`: 제품 API 호출과 증거 수집, 별도 DB 생성 구현 금지
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/PlatformLifecycleAcceptanceTest.java`
- 수정 `README.md`, `scripts/ha/README.md`, `docker-compose.yml` 및 필요한 실행 진입점: 플랫폼 기동과 fixture 구분
- 신규 `docs/experiments/platform/STEP-08/<runId>/README.md`: 실제 실행 시 생성
- 수정 기존 콘솔 자산/복구/클러스터/작업 화면: 관련 ID/근거 탐색 연결

## Interfaces

입력은 제품 API와 앞 단계 정책/검증기다. 출력은 시간순 자산/작업/백업/복구/전환 lineage와 성공 기준별 증거다. Step00 동시성 도구 테스트를 실제 HA 테스트로 집계하지 않는다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 실제 테스트 메서드/범위 | 필수 assertion |
|---|---|
| `observedFailureAutomaticallyRestoresService + proxyFailureDoesNotPromoteDatabase` | 전환 API/Coordinator 직접 호출 없이 장애 주입→실제 관측→자동 Job1개→commit 재개; Proxy 단독 장애 승격0 |
| `PlatformLifecycleAcceptanceTest의 순서 있는 전체 수명` | 동일 논리 자산에서 모든 작업/산출물 lineage 추적, 원본·보존 참조 무단 삭제0 |
| `externalDatabaseKeepsOwnershipAfterBackupAndIsolatedRecovery` | 외부 DB 관측/백업/격리 복구 가능, 원본 소유권/주소 무단 변경0 |
| `metadataAgentAndKeyRestoreRediscoverResourcesWithoutRepeatingCommands` | Metadata/Agent 상태 복원 후 자원 재발견·중복 변경0 |
| `pitrCutoverPreservesApprovedHistoryWithoutReplayingRejectedDelete + Python verify` | PITR 오갱신 재적용0·승인 시점 행 보존과 HA ACK 유실0을 별도 판정 |
| `unreachablePrimaryCannotAuthorizePromotion` | 강제 종료/Hang의 F 미확인 시 안전 차단·서비스 미복구 표시, 성공률/RTO 과장0 |
| `collectorRestartKeepsDurableBoundaryAndRestoresItsActualRows` | 수집 중단 후 UI 끝점이 영속 경계를 넘지 않고 그 지점의 실제 격리 복원 성공 |
| `evidenceCanBeRecomputedWithoutControllerState` | 원장·cutoff·전후 snapshot만으로 판정 재계산, 증거 부족 INCONCLUSIVE |

## Task 8.1: 정상 전체 수명

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `PlatformLifecycleAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 신규 DB 구축→관측/진단→정기 백업/연속 로그→PITR 격리 검증→Replica 생성→허용 HA→후속 백업/복구 검증→읽기 확장→보존/정리를 실행한다. PITR 운영자 전환은 오갱신 이전 복구본으로 별도 시연하고 오갱신이 다시 적용되지 않는지 확인한다. 수집기 재시작 뒤 UI의 확정 끝점으로 실제 복원한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과를 대조하고 UI에서 같은 ID로 탐색할 수 있게 연결한다. 화면 클릭 검증 여부는 결과 보고에 명시한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 8.2: 충돌·복합 장애 대조군

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `PlatformLifecycleAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 백업·seed/전환 충돌은 기존 실제 admission·persistence 회귀로 확인한다. 정리와 복구 참조, 응답 유실/Agent 재시작, EXTERNAL 파괴 요청, 최종 F/차단 불명은 실제 Docker 수용으로 확인하고 실패/중단도 집계한다. 모든 조합의 동시 고부하 장애 시험으로 해석하지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과를 대조하고 UI에서 같은 ID로 탐색할 수 있게 연결한다. 화면 클릭 검증 여부는 결과 보고에 명시한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 8.3: 운영 인수와 복구 절차

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `PlatformLifecycleAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 플랫폼 기동 명령과 데이터 보존 종료/명시 삭제를 분리한다. Metadata·Agent 영속 상태·암호화 키의 독립 백업/복원 순서를 격리 환경에서 검증한다. 실제 host 수와 검증 한계를 기록한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과를 대조하고 UI에서 같은 ID로 탐색할 수 있게 연결한다. 화면 클릭 검증 여부는 결과 보고에 명시한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

운영자가 README의 기동 명령부터 따라 새 DB를 만들고 백업·복구·Replica·전환·다음 백업·정리를 화면에서 확인한다. 각 단계에서 실제 SQL과 원장의 assertion으로 표시 결과를 대조한다.

격리된 실제 Docker 환경에서 실행하는 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.PlatformLifecycleAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 자동 HA는 실제 관측만으로 시작하며 전환 API 직접 호출을 종단 간 증거로 인정하지 않음
- 동일 논리 자산에서 모든 작업/산출물 lineage 추적, 원본·보존 참조 무단 삭제0
- 외부 DB 관측/백업/격리 복구 가능, 원본 소유권/주소 무단 변경0
- Metadata/Agent 상태 복원 후 자원 재발견·중복 변경0
- PITR 승인 시점 데이터 보존·오갱신 재적용0과 HA ACK 유실0을 별도 판정
- 수집 중단 후 UI의 복구 가능 끝점과 실제 복원 결과 일치
- HA 차단은 안전성 판정과 서비스 미복구로 분리하고 전체 장애 시도에서 숨기지 않음
- 원장·cutoff·전후 snapshot만으로 판정 재계산, 증거 부족 INCONCLUSIVE
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

기능별 분리된 실행/실험 설명 → 하나의 제품 수명과 관련 증거 → 변경 전후 지원 범위·실제 시간·비용·차단 조건을 종합 비교한다. [실제 결과](08-result.md)에 발견한 결함과 수정 효과, 검증 범위를 기록한다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-08/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
