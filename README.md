# DB FleetOps

DB FleetOps는 MySQL을 만들고 관측하며, 백업·복구·복제·안전한 전환을 연결하는 DB 운영지원 플랫폼입니다.

**처음 읽는다면 [실제 화면과 코드로 따라가는 실습](docs/13-처음-배우는-DB-FleetOps와-실습.md)부터 시작하세요.** 실제 스크린샷의 버튼에서 Vue·Java·Go 코드를 따라가며 DB를 만들고, 주문 삭제 전 복구본을 원본과 직접 비교합니다.

기본 배포의 복구 구조와 실행 조건은 [MySQL 복구 API](docs/api/recovery-api.md)에서 설명합니다.

## DB 운영지원 플랫폼으로 확장한 이유

DB 구축·복제·장애 전환을 맡으려면 명령 실행뿐 아니라 대상 식별, 중복 실행 방지, 복구 데이터 검증과 전환 후 보호까지 연결해야 합니다. Step 01~08에서는 관리 DB 생성부터 백업·격리 복구·읽기 사본·관측 기반 전환·새 Primary의 보호 재개·앱 계측 기반 읽기 확장·제어부 복원까지 구현하고 연결해 검증했습니다.

실제 Docker 실험에서는 잘못 삭제한 데이터를 별도 복구본으로 되살리고, 운영자 승인 후 그 복구본으로 서비스를 이어갔습니다. 이후 새 데이터를 저장하고, 새 백업과 읽기 사본까지 준비되는지 확인했습니다. 전환에 필요한 데이터 보존·쓰기 차단 근거가 부족할 때는 전환을 중단합니다. 현재 검증 범위는 같은 Mac의 Docker 환경입니다.

**왜 이 순서로 개발했는지, 누가 언제 사용하는지, 검증 결과가 운영에서 무엇을 뜻하는지**는 [Step 01~06 구현 결과](docs/12-DB-운영지원-플랫폼-구현-결과.md)에 정리했습니다.

## MySQL 운영 사례

### 주문 백업의 복원 검증

주문 백업에서 `orders`만 살아나고 `order_items`가 빠지면 주문 번호는 조회해도 어떤 상품을 주문했는지 확인할 수 없습니다. 그래서 주문 DB를 백업하는 작업 #15에서 두 테이블을 실제로 읽을 수 있는지 확인했습니다.

덤프를 만든 Go Agent가 같은 파일을 임시 MySQL 스키마에 넣고 테이블 이름과 행 수를 조회했습니다. 콘솔에서 `orders` 2행과 `order_items` 2행을 확인했습니다. [복원 실행 코드](agent-go/internal/infra/restore/mysql_restore_runner.go)와 [테이블 검증 코드](agent-go/internal/infra/restore/mysql_restore_verifier.go)

![백업 작업 15의 복원 결과. orders와 order_items 각각 2행](docs/images/7-restore-verify.jpg)

### 손상된 덤프의 사전 차단

덤프의 SQL을 `VALUES (1)`에서 `VALUES (2)`로 바꿔도 파일 크기는 그대로입니다. 이 경우 복원 명령이 실행되기 전에 변경을 잡기 위해, 덤프를 처음 만들 때 기록한 SHA-256을 복원 시점에 다시 계산한 값과 비교했습니다.

Go 테스트에서 값을 바꾼 덤프는 `BACKUP_INTEGRITY_CHECK_FAILED`로 중단됐습니다. 임시 DB 생성과 복원에 쓰는 MySQL 명령 호출은 **0회**였습니다. [변조 재현 테스트](agent-go/internal/infra/restore/mysql_restore_runner_test.go), [실제 테스트 출력](docs/images/8-restore-checksum-test.jpg)

### 기본 배포의 데이터 복구

기본 Compose의 Go Agent가 검증된 백업과 ROW binlog를 사용해 별도 인스턴스에 복구하고 데이터를 검증합니다. DB·테이블명과 과거 실험 파일을 코드에 고정하지 않습니다. 복구 계획, 실행, 검증 규칙과 배포 조건은 [복구 API 문서](docs/api/recovery-api.md)에 있습니다.

### 이전 일반 행 잠금 실험

아래 화면과 수치는 이전 잠금 실험의 결과입니다. 진단 항목과 조회 조건은 [진단 API 문서](docs/api/diagnostics-api.md)에서 확인합니다.

한 세션이 행을 수정한 뒤 커밋을 미루자, 같은 행을 수정하려던 세션이 멈췄습니다. MySQL의 `data_lock_waits`와 `threads`를 연결해 누가 누구를 기다리는지 조회했습니다. 콘솔에서 **대기 세션 2267이 보유 세션 2266에 막힌 것**을 확인했고, 잠금을 해제하자 대기 항목이 사라졌습니다. [잠금 조회 SQL](src/main/java/com/dbfleetops/health/infra/MySqlDiagnosticAdapter.java)과 [해제 후 화면](docs/9-DB-FleetOps-배포와-관측성.md#실행-결과-3-잠금-해제)

![MySQL 잠금 대기 화면의 대기 세션 2267과 보유 세션 2266](docs/images/9-mysql-lock-wait.jpg)

별도 부하 실험에서 세션 4개가 같은 행을 총 48번 갱신했습니다. 잠금을 잡은 채 180ms를 기다리면 쓰기 p95가 **778.48ms**였습니다. 같은 대기를 잠금 획득 앞으로 옮기자 **220.86ms**로 줄었고, 두 조건 모두 48건이 커밋됐습니다. [부하 테스트 코드](src/test/java/com/dbfleetops/health/infra/MySqlLockWaitIntegrationTest.java)와 [실측 표](docs/9-DB-FleetOps-배포와-관측성.md#실행-결과-2-잠금-범위-변경)

## 구조와 운영 흐름

예를 들어 운영자가 주문 DB의 백업을 요청하면 **Job** 하나가 생깁니다. Worker는 백업과 복원 검증을 각각 **Task**로 배정하고, Go Agent는 DB에 접속할 수 있는 호스트에서 Task를 가져와 백업과 복원 명령을 실행합니다. 같은 완료 보고가 다시 도착해도 후속 Task는 한 번만 생성합니다. 콘솔은 작업 결과와 실패 원인을 보여 줍니다. [Job과 Task의 코드 흐름](docs/5-백업-Job과-Agent-Task-실행-구조.md)

```mermaid
flowchart LR
    Console["운영 콘솔"] --> API["Spring Boot API"]
    API --> Meta["작업 기록 DB"]
    Worker["Worker"] --> Meta
    Agent["Go Agent"] --> API
    Agent --> Target["관리 MySQL"]
```

설정 점검은 실제 값을 수집해 운영 기준과 비교합니다. 설정 변경은 허용된 항목과 값 형식을 확인한 뒤 적용하고, 변경 전후 값을 기록합니다. [설정 차이 점검](docs/6-Database-설정-차이-점검-구조.md), [설정 변경의 검증 흐름](docs/7-운영-Database-설정-안전-변경-구조.md)

### Go Agent 선택 근거

백업 명령에 20초 지연을 넣었을 때, 명령 종료를 기다리는 루프에서는 Heartbeat 간격이 최대 21초였습니다. Agent 수명의 Heartbeat와 실행 시도마다 갱신하는 Lease를 별도 goroutine으로 실행하자 백업 중 최대 Heartbeat 간격은 2초였고 작업도 완료됐습니다. Lease 갱신이 충돌로 거절되면 그 작업의 `context`를 취소해 `mysqldump`를 종료하도록 연결했습니다.

Java 21로도 두 제어 루프를 실행하고 자식 프로세스를 종료할 수 있습니다. Go는 타이머와 HTTP 요청을 돌리면서 같은 취소 신호를 OS 명령까지 전달하고, Agent 실행 파일을 JVM 없이 Linux amd64와 arm64에 배포하는 데 적합했습니다. [설계 결정과 대안, 실험 범위](docs/4-중앙-관제-서버와-Go-Agent-분리-구조.md#5-go-agent-선택-근거)

## 콘솔 화면

[운영 현황](docs/images/dashboard.jpg), [데이터베이스 목록](docs/images/1-db-instance.jpg), [데이터베이스 상세](docs/images/2-db-detail.jpg), [운영 작업](docs/images/3-operation-job.jpg), [실행기 목록](docs/images/4-agent-list.jpg), [설정 기준](docs/images/5-configuration-profile.jpg), [설정 차이](docs/images/6-configuration-drift.jpg)

## 로컬 실행

프로젝트 루트의 `.env`에 `DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY`를 설정한 뒤 실행합니다. 기존 환경을 다시 띄울 때는 DB 비밀번호를 암호화한 기존 키를 사용합니다. [키 생성과 배포 절차](docs/9-DB-FleetOps-배포와-관측성.md#4-docker-compose-실행)

```bash
./gradlew bootJar && docker compose up --build -d
./scripts/smoke-test-compose.sh
npm --prefix db-fleetops-console ci
npm --prefix db-fleetops-console run dev
```

| 구성요소 | 기본 주소 |
|---|---|
| 운영 콘솔 | http://localhost:5173 |
| API, Worker | http://localhost:8080, http://localhost:8081 |
| Prometheus, Grafana | http://localhost:9090, http://localhost:3000 |

데이터를 보존한 일시 중지는 `docker compose stop`, 재개는 `docker compose start`입니다. 동적으로 생성한 관리 DB는 별도로 유지됩니다. 관리 자산이 남아 있을 때 `down -v`로 제어부 기록을 지우지 않습니다. [전체 수명 확인·제어부 백업과 복원](scripts/platform/README.md)

### 보험 업무 규칙 실습

`docker compose --profile fixture up -d target-mysql`로 선택 기동하는 테스트 DB `insurance_sandbox`에는 합성 고객, 계약, 청구 데이터가 있습니다. 운영 콘솔에서 `target-mysql:3306`의 `insurance_sandbox`를 등록하고, Agent와 `Insurance Sandbox V1` 프로필을 연결하면 복원본에 업무 규칙 7개를 실행합니다. 예를 들어 계약이 없는 청구를 찾아낼 수 있습니다. [시드 데이터와 오류 재현 절차](docs/db-fleet-ops_finance_insurance_roadmap.md)

```bash
./scripts/insurance-sandbox.sh verify
./scripts/insurance-sandbox.sh inject
./scripts/insurance-sandbox.sh reset
```

## 테스트와 재현

```bash
./gradlew test
./gradlew integrationTest
./gradlew agentFailureTest --rerun-tasks --console=plain
./gradlew architectureTest --rerun-tasks --console=plain
(cd agent-go && go test ./...)
python3 scripts/mysql-pitr-rehearsal.py
```

실제 MySQL과 Docker가 필요한 테스트의 실행 조건은 [테스트 가이드](docs/2-자동-테스트와-실패-재현-전략.md)에 있습니다. 행 잠금 비교 실험은 [실험 계정과 환경 변수](docs/9-DB-FleetOps-배포와-관측성.md#재실행)를 설정한 뒤 실행합니다. 위의 성능 수치는 로컬 MySQL 8.0.41의 통제된 실험에서 얻었습니다.

## 설계 문서

| 주제 | 문서 |
|---|---|
| 처음 시작하는 구조 이해와 실습 | [화면·코드·실제 데이터로 따라가는 복구 실습](docs/13-처음-배우는-DB-FleetOps와-실습.md) |
| SQL Editor와 DB 권한 관리 | [DB 선택·SQL 실행·TRIGGER 권한 확인](docs/14-sql-editor.md) |
| 전체 수명 최종 결과 | [Step 08 변경 이유와 실제 검증](docs/plans/replication-ha/08-result.md) |
| 복구 실행 기록 | [MySQL 복구와 SQL 검증](docs/10-MySQL-복구와-SQL-검증.md) |
| Step 01~06 구현 목적과 결과 | [육하원칙으로 설명한 운영 흐름과 검증 의미](docs/12-DB-운영지원-플랫폼-구현-결과.md) |
| 자동 HA · 읽기 자동 확장 | [전체 계획 및 단계별 성공 기준](docs/11-Replication-HA-DR-확장-계획.md), [아키텍처 결정](docs/adr/README.md) |
| 프로젝트 범위 | [해결하려는 문제](docs/1-DB-FleetOps가-해결하려는-문제.md), [도메인 정리](docs/도메인%20정리.md), [용어 정리](docs/용어%20정리.md) |
| 비동기 작업과 실행권 | [Job 구조](docs/3-비동기-작업-처리를-위한-Job-구조.md), [중앙 관제 서버와 Go Agent](docs/4-중앙-관제-서버와-Go-Agent-분리-구조.md), [객체 관계](docs/diagram/유스케이스별-객체-관계.md) |
| 배포와 관측 | [Compose와 Kubernetes 예제, 운영 지표](docs/9-DB-FleetOps-배포와-관측성.md), [운영 콘솔](db-fleetops-console/README.md) |

중앙 관제 서버는 Java 21과 Spring Boot를 사용하고, 콘솔은 Vue 3와 TypeScript를 사용합니다. 로컬 Compose의 작업 기록 DB와 선택 기동하는 실험 DB는 MySQL 8.0이며, FleetOps가 새로 구축하는 관리형 DB는 검증된 MySQL 8.4.13 프로필을 사용합니다. 운영 적용 전에는 [고가용성, 보안, 부하 검증 항목](docs/9-DB-FleetOps-배포와-관측성.md#11-운영-적용-전에-보완할-부분)을 확인해야 합니다.
