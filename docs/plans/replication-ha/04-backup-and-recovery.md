# Step 04. 백업·복구 가능성·보존 구현 계획

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 체크리스트 순서로 실행하며 전체 변경 후 검토한다.

**상태:** 구현·수용 검증 완료 · **선행:** 03
**Goal:** 기존 백업/PITR을 산출물 계약·정기 정책·Binlog 범위·격리 검증·보존 관리로 연결한다.
**Architecture:** FleetOps 제어부 + 호스트별 Agent + Docker. 기존 업무 흐름과 공통 식별·실행 경계를 연결한다.
**Tech Stack:** 기존 Spring Boot/Java, Go, MySQL, Docker, Vue, Testcontainers.
**Spec:** [플랫폼 설계](design.md) · [실험 목적과 결과](../../ha/experiments.md)
**이유 한 줄:** 백업 파일 생성과 실제 목표 시점 복구 가능성은 다르므로 보호의 전체 연결을 검증한다.

## Global Constraints

- Controller 1개, 호스트별 활성 실행기 1개. 로컬 잠금은 분산 합의/fencing이 아니다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 구축은 검증된 MySQL 8.4.13 digest 프로필, 기존 볼륨 자동 업그레이드 금지.
- EXTERNAL 등록은 소유권 이전이 아니다. 컨테이너 제거와 볼륨 삭제를 분리한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명 평문을 원장/로그에 남기지 않는다.
- 설계 §1의 나머지 제약도 적용한다. 실제 구현과 테스트 대응은 [결과 문서](04-result.md)에 기록한다.

## 파일과 책임

축약된 Java 패키지 경로는 `src/main/java/com/dbfleetops/`, Go `internal/` 경로는 `agent-go/` 기준이다. Create/Modify 구분은 신규/수정 표기를 따른다.

- 신규 `backup/domain/{BackupArtifact,BackupPolicy,BinlogSegment}.java`, `backup/application/{BackupPolicyService,ArtifactRetentionService}.java`: 산출물/정책
- 수정 `backup/dto/MysqlBackupTaskResultPayload.java`, `recovery/RecoveryBackupSource.java`, `RecoveryService.java`, 기존 backup workflow: 출처·범위·호환성
- 수정 `agent-go/internal/infra/{backup,restore,recovery}/`, 신규 `internal/infra/recovery/binlog_collector.go`: 기존 Runner 유지·연속 수집/공백 기록
- 수정 `db-fleetops-console/src/pages/{DatabaseDetailPage,RecoveryPage,RestoreVerificationsPage}.vue`
- 신규 `src/failureTest/java/com/dbfleetops/failure/platform/DataProtectionAcceptanceTest.java`

## Interfaces

입력: 고정 sourceInstanceId/UUID, scope, backup policy 및 target point. 출력: 불변 BackupArtifact/BinlogSegment, 복구 가능한 구간, 독립 recoveryRunId/instanceId와 기술/업무 검증 결과. 기존 백업 Task 결과는 호환 읽기를 제공하되 증거 없는 필드는 UNKNOWN이다.

## 수용 테스트

아래 정상·실패 조건을 단계별 테스트에 포함한다.

| 검증 계약(실제 테스트 대응은 결과 문서 참조) | 필수 assertion |
|---|---|
| `scheduledBackupRunsOnce` | 중복 scheduler tick/재시작에도 policyId+dueAt별 Job 1개 |
| `sourceChangeNeverMixesArtifact` | 주소/Primary 변경 중 source UUID·덤프·기준점 혼합 금지, 불명확 artifact 사용 거부 |
| `collectorCrashNeverAdvancesRecoverableBoundary` | 트랜잭션 중간/파일 확정 전/파일 확정 후 metadata 게시 전 종료 시 경계 과장0, 재시작 후 중복 게시0 |
| `rotationReconnectPreservesContinuousRange` | 회전·재연결의 겹침은 멱등 처리, 누락/원본 로그 만료는 공백, 확정 끝점 실제 복원 성공 |
| `logGapAndCorruptionBlockRestore` | Binlog 공백/checksum 오류/버전 부적합/접근 불가면 복구 가능으로 표시하지 않음 |
| `restoreMatchesTargetWithoutChangingSource` | 목표 시점 행/업무 규칙 통과, 원본 불변, 복구본 격리 |
| `retentionCannotDeletePinnedArtifacts` | 정리와 새 복구 동시 요청에서도 pin된 base/log 삭제 0 |
| `legacyArtifactIsNotSilentlyUpgraded` | 출처/범위 증거 없는 과거 백업은 자동 seed 자격 없음 |

## Task 4.1: 출처와 보호 정책

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `DataProtectionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 설계 §7.1의 BinlogSegment 상태·수신/확정 체크포인트·파일 영속화 후 게시를 구현한다. 위 collector/rotation 테스트로 중단 지점별 재조정과 UI 범위를 검증한다.
- [x] UUID 조회와 dump가 같은 실제 서버를 사용하도록 연결 대상을 고정하고 시작/완료 검증한다. policyId+dueAt 중복 방지, 연속 Binlog·gap·저장소 접근을 기록한다. 백업 중 주소 변경으로 다른 출처 결과를 혼합하지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 필드와 API 결과를 대조한다. 브라우저 클릭 검증은 별도로 남긴다.
- [x] 공유 산출물 계약에 연결된 세 Task의 코드·테스트·실제 결과 보고를 함께 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 4.2: 실제 격리 복구

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `DataProtectionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] base backup·로그 연속성·버전/범위·checksum·접근성을 검사하고 새 인스턴스에서 restore/replay/verify한다. 기존 임시 스키마 검증의 호환 계약을 보존하고 신규 격리 검증은 Runtime을 사용한다. 검증만으로 서비스 전환하지 않는다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 필드와 API 결과를 대조한다. 브라우저 클릭 검증은 별도로 남긴다.
- [x] 공유 산출물 계약에 연결된 세 Task의 코드·테스트·실제 결과 보고를 함께 커밋한다. 기대 결과와 실측값을 분리한다.

## Task 4.3: 보존·참조·정리

**Files:** 위 파일 중 이 책임을 가진 구현/화면과 `DataProtectionAcceptanceTest.java`. **Interfaces:** 위 입력/출력 계약을 사용하며 새 우회 실행 경로를 추가하지 않는다.

- [x] 위 수용 assertion 중 해당 책임의 실패 테스트를 먼저 추가한다. 실제 사용자 입력과 오류 주입으로 기대 상태/부작용 수를 검사한다.
- [x] 아래 수용 명령과 관련 단위 테스트를 실행해 신규 요구가 실패함을 확인한다. 환경 실패나 테스트 미발견을 RED 증거로 대신하지 않는다.
- [x] 복구/seed가 참조하는 artifact와 구간은 transaction으로 pin한다. 정리 전 참조/정책 재확인, 파일 삭제 응답 유실 대조, 복구본/볼륨과 작업 이력의 수명 분리를 구현한다.
- [x] 같은 테스트가 GREEN인지 확인하고 관련 기존 회귀를 실행한다. API/실제 DB 결과와 UI 필드와 API 결과를 대조한다. 브라우저 클릭 검증은 별도로 남긴다.
- [x] 공유 산출물 계약에 연결된 세 Task의 코드·테스트·실제 결과 보고를 함께 커밋한다. 기대 결과와 실측값을 분리한다.

## 직접 확인

완전한 거래 A 뒤 거래 B의 로그를 부분 수신한 상태에서 수집기를 종료한다. 재시작 전후 UI의 확정 끝점이 A를 넘지 않는지 확인하고, 그 끝점으로 실제 복원해 A는 존재하고 B는 미적용인지 확인한다. 이후 B가 완전히 저장·게시되면 끝점과 복원 데이터가 함께 전진해야 한다. 파일 확정 직후 metadata 게시 전 종료와 로그 회전/재연결도 같은 테스트에서 별도로 재현한다.

DB 상세에서 백업 주기를 설정하고 백업/복구 가능 구간을 확인한다. 데이터를 변경한 뒤 이전 시점으로 새 복구본을 만들어 직접 조회한다. 로그 하나의 부재를 주입해 해당 구간 차단을 보고 진행 복구가 참조하는 파일이 정리되지 않는지 확인한다.

수용 테스트 명령:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.DataProtectionAcceptanceTest"
```

Expected: 위 assertion 전부 통과, 필수 Docker 실행, 선택된 테스트 0개/skip-only 없음. 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`. Step 01은 이 태스크를 기존 failureTest source set에 먼저 등록한다. 변경 영역의 기존 `./gradlew test`, `agent-go`의 `go test ./...`, 콘솔 `npm run build`도 완료 보고에 실행 결과를 남긴다. 기존 테스트 재사용은 유지하되 DB 관련 수용은 mock-only로 대체하지 않는다.

## 성공 기준

- 중복 scheduler tick/재시작에도 policyId+dueAt별 Job 1개
- 주소/Primary 변경 중 source UUID·덤프·기준점 혼합 금지, 불명확 artifact 사용 거부
- Binlog 공백/checksum 오류/버전 부적합/접근 불가면 복구 가능으로 표시하지 않음
- 수집 중단/회전/재연결 후 확정 경계 과장0·중복 게시0, API/UI 끝점과 실제 복원 결과 일치
- 목표 시점 행/업무 규칙 통과, 원본 불변, 복구본 격리
- 정리와 새 복구 동시 요청에서도 pin된 base/log 삭제 0
- 출처/범위 증거 없는 과거 백업은 자동 seed 자격 없음
- 각 Task의 실행 증거와 실제 UI 또는 테스트 재현 절차 제공.

## 무엇을 어떻게 왜 바꾸고 효과를 확인하는가

파일/작업별 백업 결과 → 출처·범위·연속 로그·복원 검증·보존 참조 → 실제 복구 가능 구간과 차단 원인·저장 비용을 확인한다. 실측 결과와 재현 절차는 [Step 04 결과](04-result.md)에 기록한다. [완료 보고 형식](completion-report-template.md)으로 전후 commit·DB 프로필·데이터·부하·판정·비용을 남긴다.

증거: `docs/experiments/platform/STEP-04/<runId>/`에 manifest·API 요청/응답·SQL·원장·단계 결과·로그·필요한 캡처를 저장한다. runId/hostId/instanceId/jobId/artifactId/topologyVersion으로 연결하고 비밀 값은 제외한다.

## 실패와 정리

정합성 위반은 FAIL, 증거 부족은 INCONCLUSIVE, 환경/권한/정책 미충족은 BLOCKED다. 응답 유실은 실제 상태 조회 전 재실행하지 않는다. 원본/외부/참조 중 자원은 삭제하지 않고 생성한 소유 자원만 정책에 따라 보존·정리한다. 미완료·취소 불명·남은 볼륨을 결과에서 숨기지 않는다.
