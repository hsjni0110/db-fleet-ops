# Step 05. Replica 구성과 읽기 경로 구현 계획

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 구현·수용 검증 완료 · **선행:** 04
**Goal:** 검증된 전체 업무 데이터 seed로 Replica를 생성하고 동기화 후 읽기에 편입한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [실험 목적과 결과](../../ha/experiments.md)
**이유 한 줄:** 백업/복구가 가능한 것과 전체 복제 사본으로 사용할 수 있는 것은 달라 별도 적격 검증이 필요하다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 아래 신규 클래스/API/테스트는 예정이며 구현 완료를 뜻하지 않는다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `topology/domain/DatabaseCluster.java`, `replication/application/ReplicaService.java`, `replication/api/ClusterController.java`
- 신규 `agent-go/internal/infra/replication/{seed,mysql_probe,admin}.go`, `internal/infra/routing/haproxy.go`, 기존 InstanceRuntime 재사용
- 신규 `db-fleetops-console/src/pages/ClusterDetailPage.vue`, `src/api/clusterApi.ts`
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/ReplicaLifecycleAcceptanceTest.java`

## Interfaces

POST /api/clusters는 관리 Primary와 정책을, POST /api/clusters/{id}/replicas는 requestId/targetHostId/seed source를 받는다. 출력은 새 instanceId·UUID·볼륨·lineage·적격 상태다. 기존 SCHEMA 백업은 전체 seed로 승격하지 않는다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 테스트 메서드(예정) | 필수 assertion |
|---|---|
| `partialSchemaCannotSeedWholeInstance` | 부분 덤프에 전체 GTID가 있어도 편입 거부 |
| `candidateMustBeCaughtUpAndReadOnly` | 미적용/오류/STALE/우회 쓰기 후보의 읽기 0 |
| `lostCreateReplyKeepsOneReplica` | 실제 새 UUID/볼륨 1개, 명령 재전송 중 중복 생성 0 |
| `connectionsReachNewReplica` | 새 Replica로 실제 읽기 도달, 쓰기 계정/경로 혼용 거부 |
| `longReadCancelsScaleDown` | drain 미완료 시 제거 취소, 최소 수/목표 수 유지 |

## 승인된 seed 쓰기 중지 정책

원본 쓰기는 최대 30초까지 중지할 수 있다. 제한 시간을 넘기면 생성을 중단하고 미완성 Replica를 읽기에 편입하지 않는다. 컨테이너 준비를 먼저 끝내고 쓰기 중지 구간에서 전체 dump·복원·공통 GTID 및 데이터 대조를 수행한다. 잠금 해제 확인 실패는 성공으로 처리하지 않는다. 구현 근거와 제한은 [ADR-0017](../../adr/0017-replica-seed-and-read-routing.md)에 기록한다.

## Task 5.1: 전체 seed 계약 검증

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ReplicaLifecycleAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] INSTANCE_USER_DATA snapshot/GTID·전체 업무 스키마·bootstrap 계정/설정 검증을 구현한다. 동일 프로필 InnoDB/통제된 DDL을 먼저 지원하고 범위 밖 작업은 거부한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 5.2: 복제/관측 연결

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ReplicaLifecycleAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 고유 UUID/볼륨 생성→seed→GTID auto-position→catch-up을 단계 기록한다. receiver/applier/오류/GTID/시각을 수집한다. 출처 변경이나 불완전 seed는 격리한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 5.3: 읽기 편입과 배출

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `ReplicaLifecycleAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 쓰기/최신 읽기 endpoint와 읽기 endpoint를 분리한다. 적격/fresh/read-only 확인 후 편입하고 기존 연결 풀 재분산을 측정한다. 정상 축소는 drain timeout 시 취소한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 표시를 대조한다.
- [x] 이 Task의 코드·테스트·실제 결과 보고만 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

API/UI로 Replica를 추가하고 생성·seed·catch-up·읽기 편입 상태를 본다. 각 노드의 실제 읽기 수와 UUID를 확인한다. SQL 적용 중단 시 읽기에서 제외되고 긴 조회 중 축소 요청은 취소되는지 확인한다.

실제 Docker 수용 테스트 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.ReplicaLifecycleAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. Step 01은 이 태스크를 기존 failureTest source set에 먼저 등록한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 부분 덤프에 전체 GTID가 있어도 편입 거부
- 미적용/오류/STALE/우회 쓰기 후보의 읽기 0
- 실제 새 UUID/볼륨 1개, 명령 재전송 중 중복 생성 0
- 새 Replica로 실제 읽기 도달, 쓰기 계정/경로 혼용 거부
- drain 미완료 시 제거 취소, 최소 수/목표 수 유지
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

고정 fixture 사본 → 플랫폼이 생성하고 검증한 Replica → seed 시간·GTID 차이·실제 읽기 분산·배출 결과를 확인한다. 실측 결과와 확인 절차는 [Step 05 결과](05-result.md)에 기록한다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-05/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
