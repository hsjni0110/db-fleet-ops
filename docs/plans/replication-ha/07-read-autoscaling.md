# Step 07. 읽기 자동 확장 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 완료 · [구현 결과](07-result.md) · **선행:** 06
**Goal:** 읽기 부하만으로 실제 Replica를 증설·축소하며 데이터 보호 작업과 예산을 공유한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [전체 계획](../../11-Replication-HA-DR-확장-계획.md)
**이유 한 줄:** 보호·전환이 안정된 운영 기반에서 읽기 수요와 공통 자원 예산에 맞춰 용량을 조정한다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 실제 구현 파일·테스트 연결과 실행 결과는 완료 보고에 기록한다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `ha/domain/ReadScalePolicy.java`, 기존 Coordinator/ReplicaService/OperationGuard 재사용
- 수정 `db-fleetops-console/src/pages/ClusterDetailPage.vue`: 목표/READY/예약 수와 판단 근거
- 수정 `scripts/ha/workload.py`: 기존 계측 재사용, 제품 endpoint 부하 연결
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/ReadScalingAcceptanceTest.java`

## Interfaces

입력은 읽기 offered/completed/p95/errors, 복제 적격성, 진행 Action, 호스트 예약과 정책이다. 출력은 목표 수 변경 또는 BLOCKED 사유이며 기존 Replica 생성/retire 경로만 사용한다. 기본값과 한계는 설계 §9에 고정한다.

## 확정한 운영 입력

사용자 선택에 따라 애플리케이션 계측을 연동한다. 지정 집계 보고자가 클러스터의 전체 읽기 전용 요청에 대한 접수·완료·오류·진행 중 수와 p95를 10초마다 보고한다. 보고자 토큰과 정책·토폴로지 버전을 검증한다. 여러 앱 프로세스의 p95를 단순 평균하지 않는다. 필수 운영 지표가 없거나 오래되면 자동 증감은 보류한다. 부하 생성기의 평가 결과 파일을 자동 정책 입력으로 사용하지 않는다. [ADR-0009](../../adr/0009-read-only-autoscaling.md)에 계약과 한계를 기록한다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 테스트 메서드(예정) | 필수 assertion |
|---|---|
| `writeOnlyLoadDoesNotScaleReads` | 쓰기 부하만 증가 시 증설0 |
| `sharedBudgetBlocksScaleOut` | PITR 예약 중 초과 증설0 |
| `windowsAndCooldownPreventOscillation` | 최소/최대/창/cooldown/한번1개 준수 |
| `newReplicaReceivesReadsOnlyWhenReady` | 준비 전 읽기0·이후 실제 쿼리 도달 |
| `drainTimeoutKeepsReplica` | 진행 읽기 강제 종료0, 취소 시 목표 수 유지 |

## Task 7.1: 반복 baseline과 정책

**이유 한 줄:** 임의의 CPU 임계값 대신 실제 읽기 수요와 검증한 운영 용량으로 증감을 판단한다.

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ReadScalingAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] warm-up 후 동일 조건 반복 baseline을 확보하고 p95/보수적 노드 용량을 설정한다. 기본 최소2/최대4, 1회1개, 창60초/10분, cooldown5분을 가짜 시계 정책 테스트로 고정한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 7.2: 공통 실행 연결

**이유 한 줄:** 자동 확장도 기존 백업·PITR과 같은 실행권과 자원 예약을 사용해 충돌과 초과 할당을 막는다.

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ReadScalingAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] HA/보호 이상·관측 누락·PITR 예약·디스크 보존량을 확인한다. 증설 중 추가 생성 중복을 막고 정상 축소 drain 실패 시 목표 수를 줄이지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 7.3: 실제 효과 측정

**이유 한 줄:** 화면의 개수 변경에 그치지 않고 실제 새 사본의 읽기 유입과 지연·처리량 변화를 확인한다.

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ReadScalingAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 고정 개수 대조군과 자동 확장을 비교하고 연결 수명 정책으로 새 노드 유입을 확인한다. 같은 Mac 포화로 개선 없으면 이를 표시하고 무한 증설하지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 실제 검증 연결

계획의 테스트 이름은 예정 이름이었다. 실제 검증은 다음과 같이 연결한다.

- 쓰기-only·최소/최대·판단 창·cooldown·계측 누락: `ReadScalePolicyTest`
- 인증·버전·중복·DB 시각 정밀도·PITR 공유 예산·백업 실패: `ReadScalingApiTest`
- 생성 실패·증설 효과 없음·오류/완료 0건: `ReadScalingStateTest`
- 실제 계측에 따른 생성과 READY 이후 새 UUID에서 조회: `ReadScalingAcceptanceTest`
- 실제 긴 읽기의 축소 취소·목표 수 보존: `ReplicaLifecycleAcceptanceTest.longReadCancelsScaleDown`

자동 축소의 10분 판단과 5분 대기는 제어된 시계로 검증하고 실제 실행은 기존 Docker drain 검증에 연결했다. 최종 기준선은 400회/초 고정 도착률이며, 무제한 요청에서 실패한 기준선도 증거에 보존한다. 최대 처리량 보장은 하지 않는다.

## 직접 확인

읽기 부하를 높였다 낮추면서 실제 컨테이너 수·새 Replica 쿼리 수·p95·발행 누락을 확인한다. PITR 예약을 겹쳐 보류 이유를 확인한다.

검증 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.ReadScalingAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. 기존 failureTest source set의 platformAcceptanceTest 태스크를 사용한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 쓰기 부하만 증가 시 증설0
- PITR 예약 중 초과 증설0
- 최소/최대/창/cooldown/한번1개 준수
- 준비 전 읽기0·이후 실제 쿼리 도달
- 진행 읽기 강제 종료0, 취소 시 목표 수 유지
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

고정 읽기 용량 → 측정/정책에 따른 실제 증감 → 처리량·지연·비용과 개선 없음까지 공개한다. 현재 신규 효과는 미측정이다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-07/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
