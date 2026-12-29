# 화면과 코드로 따라가는 DB 구축·백업·복구

이 글에서는 DB FleetOps로 MySQL을 구축하고, 백업과 Binlog를 확보한 뒤, 삭제 전 시점의 데이터를 별도 DB에 복구한다. 각 단계에서 콘솔 화면, 실행 코드, SQL 결과를 연결해 확인한다.

실습 데이터는 `fleetops_learning` 스키마의 주문 두 건이다. 백업 이후 한 건을 삭제하고 PITR(Point-in-Time Recovery)로 삭제 전 상태를 복원한다. 완료 시 원본에는 한 건, 복구본에는 두 건이 있어야 한다. 이 차이를 통해 선택한 시점으로 복구됐는지와 원본이 변경되지 않았는지를 함께 확인한다.

사진은 2026년 12월 23일 로컬 콘솔에서 촬영했다. 입력 폼과 계획 카드는 같은 값을 다시 열어 필요한 영역을 캡처했다. 사진의 DB 번호·작업 번호·식별자·포트·시각은 촬영 환경의 값이므로, 명령에는 자신의 화면에 나온 값을 사용한다.

## 실습 전에 이해할 실행 구조

FleetOps의 API는 운영 요청을 받아 대상과 작업을 Metadata DB에 기록한다. Worker는 대기 중인 작업을 진행하고, Go Agent는 자신이 관리하는 Docker 호스트에서 MySQL 생성·백업·복원을 실행한다. Agent가 실행 결과를 보고하면 서버가 검증한 뒤 작업 상태를 갱신한다.

이 구조에서 HTTP 요청의 성공과 DB 작업의 완료는 서로 다른 시점이다. MySQL 구축 요청에 대한 HTTP 202는 작업이 접수됐다는 뜻이다. 실제 컨테이너 생성과 SQL 검증 결과는 이후 작업 상태에서 확인해야 한다.

루트 Docker Compose는 API·Worker·Agent 등 플랫폼 구성 요소를 실행한다. 실습에서 만드는 MySQL과 복구본은 Agent가 요청에 따라 생성한다. DB를 추가할 때마다 Compose에 서비스를 추가하지 않는 이유다.

아래 순서로 실행한다. 환경이 이미 준비됐다면 [DB 구축](#1-db-구축-요청과-비동기-실행)부터 시작할 수 있다.

| 순서 | 직접 할 일 | 다음으로 가기 전에 볼 것 | 왜 하는가 |
|---|---|---|---|
| 1 | 화면에서 MySQL 생성 | 초기 검증 완료, 접속 주소 | 실제 DB를 제품이 만들 수 있는지 확인합니다. |
| 2 | 주문 두 건 입력 | 연필과 공책 조회 | 나중에 되살릴 데이터를 눈으로 확인합니다. |
| 3 | 백업 보호 켜기 | 확정 구간 사용 가능, 끝점 시각 | 삭제 전에 돌아갈 지점을 확보합니다. |
| 4 | 공책 한 건 삭제 | 원본에서 연필만 조회 | 복구가 필요한 상황을 직접 만듭니다. |
| 5 | 삭제 전 시각으로 복구 계획 확인 | 기대값 2행 | 어떤 데이터를 만들 것인지 실행 전에 확인합니다. |
| 6 | 복구 실행 및 원본과 비교 | 원본 1행, 복구본 2행 | 원본을 바꾸지 않고 삭제 전 데이터를 얻었는지 확인합니다. |

## 0. 실행 환경 준비

Docker Desktop, Java 21, Node.js와 npm이 필요합니다. 현재 콘솔 lockfile은 Node `^20.19.0 || >=22.12.0`을 요구합니다. 모든 명령은 저장소 루트에서 실행합니다.

처음 설치라면 프로젝트 루트의 `.env`에 암호화 키를 넣어야 합니다. 이 키는 FleetOps가 저장한 DB 비밀번호를 다시 읽는 데 사용합니다. **기존 환경에 키가 있으면 그대로 사용합니다.** 다음 코드는 `.env`가 없는 새 설치에서만 파일을 만들며, 기존 파일을 덮어쓰지 않습니다.

```bash
python3 - <<'PY'
from pathlib import Path
import base64, os

path = Path('.env')
if path.exists():
    print('기존 .env 유지: 기존 암호화 키 설정을 확인하세요.')
else:
    key = base64.b64encode(os.urandom(32)).decode()
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w') as file:
        file.write('DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY=' + key + '\n')
    print('새 설치용 .env 생성 완료. 키를 별도로 안전하게 보관하세요.')
PY
```

기존 `.env`에 키가 없다면 이전 배포의 키부터 찾습니다. 이전 데이터를 쓰면서 새 키로 바꾸면 저장된 비밀번호를 읽을 수 없습니다. 터미널에 같은 이름의 환경변수가 설정돼 있으면 `.env`보다 우선하므로, `.env`를 쓰기로 했다면 `unset DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY`를 실행합니다. 자세한 설명은 [배포 문서](9-DB-FleetOps-배포와-관측성.md#4-docker-compose-실행)에 있습니다.

```bash
./gradlew bootJar
docker compose up --build -d
./scripts/smoke-test-compose.sh
npm --prefix db-fleetops-console ci
npm --prefix db-fleetops-console run dev -- --port 5173 --strictPort
```

마지막 명령은 콘솔 서버이므로 터미널을 열어 둡니다. 다른 명령은 새 터미널에서 실행합니다. 브라우저에서 <http://localhost:5173>을 엽니다.

**환경 준비 완료 기준:** smoke test 성공, 콘솔의 `실행기 목록`에 Agent가 보입니다. 실험용 `target-mysql`은 이번 실습에 필요 없습니다. 설정된 기본 포트는 로컬 실습용이며 외부 공개 서비스로 배포하는 절차가 아닙니다.

기존 Metadata를 재사용한다면 [스키마 점검](#기존-환경에서-막혔을-때)을 먼저 확인하세요. 이번 촬영에서도 오래된 작업 종류가 남아 첫 구축이 실패했습니다. 단순히 Compose가 켜졌다고 모든 기존 스키마가 업그레이드된 것은 아닙니다.

## 1. DB 구축 요청과 비동기 실행

왼쪽 **데이터베이스 목록 → 새 MySQL 구축**을 누릅니다.

![실제 MySQL 구축 입력 화면](images/walkthrough/01-create.png)

| 입력란 | 넣을 값 |
|---|---|
| 호스트 | 내 Agent가 등록한 Docker 호스트 |
| CPU / 메모리 / 디스크 예산 | 여유가 있는 새 실습 호스트 예: `4 / 4 / 80` → 예산 저장 |
| 검증된 프로필 | `mysql-8.4.13` |
| 업무 스키마 | `fleetops_learning` |
| 서비스 계정 | `learning_app` |
| 서비스 비밀번호 | 직접 정한 12~128자 값 |

예산은 새 DB 등에 허용할 자원 상한입니다. API·Metadata 등이 쓸 자원은 별도로 남겨 둡니다. 기존 운영 자산이 있다면 예시 숫자로 예산을 덮어쓰지 않습니다.

**DB 구축 요청**을 누르고 `초기 검증 완료`를 기다립니다.

![실제 구축 완료와 접속 주소](images/walkthrough/02-created.png)

이 사진에서 읽을 곳은 세 군데입니다. `DB #8`은 앞으로 계속 관리할 DB, `Job #87`은 이번 구축 작업, `Docker: fleetops-db-…:3306`은 실제 DB의 주소입니다. 아래에 보이는 다른 실패 기록은 앞서 기존 환경의 설정 문제로 차단된 요청이며, 성공한 DB와 별개의 기록입니다.

**확인 기준:** 내 DB 행이 `초기 검증 완료`이고 접속 주소와 UUID가 표시되어야 합니다. DB 번호를 눌러 상세의 `DB 관측 상태`도 `SQL 응답 정상`인지 봅니다. 구축 성공은 과거 작업의 결과이고, SQL 관측은 지금 DB에 접속되는지를 보여줍니다.

### 구축 요청의 코드 경로

아래 파일을 순서대로 열고 함수 이름을 검색하세요. 전체 파일을 처음부터 읽지 않아도 됩니다.

| 순서 | 파일 · 찾을 함수 | 이 실습에서 하는 일 |
|---|---|---|
| ① 화면 | [InstanceProvisionPanel.vue](../db-fleetops-console/src/components/InstanceProvisionPanel.vue) · `createInstance()` | 입력한 계정을 저장하고 구축 요청을 보냅니다. |
| ② 요청 | [instanceApi.ts](../db-fleetops-console/src/api/instanceApi.ts) · `provisionInstance()` | `POST /api/instances`를 호출합니다. |
| ③ 접수 | [InstanceController.java](../src/main/java/com/dbfleetops/topology/api/InstanceController.java) · `create()` | Java 서비스에 입력을 전달하고 HTTP 202를 반환합니다. |
| ④ 작업 기록 | [InstanceProvisioningService.java](../src/main/java/com/dbfleetops/topology/application/InstanceProvisioningService.java) · `create()`, `start()` | 관리 DB와 구축 Job을 저장하고 Agent가 받을 Task를 만듭니다. |
| ⑤ 실제 실행 | [bootstrap.go](../agent-go/internal/infra/mysql/bootstrap.go) · `Bootstrap.Handle()` | Docker로 MySQL을 만들고 계정·설정·SQL 동작을 검사합니다. |
| ⑥ 컨테이너 생성 | [managed.go](../agent-go/internal/infra/runtime/managed.go) · `ensureManaged()` | 메모리·CPU·볼륨·전용 네트워크를 지정해 Docker 컨테이너를 생성합니다. |

④의 핵심 코드는 다음과 같습니다. `INSTANCE_PROVISION`은 “DB 구축 작업”이라는 뜻입니다.

```java
var job =
        OperationJob.create(
                JobType.INSTANCE_PROVISION,
                database.getId(),
                "operator",
                request.requestId(),
                request.requestId(),
                LocalDateTime.now());
entityManager.persist(job);
```

여기서는 작업을 저장합니다. 브라우저 요청 안에서 MySQL 기동까지 기다리지 않습니다. [Worker의 `acquireAvailableJob()`](../src/main/java/com/dbfleetops/worker/application/OperationJobAcquisitionScheduler.java)이 작업을 가져가고, [InstanceOperationExecution의 `execute()`](../src/main/java/com/dbfleetops/topology/adapter/InstanceOperationExecution.java)가 `start()`를 호출합니다. Agent 실행 결과가 돌아오면 `InstanceProvisioningService.applyTaskResult()`가 구축 상태에 반영합니다.

DB 기동은 HTTP 요청보다 오래 걸릴 수 있고, 요청 도중 연결이 끊길 수도 있습니다. 따라서 작업을 먼저 저장하고 별도의 실행 흐름에서 진행합니다. 운영자는 화면을 다시 열어 진행 상태와 실패 이유를 확인할 수 있습니다. HTTP 202를 DB 생성 완료로 처리해서는 안 되는 이유입니다.

## 2. 복구 검증에 사용할 데이터 입력

콘솔은 주문 입력 화면이 아닙니다. SQL로 실습 데이터를 넣고 결과를 확인합니다. 서비스 계정에는 테이블 생성 권한이 없으므로, 이 단계만 새 실습 컨테이너의 관리 계정을 사용합니다.

1단계 화면에서 **Docker 주소의 `:3306` 앞부분**을 복사해 변수에 넣습니다. 아래 `실제값으로교체`를 그대로 쓰지 마세요.

```bash
export FLEETOPS_LAB_CONTAINER='fleetops-db-실제값으로교체'
docker inspect --format '{{.Name}}' "$FLEETOPS_LAB_CONTAINER"

lab_sql() {
  docker exec -i "$FLEETOPS_LAB_CONTAINER" sh -c \
    'export MYSQL_PWD="$(cat /run/fleetops-root)"; exec mysql -uroot --batch --default-character-set=utf8mb4 fleetops_learning'
}

lab_sql <<'SQL'
CREATE TABLE lesson_orders (
    id INT PRIMARY KEY,
    item VARCHAR(50) NOT NULL,
    amount INT NOT NULL
);
INSERT INTO lesson_orders VALUES (1, '연필', 1000), (2, '공책', 2000);
SELECT * FROM lesson_orders ORDER BY id;
SQL
```

촬영 환경에서 실제로 나온 결과입니다.

```text
id  item  amount
1   연필  1000
2   공책  2000
```

**확인 기준:** 두 주문과 금액이 같아야 합니다. 이후 명령도 `lab_sql`을 정의한 같은 터미널에서 실행합니다. 테이블이 이미 있다면 먼저 내용을 확인하고, 다른 DB를 지워서 해결하지 마세요.

## 3. 백업과 확정 Binlog 구간 확보

DB 상세의 **정기 백업·Binlog 보호**를 켭니다. `3600초 / 7일`을 입력하고 **보호 정책 저장**을 누릅니다.

![실제 백업 보호 설정](images/walkthrough/03-protection.png)

백업은 당시 테이블 내용을 보관한 파일입니다. Binlog는 그 뒤의 변경 기록입니다. 둘을 함께 사용해 원하는 시점의 DB를 만듭니다.

첫 백업과 별도 복원 검증이 끝날 때까지 기다립니다. 아래처럼 **확정 구간 사용 가능**이 표시되어야 합니다.

![실제 백업 검증 후 확정 복구 끝점](images/walkthrough/04-backup-ready.png)

`끝점`은 복구에 사용할 수 있다고 확인한 마지막 시각입니다. 촬영에서는 `2026-12-23T15:36:53+09:00`이었습니다. **내 화면의 끝점을 따로 적어 둡니다.** 이후 끝점이 갱신되어도 삭제 전에 적은 시각을 사용합니다. `+09:00`은 한국 시각이라는 뜻입니다.

**확인 기준:** 확정 구간이 있어야 합니다. 파일이 생겼다는 것만 확인하고 삭제 단계로 넘어가지 않습니다.

### 보호 정책 저장에서 백업까지 코드 따라가기

| 순서 | 파일 · 함수 | 하는 일 |
|---|---|---|
| ① 화면 저장 | [DataProtectionPanel.vue](../db-fleetops-console/src/components/DataProtectionPanel.vue) · `savePolicy()` | [protectionApi.ts](../db-fleetops-console/src/api/protectionApi.ts)의 `saveProtectionPolicy()`를 통해 주기와 보존 기간을 보냅니다. |
| ② 정책 저장 | [BackupPolicyService.java](../src/main/java/com/dbfleetops/backup/application/BackupPolicyService.java) · `configure()` | 켜짐 여부와 다음 실행 시각을 저장합니다. |
| ③ 실행 시점 확인 | [BackupPolicyScheduler.java](../src/main/java/com/dbfleetops/backup/application/BackupPolicyScheduler.java) · `tick()` | 실행할 정책을 찾아 `BackupPolicyService.tick()`을 호출합니다. |
| ④ 실제 파일 생성 | [mysql_dump_runner.go](../agent-go/internal/infra/backup/mysql_dump_runner.go) · `Run()` | Agent가 MySQL 덤프를 만듭니다. |
| ⑤ 복원 검사 | [dump_verification.go](../agent-go/internal/infra/recovery/dump_verification.go) · `VerifyDump()` | 별도 DB에 실제로 복원해 테이블을 검사합니다. |

③에서 같은 백업을 중복 시작하지 않도록 기존 진행 작업을 먼저 확인합니다.

```java
OperationJob previous = findInProgressJob(policy);
if (previous != null) {
    return previous.getId();
}
OperationJob job = findOrCreateScheduledJob(databaseId, policy);
policy.scheduled(job.getId(), clock.instant());
```

백업 파일 생성 성공만으로 복구 가능 여부가 확인되지는 않습니다. 파일을 별도 DB에 복원하고 SQL로 조회해야 실제 복구에 사용할 수 있는지 확인할 수 있습니다. 이번 백업에서는 실제 복원한 `lesson_orders`의 행이 두 개임을 확인했습니다. 별도 업무 규칙은 등록하지 않았으므로 결제·재고 규칙까지 검증한 것은 아닙니다.

## 4. 데이터 삭제와 원본 상태 확인

3단계의 끝점을 적은 다음, 같은 터미널에서 실행합니다. **새 실습 DB의 주문 한 건만** 지웁니다.

```bash
sleep 2
lab_sql <<'SQL'
DELETE FROM lesson_orders WHERE id = 2;
SELECT * FROM lesson_orders ORDER BY id;
SQL
```

실제 결과:

```text
id  item  amount
1   연필  1000
```

**확인 기준:** 공책이 사라지고 연필만 남습니다. 이제 “삭제 전 시점으로 복구한다”는 말의 대상은 공책 주문입니다. Replica가 있더라도 정상 복제라면 이 삭제를 따라 하므로, 삭제 실수에는 백업과 Binlog로 과거 시점을 만드는 절차가 필요합니다.

## 5. 복구 시점과 적용할 변경 내역 확인

DB 상세 위쪽의 **격리 복구와 검증**을 누릅니다. `오류 이전 데이터 확인` 화면에서 백업 구간 조회가 끝나면, **복구 시각**에 3단계에서 적은 시각을 입력하고 **계획 확인**을 누릅니다.

촬영 환경에서는 한국 시각 `2026-12-23 15:36:53`을 입력했습니다. 화면의 시간대가 `Asia/Seoul`인지 확인하세요. 직접 실습할 때는 사진의 시각 대신 내 백업의 끝점을 입력합니다.

![실제 복구 계획: 두 행을 예상하고 삭제는 적용하지 않음](images/walkthrough/05-plan.png)

사진에서 볼 곳은 두 군데입니다.

- **lesson_orders 행 수 → 기대값 2행:** 복구본에는 연필과 공책이 있어야 합니다.
- **백업 이후 변경 내역 → 미적용 (복구 시각 이후):** 4단계에서 실행한 삭제는 선택한 시각보다 나중이므로 복구본에 적용하지 않습니다.

**확인 기준:** 기대값이 `2행`이고, 삭제가 `미적용`이어야 합니다. 기대값이 `1행`이면 시각을 잘못 골랐을 수 있습니다. 실행하지 말고 삭제 전 적어 둔 시각을 다시 확인합니다. 차단 사유가 표시되면 해소하기 전에는 실행하지 않습니다.

### 복구 계획 분석의 코드 경로

[RecoveryPage.vue](../db-fleetops-console/src/pages/RecoveryPage.vue)의 `preview()`를 엽니다.

```typescript
const result = await previewRecovery(db, input(), { signal: pageController.signal });
if (disposed) return;
plan.value = result;
confirmed.value = false;
```

`input()`은 선택한 시각 등을 담고, `previewRecovery()`는 서버에 계획 분석을 요청합니다. 응답을 `plan.value`에 넣으면 화면의 기대값 표가 바뀝니다. 새 계획을 받았으므로 확인 체크는 다시 해제합니다.

| 순서 | 코드 | 확인할 내용 |
|---|---|---|
| ① 요청 전송 | [recoveryApi.ts](../db-fleetops-console/src/api/recoveryApi.ts) · `previewRecovery()` | 선택한 복구 시각 등을 서버로 보냅니다. |
| ② 요청 접수 | [RecoveryController.java](../src/main/java/com/dbfleetops/recovery/RecoveryController.java) · `preview()` | 요청을 복구 서비스에 전달합니다. |
| ③ 분석 조율 | [RecoveryService.java](../src/main/java/com/dbfleetops/recovery/RecoveryService.java) · `preview()` | 계획 분석을 요청하고 진행 정보를 반환합니다. |
| ④ 실제 분석 | [plan.go](../agent-go/internal/infra/recovery/plan.go) | `expectations`는 기대값, `transactions`는 변경 내역, `blockers`는 차단 사유입니다. |

복원 작업이 정상 종료돼도 복구 시각을 잘못 선택하면 삭제된 데이터가 돌아오지 않습니다. 실행 전에 기대 행 수와 미적용 변경 내역을 확인하는 이유입니다.

## 6. PITR 실행과 데이터 대조

계획을 확인한 뒤 **적용할 변경과 검증 기준 확인**을 체크하고 **복구 실행**을 누릅니다. `백업 복원 중 → binlog 재생 중 → 데이터 검증 중`이 끝날 때까지 기다립니다.

![실제 복구 결과: 기대값과 실제값 비교](images/walkthrough/06-result.png)

**확인 기준:** `lesson_orders 행 수`의 기대값과 실제값이 모두 `2행`, 결과가 `통과`여야 합니다. 테이블 무결성도 통과해야 합니다. 이 검사는 주문 내용 전체가 옳다는 뜻까지 포함하지 않으므로 아래에서 실제 두 주문도 조회합니다.

### 복원·재생·검증의 코드 경로

[RecoveryPage.vue](../db-fleetops-console/src/pages/RecoveryPage.vue)의 `execute()`는 확인한 계획을 저장한 다음 실행을 요청합니다. [RecoveryService.java](../src/main/java/com/dbfleetops/recovery/RecoveryService.java)의 `execute()`에서 다음 부분을 찾습니다.

```java
var run = coordinator.synchronize(databaseId, runId);
coordinator.requireBinding(run);
if (run.running()) return run;
run.start();
return coordinator.queue(run, "restore");
```

현재 상태와 대상 DB를 확인하고, 이미 실행 중이면 그 작업을 반환합니다. 처음 실행하는 경우에만 복원 작업을 대기열에 넣습니다.

Agent에서는 다음 두 파일을 이어서 봅니다.

| 파일 · 함수 | 실제로 하는 일 |
|---|---|
| [execution.go](../agent-go/internal/infra/recovery/execution.go) · `restore()`, `replay()` | 별도 복구 컨테이너를 만들고 백업을 넣은 뒤, 계획에서 선택한 Binlog 구간을 재생합니다. |
| [verification.go](../agent-go/internal/infra/recovery/verification.go) · `verify()`, `verifyTable()` | 복구본의 쓰기 차단 상태를 확인하고 테이블 행 수와 무결성 등을 검사합니다. |

`verifyTable()`의 아래 코드는 사진의 **실제값 2행**을 얻는 곳입니다.

```go
count, err := mysql(ctx, name, schema, "SELECT COUNT(*) FROM "+quote(table), nil)
```

복구 대상은 원본과 분리된 컨테이너입니다. 운영자가 결과를 검증하는 동안 원본 데이터와 서비스 연결을 유지하기 위한 구성입니다. 이 실습의 완료 범위는 삭제 전 데이터의 복원과 검증까지이며, 복구본으로의 서비스 전환은 별도 요청입니다.

### 원본과 복구본의 SQL 결과 비교

복구 결과 화면의 **복구 명세**를 펼칩니다. **복구 인스턴스:** 뒤에서 `/ fleetops_learning` 앞까지의 긴 식별자만 복사합니다. 코드에서는 이 값을 `candidateId`라고 부릅니다. 복구 컨테이너 이름은 `fleetops-recovery-그값`입니다.

![실제 복구 명세에서 복구 인스턴스 식별자 확인](images/walkthrough/07-manifest.png)

```bash
# 원본을 다시 조회합니다.
lab_sql <<'SQL'
SELECT * FROM lesson_orders ORDER BY id;
SQL

# 내 복구 명세의 candidateId를 넣습니다.
export FLEETOPS_LAB_RECOVERY='fleetops-recovery-실제candidateId로교체'
docker exec "$FLEETOPS_LAB_RECOVERY" mysql -uroot --batch \
  --default-character-set=utf8mb4 fleetops_learning \
  -e 'SELECT * FROM lesson_orders ORDER BY id;'
```

촬영 환경에서 직접 조회한 결과:

```text
원본
id  item  amount
1   연필  1000

복구본
id  item  amount
1   연필  1000
2   공책  2000
```

이번 선택 시각은 첫 백업 시각이므로 추가 적용 트랜잭션은 0건입니다. 삭제를 제외한 복구는 확인했지만, 백업 이후의 정상 변경을 여러 건 재생하는 실험까지 한 것은 아닙니다.

**실습 완료 조건은 이 차이입니다.** 삭제된 공책을 복구본에서 찾을 수 있고, 원본에는 여전히 연필만 있습니다. “복구 작업이 성공했다”를 넘어, 원하는 시점의 데이터를 별도로 얻었고 원본은 덮어쓰지 않았다는 것을 확인한 것입니다.

## 요청·실행·데이터 저장 경로 정리

```mermaid
flowchart LR
    User[운영자] --> UI[Vue 화면]
    UI -->|구축·백업·복구 요청| API[Java API]
    API --> Meta[(Metadata: 대상과 작업 이력)]
    Worker[Java Worker] -->|대기 작업을 실행 단계로 진행| Meta
    Agent[Go Agent] <-->|Task 수령·결과 보고| API
    Agent -->|생성·조회·복원 명령| Docker[호스트의 Docker]
    Docker --> Original[(원본: 연필)]
    Docker --> Copy[(복구본: 연필과 공책)]
    Original -->|Agent가 수집| Files[백업·Binlog]
    Files -->|Agent가 복원| Copy
```

운영자는 Mac 브라우저에서 요청합니다. API는 **무엇을 할지 기록**하고, Worker는 **대기 중인 작업을 진행**하며, 호스트 Agent는 **실제 Docker와 MySQL을 조작하고 확인**합니다. Metadata에는 관리 대상과 작업 이력을, 관리 MySQL에는 실제 주문을 저장합니다.

루트 Compose는 API·Worker·Agent 등을 띄웁니다. 이번 실습의 원본과 복구본은 Compose 파일을 추가해서 만든 것이 아니라 **제품 요청을 받은 Agent가 생성**했습니다. 이것이 DB마다 Compose 파일을 새로 작성하지 않도록 구성한 이유입니다.

각 코드의 책임과 참조 방향은 [ADR-0018](adr/0018-code-boundaries-and-contracts.md)에 정리했습니다. 화면·API·서비스·Agent가 어디에서 연결되는지 확인한 뒤 읽으면 됩니다.

일반 주문 애플리케이션의 SQL은 FleetOps API를 통과하지 않습니다. 이 실습에서는 컨테이너 안에서 직접 조회했습니다. 클러스터를 구성하면 애플리케이션은 HAProxy 접속점으로 연결합니다.

## HA·읽기 확장·PITR 서비스 전환의 검증 범위

위 실습과 스크린샷의 검증 범위는 MySQL 구축, 백업 보호, 삭제 전 시점의 격리 복구입니다. HA와 읽기 확장은 클러스터 구성 및 장애·부하 조건이 추가로 필요하므로 별도의 수용 테스트로 확인합니다.

| 다음으로 볼 기능 | 화면 출발점 | 코드 출발점 | 실제 동작 확인 |
|---|---|---|---|
| 상태 관측에 따른 HA | DB 상세 → 이 DB의 클러스터 · 전환 이력 | `ha` 패키지에서 장애 판단과 전환 조건 확인 | 아래 전체 수용 테스트 |
| 읽기 사본 추가와 부하 대응 | 같은 클러스터의 읽기 확장 정책 | `replication` 패키지에서 읽기 계측과 사본 준비 확인 | 아래 읽기 확장 수용 테스트 |
| 검증된 PITR 복구본으로 서비스 전환 | 서비스 재개 복구의 검증·승인 화면 | `RecoveryService.approve()`와 전환 요청 경로 | 전체 수용 테스트의 승인 PITR 단계 |

```bash
./gradlew platformAcceptanceTest --tests com.dbfleetops.failure.platform.PlatformLifecycleAcceptanceTest
./gradlew platformAcceptanceTest --tests com.dbfleetops.failure.platform.ReadScalingAcceptanceTest
```

보고서는 `build/reports/tests/platformAcceptanceTest/index.html`에서 봅니다. 테스트 이름이나 초록색 결과만 보지 말고, [운영 인수 문서](../scripts/platform/README.md)의 실제 행·성공 응답 보존·읽기 처리 증거도 대조하세요. 이 테스트는 별도 Docker 실험 자원을 만들며, Mac 한 대가 통째로 꺼져도 서비스를 유지한다는 보장은 아닙니다.

PITR 서비스 전환은 검증 후 운영자가 명시적으로 요청합니다. 승인은 10분 동안 유효하고 대상·검증 근거가 바뀌면 무효화됩니다. 쓰기 중지는 최대 30초이며 초과 시 전환을 중단합니다. 이번 실습에서는 이 전환을 요청하지 않았습니다.

## 노드 연결도와 전환 타임라인 읽기

클러스터 화면(`/clusters`)은 **지금 연결된 노드**와 **선택한 전환의 실행 기록**을 나누어 보여줍니다. 전환 후 현재 Primary만 보면 이전 Primary를 실제로 차단했는지 알 수 없기 때문에 두 정보를 분리했습니다.

새 서버와 콘솔을 함께 실행한 뒤 클러스터를 선택합니다. 등록된 클러스터가 없다면 빈 상태가 표시됩니다. 위 PITR 실습만 수행한 환경에는 클러스터가 없을 수 있습니다. 화면을 채우기 위해 가짜 노드나 전환을 생성하지 않습니다.

| 화면에서 할 일 | 확인할 내용 | 그 내용의 의미 |
|---|---|---|
| 토폴로지에서 DB 선택 | 역할, 마지막 헬스 체크, 복제 지연, 연결 관계, 판단 근거 | Primary라는 역할과 실제 헬스 체크 결과 성공은 별개입니다. |
| 실선과 점선 확인 | Proxy의 읽기·쓰기 경로와 Source→Replica 복제 관계 | 승격 후에도 모든 사본이 새 Primary에서 복제한다고 추정하지 않고, 보고된 원본을 표시합니다. |
| 전환 이력 선택 | 당시 원본·후보, Controller 사건과 Agent 실행 단계 | 현재 연결도를 과거 장애 당시 구조로 오해하지 않도록 원본·후보를 따로 보여줍니다. |
| 사건 클릭 | 발생 시각, 서버 기록 시각, 대상, 사유 | 차단·승격·라우팅 반영을 어떤 근거로 확인했는지 알 수 있습니다. |
| 서비스 복원과 백업·Replica 복구 비교 | 서비스 재개 후 백업·Replica 보호가 아직 대기 중인지 | 쓰기가 재개돼도 후속 보호까지 완료됐다는 뜻은 아닙니다. |

조회는 5초 주기로 갱신됩니다. 서버가 제공한 관측 만료 시각과 요청에 걸린 시간을 함께 확인합니다. 응답이 늦게 도착해 이미 만료된 관측은 정상으로 표시하지 않습니다. 조회 실패 시 기존 관계가 남아 있어도 현재 상태는 미확인으로 표시합니다.

타임라인의 막대는 **같은 출처에서 기록된 두 사건 사이의 구간**입니다. 작업 실행 시간, 전체 노드 가동 시간, Application RTO를 뜻하지 않습니다. Controller와 Agent의 시계가 다를 수 있으므로 두 출처를 가로지르는 소요 시간을 계산하지 않습니다. 이전 전환에는 실제 남아 있는 이정표만 표시하고 누락된 중간 시각은 만들지 않습니다.

### 실제 클러스터 화면에서 확인하기

<http://localhost:5173/clusters>에서 등록된 클러스터를 선택합니다. 화면에는 API가 수집한 실제 헬스 체크 결과만 표시됩니다. 클러스터 등록과 Replica 생성은 실제 Docker 자원을 만드는 작업입니다.

1. Primary와 Replica를 클릭하고 오른쪽에서 식별자·복제 지연·마지막 헬스 체크 시각을 확인합니다.
2. HAProxy에서 Primary로 향하는 쓰기 경로와 Replica로 향하는 읽기 경로를 확인합니다. 점선은 Source→Replica 복제 관계입니다.
3. 관측이 만료되면 정상 표시가 사라지고 미확인으로 바뀝니다. 화면 확인을 위해 운영 DB를 임의로 중지할 필요는 없습니다.
4. 실제 전환을 수행한 클러스터에서 전환 이력을 선택합니다. 아직 전환한 적이 없다면 타임라인은 비어 있는 것이 정상입니다.

2026년 12월 24일 로컬 실습 환경에서는 기존 DB #8을 Primary로 등록하고 실제 Replica 1개와 HAProxy를 구성했습니다. Safari의 이 화면에서 모든 헬스 체크 경로 정상, Replica Ready, 복제 지연 0초를 확인했습니다. 자동 Failover는 비활성입니다. 전환은 실행하지 않았으므로 타임라인은 비어 있습니다. 이 값은 당시 관측 결과이며 이후 상태는 화면에서 다시 확인해야 합니다.

### 자동 Failover와 전환 전략 설정

클러스터를 등록할 때 **HA 정책**에서 자동 Failover와 전략을 선택합니다. 기존 클러스터는 토폴로지 위 **HA 설정**에서 같은 항목을 수정합니다. 전략만 선택하고 자동 Failover를 끄면 장애 감지만 수행합니다.

| 전략 | Primary 실행 중 | Primary 컨테이너 종료 | 데이터 유실 판정 |
|---|---|---|---|
| 무손실 우선 | 최종 GTID·데이터·Fencing 검증 후 전환 | 최종 GTID를 확인할 수 없어 중단 | 최종 기준점 검증 필수 |
| 가용성 우선 | 기존 무손실 검증 경로 사용 | Fencing·Relay Log 적용·후보 GTID 검증 후 승격 | 최종 GTID·유실량 미확인 |

가용성 우선은 성공 응답을 받은 트랜잭션도 유실될 수 있습니다. 체크박스로 동의해야 저장할 수 있습니다. Fencing 실패, 후보 접근 불가, GTID 분기, Relay Log 적용 실패에는 승격하지 않습니다. 이 전략이 모든 장애에서 무조건 승격한다는 뜻은 아닙니다.

1. 클러스터를 선택하고 **HA 설정**을 엽니다.
2. **자동 Failover**와 **전환 전략**을 선택합니다. 가용성 우선이면 데이터 유실 가능성에 동의합니다.
3. 필요하면 **헬스 체크 설정**을 펼쳐 주기·타임아웃·임계값을 조정합니다.
4. **저장**을 누릅니다. 이미 장애가 감지된 상태에서 활성화하면 바로 전환 작업이 시작될 수 있습니다.
5. 설정 요약의 전략·활성 상태·정책 버전을 확인합니다. 다른 운영자가 먼저 변경했다면 닫고 다시 열어 최신 설정을 확인합니다.
6. **전환 로그**에는 최신 전환 기록이 바로 표시됩니다. **중단·점검**으로 실패한 행을 찾고, 행을 선택해 오른쪽의 메시지·시각·대상 ID를 확인합니다. **앞뒤 로그**는 검색에 숨겨진 전후 단계도 보여줍니다. **이 이벤트로 필터**는 같은 이벤트만 남깁니다. **전환 결과 근거**의 `fenced`, `finalGtid`, `dataLossPossible` 등은 저장된 결과입니다. 빈 GTID는 `""`, 미기록 필드는 `—`로 구분합니다. `dataLossPossible=true`는 유실 가능성이 있다는 뜻이며 실제 유실량을 뜻하지 않습니다. 이전 전환은 상단 목록에서 선택합니다. 작업 ID는 상세 필드에서 확인합니다.

무손실 우선에서 변경 없이 중단된 작업은 정책 수정 후 새 전환으로 재시도할 수 있습니다. 이미 변경을 시작했거나 실행 결과가 미확정이면 정책 변경만으로 재실행하지 않습니다. 기존 중단 이력은 보존합니다. Switchover·PITR의 검증 조건과 최대 30초 전환 실행 제한은 유지합니다.

설정 폼은 [ha-policy](../db-fleetops-console/src/features/ha-policy), 서버 정책은 [HAPolicy](../src/main/java/com/dbfleetops/ha/domain/HAPolicy.java), 종료된 원본의 실행 경로는 [transition_best_effort.go](../agent-go/internal/infra/replication/transition_best_effort.go)에서 확인합니다. 기존 설치는 [008 스키마 변경](migrations/008-configurable-failover-strategy.sql)을 현재 스키마와 비교하고 API·Worker·Agent를 함께 갱신합니다. 기본 `ddl-auto=update` 설정에서 이미 추가된 컬럼에는 SQL을 중복 실행하지 않습니다. 업그레이드는 기존 클러스터의 자동 Failover 활성 여부를 바꾸지 않습니다.

### 코드에서 따라갈 경로

```text
ClusterDetailPage.vue — 클러스터 선택과 기존 운영 요청
  → useClusterObservation.ts — 공유 조회, 취소, 갱신, 오류 처리
  → observationViewModel.ts — 응답을 노드·연결·시간 구간으로 변환
  → ClusterObservation.vue — 화면 구성과 노드 선택
      → TopologyGraph / NodeDetails — 연결과 헬스 체크 결과
      → TransitionEvents / StateTimeline — 전환 기록과 구간
```

위 화면 코드는 [cluster-observation](../db-fleetops-console/src/features/cluster-observation)에 있습니다. 화면 컴포넌트는 승격을 판단하거나 DB 제어 명령을 보내지 않습니다. 이 분리 덕분에 배치를 바꿔도 HA 정책을 바꿀 필요가 없습니다.

서버는 [TransitionRun](../src/main/java/com/dbfleetops/ha/domain/TransitionRun.java)의 상태 변경과 같은 트랜잭션에 사건을 저장합니다. [TransitionTimelineService](../src/main/java/com/dbfleetops/ha/application/TransitionTimelineService.java)는 저장된 사건과 전환 ID·원본 UUID·대상 UUID가 일치하는 Agent 단계만 읽어서 `GET /api/clusters/{clusterId}/transitions/{transitionId}/timeline`으로 제공합니다. 잘못된 Agent 근거가 다른 전환의 사건처럼 나타나지 않도록 하기 위해서입니다.

기존 Metadata를 업그레이드할 때는 [007 스키마 변경](migrations/007-transition-timeline.sql)을 현재 스키마와 비교합니다. 추가 대상은 `transition_timeline_event`와 `transition_run.evidence_recorded_at`입니다. 현재 기본 설정은 Hibernate `ddl-auto=update`이므로 이미 생성됐다면 같은 SQL을 다시 실행하지 않습니다. 수동 스키마 관리 환경은 제어부 백업 후 서버 기동 전에 누락된 변경을 적용합니다. 기존 사건의 시각은 소급 생성하지 않습니다.

구현 결정과 한계는 [ADR-0019](adr/0019-ha-observation-visualization.md)에 있습니다. 검증 명령은 다음과 같습니다. 콘솔 테스트는 Node 22.12 이상을 사용합니다.

```bash
./gradlew test
node --experimental-strip-types --test db-fleetops-console/tests/*.test.mjs
npm --prefix db-fleetops-console run build
./gradlew platformAcceptanceTest --tests '*TransitionAcceptanceTest'
```

마지막 테스트는 별도 Docker 자원에서 실제 전환을 수행하고 타임라인의 차단·승격 근거를 확인합니다. 결과는 `build/reports/tests/platformAcceptanceTest/index.html`, API 근거는 `build/reports/platform/step08/<실행 ID>/ha-timeline.json`에서 확인합니다. 이 테스트 자원은 종료 시 정리되므로 운영 콘솔에 지속적으로 남는 데모 클러스터가 아닙니다.

## 기존 환경에서 막혔을 때

촬영 중 실제로 만난 두 문제와 해결 범위입니다.

| 증상 | 원인 | 확인·해결 |
|---|---|---|
| 구축 요청에 서버 오류 | 오래된 Metadata의 `job_type`·`task_type` ENUM에 새 작업 종류가 없음 | 기존 스키마와 [006 마이그레이션](migrations/006-transition-ha.sql)의 작업 종류 확장을 대조합니다. |
| 새 구축 Job이 계속 대기 | JVM은 한국 시각으로 예약하고 Worker의 주입된 Clock은 UTC로 비교 | 루트 Compose의 API·Worker `TZ`를 UTC로 통일했습니다. |

기존 데이터가 있는 환경에서 마이그레이션 전체를 무작정 다시 실행하면 이미 존재하는 테이블·컬럼과 충돌합니다. [제어부 백업 절차](../scripts/platform/README.md#제어부-백업과-복원)로 보관한 뒤 현재 스키마를 비교하세요. 촬영 환경에서는 아래 읽기 명령으로 확인하고, 누락된 작업 종류 두 컬럼과 Task 상태 확장만 기존 SQL에서 적용했습니다. 기존 DB와 작업 이력은 삭제하지 않았습니다.

```bash
docker compose exec -T metadata-mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot "$MYSQL_DATABASE" -e "SHOW COLUMNS FROM operation_job LIKE '\''job_type'\''; SHOW COLUMNS FROM operation_task LIKE '\''task_type'\''; SHOW COLUMNS FROM operation_task LIKE '\''status'\'';"'
```

시간 기준을 바꾸기 전에 생성한 대기 작업은 자동으로 고쳐지지 않습니다. 이번 실습에서 생긴 작업 한 건은 시각 보정 후 대상 확인에서 차단됐고, 우회하지 않고 새 요청으로 실습했습니다. 기존 운영 작업은 재요청하기 전에 대상과 실제 실행 여부부터 확인해야 합니다.

Compose 시간 기준의 재발 방지 검사는 다음 명령으로 실행합니다.

```bash
python3 -m unittest discover -s scripts/platform -v
```

## 실습 후 남는 것

내 DB 번호, 복구 작업 주소, 원본·복구본 컨테이너 이름을 기록해 두면 화면과 SQL을 다시 비교할 수 있습니다. 더 실습하지 않을 때는 해당 DB의 **정기 백업·Binlog 보호**를 끄고 **보호 정책 저장**을 누릅니다. 이 동작은 기존 백업을 삭제하지 않습니다.

DB 컨테이너를 정리하려면 해당 관리형 DB의 **볼륨 보존 정리**를 사용합니다. 복구 작업이 참조하는 백업은 참조를 해제하기 전까지 삭제할 수 없습니다. `docker compose down -v`나 전체 Docker 삭제로 정리하지 마세요. 제어부 이력만 없어지고 별도로 생성한 DB가 남을 수 있습니다.

촬영용 원본 DB #8과 복구본은 직접 다시 확인할 수 있도록 남겼고, 촬영 후 해당 DB의 정기 보호 정책은 껐습니다. 결과 화면은 로컬 서비스가 실행 중일 때 [여기](http://localhost:5173/jobs/recovery/8?run=8)에서 볼 수 있습니다. 다른 환경에서는 자신의 DB·복구 번호를 사용합니다.

### GTID 복제 진행과 후보 선정 확인

클러스터 연결도에서 **Replica를 선택하면** 해당 Replica의 **GTID 복제 진행**이 표시됩니다. 여기에는 Primary의 기준 GTID, 수신 집합, 적용 집합, 미수신·적용 대기·미적용 집합이 표시됩니다. 5초 주기로 관측하고 화면도 5초 주기로 갱신하므로 즉시 스트리밍은 아닙니다. 각 행의 관측 시각을 함께 확인합니다. `없음`은 해당 집합에 트랜잭션이 없다는 뜻이고, `미기록`은 관측 데이터가 없다는 뜻입니다. 적용 건수·비율과 남은 건수는 트랜잭션 기준이며 삽입한 행 수와 다릅니다.

예를 들어 Primary가 `UUID:1-100`, Replica 적용이 `UUID:1-80`, 수신이 `UUID:81-90`이면 미수신은 `UUID:91-100`, 적용 대기는 `UUID:81-90`, 전체 미적용은 `UUID:81-100`입니다. UUID별 전체 집합을 비교하며 마지막 숫자 하나로 순위를 판단하지 않습니다. 쓰기 중인 Primary의 기준은 계속 증가합니다. **선택한 전환의 최종 GTID**는 해당 전환에서 확보한 고정된 결과이며 현재 Primary의 최신값과 다릅니다.

다음 자동 전환 후 **전환 로그 → 후보 선정**을 선택합니다. `CANDIDATE_CHECK`에서 후보의 신원·관측 조건을, `CANDIDATE_GTID_COMPARE`에서 다른 후보의 GTID를 포함하는지를, `CANDIDATE_SELECTED`에서 최종 선택을 확인합니다. 제외된 인스턴스는 `CANDIDATE_EXCLUDED`, 전체 선출 중단은 `ELECTION_BLOCKED`로 남습니다. 행의 인스턴스 ID로 대상을 구분하고 **앞뒤 로그**로 Fencing·승격 단계까지 확인할 수 있습니다. 기록 추가 전의 이력에는 후보 선정 로그가 없습니다.


## 실제 INSERT로 복제 진행 확인하기

왼쪽 **모의 테스트**는 선택한 실제 테이블에 INSERT 트랜잭션을 실행하는 화면입니다. 목적은 생성한 쓰기 부하가 MySQL 처리량과 Replica의 적용 지연에 어떻게 반영되는지 확인하는 것입니다. 기존 행을 변경하거나 삭제하지 않으며, 새로 커밋된 행은 종료 후에도 남습니다.

### 실행 전에 필요한 것

- 쓰기 엔드포인트가 준비된 클러스터와 등록된 서비스 계정이 필요합니다. 관리자 계정으로 대체 실행하지 않습니다.
- 호스트 자원 예산에 Runner용 **CPU 0.5개·메모리 256MiB·임시 저장 공간 64MiB**가 남아 있어야 합니다. 스키마 조회와 미리보기도 이 범위의 Runner를 사용합니다.
- 테이블은 InnoDB여야 합니다. 최초 구현에서는 트리거가 있거나 서비스 계정으로 트리거 존재 여부를 확인할 수 없으면 차단합니다. MySQL은 TRIGGER 권한이 없으면 트리거 목록을 숨기므로, 빈 조회 결과만 보고 트리거가 없다고 판단하지 않습니다. 권한은 FleetOps가 자동으로 추가하지 않습니다.
- 루트 Compose는 `WORKLOAD_RUNNER_IMAGE: db-fleet-agent:local`을 설정합니다. 다른 배포에서는 실행 중인 Agent와 같은 버전의 이미지를 지정합니다.

### 화면에서 따라 하기

1. **모의 테스트**에서 클러스터, DB, 테이블을 차례로 선택합니다. 각 목록은 등록된 서비스 계정으로 실제 MySQL을 조회한 결과입니다.
2. 컬럼의 타입·NULL·기본값과 PK·UNIQUE·FK 등을 확인합니다. AUTO_INCREMENT와 생성 컬럼은 DB가 채우므로 입력에서 제외됩니다.
3. 컬럼별 생성 규칙을 설정합니다. 정수 수량은 `범위 난수 1~10`, 금액은 `DECIMAL 범위 100.00~500.00`, 문자열은 `고정값` 또는 `{runId}-{sequence}` 템플릿 등을 선택할 수 있습니다. 컬럼 이름으로 업무 의미를 추측해 값을 넣지는 않습니다. FK는 실제로 존재하는 부모 키를 입력하며 복합 FK는 한 행의 키들을 묶어 입력합니다.
4. 처음에는 **연결 2개·목표 10 TPS·10초·트랜잭션당 1행**처럼 작은 부하로 미리봅니다. 예상 최대 100개 트랜잭션이며, DB 처리 속도나 오류에 따라 실제 커밋 수는 더 적을 수 있습니다.
5. INSERT 문과 생성 행을 확인한 뒤 시작합니다. 미리보기는 INSERT를 실행하지 않습니다. `{runId}`는 실제 실행마다 달라지므로 미리보기와 실제 문자열도 달라집니다.
6. 실행 중 커밋·실패·결과 미확정 건수와 실제 TPS를 확인합니다. 중지를 누르면 새 요청을 멈춥니다. 이미 커밋된 행을 되돌리는 버튼은 아닙니다.
7. 클러스터 연결도에서 **Replica를 클릭**해 GTID 적용 건수와 남은 건수를 봅니다. 부하를 멈춘 뒤 전체 미적용이 0에 도달하는지 확인할 수 있습니다. 다른 애플리케이션의 쓰기도 GTID에 포함되므로 이 수치는 해당 테스트만의 완료율이 아닙니다.

### 결과를 읽는 방법

| 표시 | 의미 |
| --- | --- |
| 커밋 | COMMIT 성공 응답을 받은 트랜잭션 수 |
| 삽입 확인 행 | 커밋 성공 트랜잭션에서 삽입한 행 수. 응답이 유실된 트랜잭션의 행은 제외 |
| 실패 | COMMIT 이전에 오류가 확인된 트랜잭션 수 |
| 결과 미확정 | COMMIT 응답을 받지 못해 실제 반영 여부를 단정할 수 없는 트랜잭션 수. 자동 재실행하지 않음 |
| 미시작 | 생성기 포화·중지·시간 제한 때문에 시작하지 못한 요청 수 |
| 실제 TPS | 경과 시간당 커밋 성공 수. 설정한 목표 TPS와 다를 수 있음 |
| p50 / p95 / p99 | 트랜잭션 처리 지연의 분포. 밀리초 단위로 집계 |

예를 들어 시도 100개 중 커밋 97개·실패 2개·결과 미확정 1개라면, **97개는 성공 응답이 확인됐고 1개는 DB를 추가 확인해야 한다**는 뜻입니다. DB에 정확히 97개만 반영됐다고 단정하면 안 됩니다. Runner 종료나 최종 보고를 확인하지 못한 경우에도 누락된 결과를 0건으로 표시하지 않습니다.

### 코드에서 따라갈 경로

```text
모의 테스트 화면
  → /api/workloads: 대상 조회·미리보기·시작·중지 요청
  → WorkloadService: 미리보기 고정, 중복 실행 차단, 호스트 자원 예약
  → WorkloadAgentService: 해당 호스트 Agent 인증, 명령·진행 결과 전달
  → Go Monitor: Docker Runner 생성·중지·결과 보관
  → Runner: 실제 스키마 확인, 생성 규칙 검증, INSERT 트랜잭션 실행
```

서버 구현은 [workload](../src/main/java/com/dbfleetops/workload), 실행기는 [Go workload](../agent-go/internal/infra/workload), 화면은 [features/workload](../db-fleetops-console/src/features/workload)에 있습니다. 일반 백업 Task와 부하 Runner는 다른 실행 루프를 사용하므로 백업 Task가 끝날 때까지 부하 시작이나 중지가 대기하지 않습니다. 부하의 자원 예약은 HA 전환을 차단하지 않습니다.

설계와 지원 범위는 [ADR-0021](adr/0021-schema-based-workload-testing.md), 수동 스키마 관리 환경의 변경은 [010 마이그레이션](migrations/010-workload-runs.sql)을 참고합니다. `ddl-auto=update`는 새 테이블을 만들지만 기존 MySQL ENUM에 새 값을 추가하지 않을 수 있습니다. `operation_job.job_type`과 `operation_reservation.kind`에 `WORKLOAD`가 있는지 확인하고, 없으면 현재 스키마를 보관한 뒤 010의 해당 ALTER를 적용합니다. 기존 서비스 계정의 권한이 부족하면 화면의 차단 사유를 확인하고 해당 계정과 대상 테이블을 관리자가 검토해야 합니다.


모의 테스트의 회귀 검사는 다음 명령으로 실행합니다.

```bash
./gradlew test --tests 'com.dbfleetops.workload.*'
(cd agent-go && go test ./internal/infra/workload)
(cd db-fleetops-console && node --test tests/workload*.test.mjs)
```

Java 검사는 다른 Agent의 보고 거부·중복 요청·실제 종료 확인 후 예약 해제를 확인합니다. Go 검사는 값 생성·COMMIT 응답 유실·재실행 방지를 확인합니다. 화면 검사는 대상을 바꾼 뒤 이전 미리보기로 실행하지 못하도록 확인합니다.

동시 실행의 자원 예산 검사는 별도 MySQL 컨테이너에서 수행합니다. Docker가 실행 중이어야 하며, 기존 업무 DB를 사용하지 않습니다.

```bash
./gradlew platformAcceptanceTest \
  --tests 'com.dbfleetops.workload.application.WorkloadConcurrencyTest' \
  -x replicationGoTests -x provisioningGoTests -x foundationGoTests \
  -x foundationMonitorTests -x foundationAgentImage
```

이 검사는 같은 클러스터의 중복 실행, 두 클러스터의 마지막 자원 예산 동시 소비, 명령 조회와 결과 보고의 잠금 충돌을 재현합니다. 결과는 `build/reports/tests/platformAcceptanceTest/index.html`에서 확인합니다. Go의 실제 INSERT 검사는 명시적으로 지정한 일회용 fixture가 있을 때만 실행하므로 일반 단위 테스트만 통과했다고 실제 DB 부하까지 검증한 것은 아닙니다.

## 대량 조회 부하 실행

**모의 테스트 → SELECT**를 선택한다. 클러스터와 접속 대상(쓰기 엔드포인트·읽기 엔드포인트·특정 Replica)을 선택하고 데이터베이스를 조회·선택한다. 특정 Replica를 고르면 노드도 선택한다.

SQL을 직접 입력하거나 테이블의 컬럼을 조회한 뒤 **대량 조회 / COUNT / 정렬 조회** 템플릿을 사용한다. LIMIT과 조건은 직접 수정할 수 있다. `SELECT * FROM lesson_orders LIMIT 100000`은 최대 10만 행을 수신하지만 `SELECT COUNT(*) FROM lesson_orders`는 집계 결과 한 행만 수신한다. 반환 행 수로 DB 내부 스캔 행 수를 추정하지 않는다.

동시 연결·목표 QPS·요청 생성 시간·쿼리 제한 시간을 설정하고 **SQL 검증 → 실행 확인 → SELECT 부하 실행** 순으로 진행한다. SQL 검증은 Prepare만 수행한다.

결과의 조회 완료·실패·QPS·p95·반환 행을 확인한다. **SQL · 접속 대상**을 펼치면 실행 SQL과 실제 서버 UUID별 요청 수가 보인다. 결과를 끝까지 받지 못하면 실패이며 이미 받은 행·바이트는 집계에 남는다. 중지는 새 요청을 막고 실행 중 요청을 취소한다.
