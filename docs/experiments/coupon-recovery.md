# MySQL 성능 저하 원인 진단과 복구 시점·복구본 정합성 검증

DB FleetOps의 목적은 **운영자가 MySQL의 성능 저하 원인을 진단하고, 잘못된 데이터 변경이 발생했을 때 복구 시점과 복구본의 정합성을 검증하도록 돕는 것**이다. 쿠폰 지급은 이 두 목적을 실제 업무 상황에서 검증하기 위해 선택한 사례이며, 쿠폰 서비스 자체를 만드는 것이 플랫폼의 목적은 아니다.

이 문서의 실험은 다음 목적에 속하는 하위 작업이다.

| 플랫폼 목적 | 하위 검증 작업 | 운영자가 확인할 내용 |
|---|---|---|
| MySQL 성능 저하 원인 진단 | 1절: 행 잠금 경합과 응답 시간 측정 | 느린 요청이 어느 트랜잭션의 잠금을 기다렸으며, 잠금 해제 후 완료됐는가? |
| 복구 시점 검증 | 2절: 백업 위치 확인, 오류 트랜잭션 식별, PITR 재생 범위 검증 | 복구본에 어느 정상 변경까지 포함됐고, 잘못된 변경은 제외됐는가? |
| 복구본 정합성 검증 | 3절: 수령자 업무 규칙 검사와 PITR 복구본 검사 | 복원한 데이터가 정해진 쿠폰 지급 규칙과 일치하는가? |

복구 시점과 복구본 정합성은 함께 확인해야 한다. 수령자가 올바르더라도 목표 시점의 정상 지급이 빠졌다면 충분한 복구가 아니고, 목표 시점까지 재생했더라도 업무 규칙을 위반한 데이터가 있으면 올바른 복구본이라고 할 수 없다.

4절의 데이터 규모·다중 Agent 실험은 별도의 플랫폼 목적이 아니다. 앞의 진단·복구 검증 기능을 운영하는 데 필요한 보조 검증이다. 이번에는 복구 작업의 규모별 처리 시간과 여러 Agent의 백업 실행·장애 영향을 확인했다. 실험 수치와 결과는 이 문서에서 관리하며 README와 구조 문서는 이 문서를 참조한다.

## 실험 시나리오와 가정

### 게임 A·B와 Agent의 역할

**시나리오 가정:** 한 운영팀이 서로 다른 두 게임의 MySQL을 같은 플랫폼에서 관리한다. 게임 A·B는 이 상황을 표현하기 위한 이름이다. 실제 게임 애플리케이션을 구현한 것은 아니며, 각 게임의 DB와 이를 담당하는 Go Agent를 별도 Docker 컨테이너로 실행했다. 두 게임의 DB는 복제 관계가 아니고 데이터를 공유하지 않는다.

Agent는 플랫폼에서 받은 백업·복원 검증 작업을 실행하는 프로그램이다. 한 Agent의 작업이 지연되거나 Agent가 정지했을 때 다른 Agent의 작업까지 막히는지 확인하기 위해 두 환경을 구성했다.

| 대상 | 실제 구성 | 실험 역할 |
|---|---|---|
| 게임 A | `game-a` MySQL, `coupon_lab` 스키마, DB ID 2 | 쿠폰 행 잠금과 응답 시간 측정. 동시 작업·장애 실험에서는 작업 지연 또는 Agent 정지를 발생시키는 대상. |
| Agent A | `agent-a`, Agent ID 2 | 게임 A 백업 실행. 장애 실험에서 정지·재시작하는 Agent. |
| 게임 B | `game-b` MySQL, `coupon_lab` 스키마, DB ID 3 | 수령자 오류 주입과 백업·교정 대상. Agent A 장애 실험에서는 정상 처리를 유지해야 하는 비교 대상. |
| Agent B | `agent-b`, Agent ID 3 | 게임 B 백업·복원 검증 실행. Agent A의 상태와 관계없이 작업을 완료하는지 확인. |
| 독립 복원 DB | `recovery` MySQL, `coupon_lab` 스키마 | 게임 B의 덤프와 binlog로 사고 직전 데이터를 복원. 게임 A·B의 현재 데이터를 덮어쓰지 않음. |
| 복구본 검사 스키마 | 게임 B MySQL의 `coupon_pitr`, DB ID 4 | 독립 복원 DB의 결과를 복사해 Agent B가 검사하는 대상. 현재 원본인 `coupon_lab`과 구분. |

잠금 실험의 **잠금 보유 연결과 대기 연결은 모두 게임 A의 같은 MySQL에 접속**한다. 게임 A와 게임 B가 서로 잠금을 거는 실험이 아니다.

### 쿠폰 데이터 모델과 업무 규칙

**업무 가정:** 발급 쿠폰마다 소유자가 있고, 쿠폰은 그 소유자에게 한 번만 지급해야 한다. 이 규칙은 실험용으로 정한 것이며 모든 게임의 쿠폰 정책을 뜻하지 않는다. 계정과 지급 기록은 모두 합성 데이터다.

| 테이블 | 주요 컬럼 | 의미 |
|---|---|---|
| `coupon` | `id`, `owner_id` | 발급 쿠폰 ID와 지급받아야 할 계정 ID |
| `grant_record` | `request_id`, `coupon_id`, `recipient` | 지급 요청 ID, 지급한 쿠폰 ID, 실제 수령 계정 ID |
| `request_receipt` | `request_id`, `recipient` | 요청별로 기록한 기대 수령자. 실제 지급 결과와 대조하는 기준. |

`grant_record.request_id`는 기본 키이고 `coupon_id`에는 UNIQUE 제약이 있다. 따라서 같은 쿠폰의 지급 행을 중복으로 만들 수 없다. 아래의 “지급 101”은 `request_id=101`을 뜻하며, 계정 ID `10001`과 구분한다. [데이터 생성 SQL](../../scripts/coupon_reconciliation.py)

**정합성 검사의 가정:** 오류는 지급 기록의 수령자만 바꾸며, 쿠폰 소유자와 요청 기록은 올바르게 유지된다. `request_receipt`는 실험 코드가 같은 MySQL에 따로 저장한 기록이다. 외부 감사 시스템의 기록이나 변조 방지 기능을 검증한 것은 아니다. 수령자와 비교 기준이 함께 잘못 바뀌면 이번 대조만으로 오류를 찾지 못할 수 있다.

### 오류 주입과 복구 목표

오류 주입은 잘못된 변경을 의도적으로 실행해 장애 상황을 재현하는 방법이다. 게임 B에서 다음 순서로 실행했다.

| 순서 | 변경 | 기대 상태 |
|---|---|---|
| 1 | 플랫폼에서 기초 데이터 백업 | 지급 101·102는 아직 없음 |
| 2 | 쿠폰 1을 계정 10001에 정상 지급 | 지급 101의 수령자 10001 |
| 3 | 지급 101의 수령자를 90001로 변경 | 재현하려는 데이터 오류 |
| 4 | 쿠폰 2를 계정 10002에 정상 지급 | 지급 102의 수령자 10002 |

복구 목표는 두 가지다. **시점 복구본**에는 오류 직전 상태를 만들어 지급 101의 원래 수령자를 확인한다. **현재 원본**에서는 잘못된 지급 101만 교정하고, 오류 이후 정상 지급된 102는 보존한다. 과거 장부를 복사하는 일과 현재 장부의 오타만 고치는 일이 다르듯이, 두 결과는 따로 검사해야 한다.

### 실행 환경과 구현 범위

- 실험 ID: `coupon-20261205`
- 실행 위치: 동일 Mac의 Docker. 물리 서버 장애 격리는 검증하지 않음.
- 게임 A·B MySQL: 8.0.41, 각 CPU 1개·메모리 1GiB 제한
- Agent A·B: 각 CPU 1개·메모리 512MiB 제한
- binlog 형식: ROW. 행의 변경 내용을 기록하는 형식.
- 연결 상태: 두 DB 연결 점검 성공. 경합이 없을 때 잠금 조회 API는 HTTP 200과 빈 배열 반환.
- 요청 범위: MySQL에 직접 실행한 SQL. 게임 앱의 HTTP 응답 시간은 측정하지 않음.
- 플랫폼 수행: 잠금 조회, 백업 생성, 덤프 복원 검증, 업무 규칙 결과 표시
- 별도 스크립트 수행: 오류 주입, binlog 분석·재생, 현재 원본의 선택 교정
- 실행 코드 식별: `*-invocation-*.json`의 코드 버전·스크립트 SHA-256

[Compose 설정](../../infra/mysql/coupon/compose.yml) · [게임 A 환경](coupon-20261205/game-a-environment.json) · [게임 B 환경](coupon-20261205/game-b-environment.json) · [API 원본 응답](coupon-20261205/api.jsonl)

![게임 A 연결 화면. DB 번호 2와 담당 Agent 2, 연결 성공을 확인한다.](../../output/playwright/coupon-game-a-connected.png)

![게임 B 연결 화면. DB 번호 3과 담당 Agent 3, 연결 성공을 확인한다.](../../output/playwright/coupon-game-b-connected.png)

## 1. 행 잠금 경합과 응답 시간

이 절은 **MySQL 성능 저하 원인 진단**의 하위 실험이다. 성능 저하 원인 중 행 잠금 경합을 재현하고, 느린 요청과 차단 트랜잭션의 관계를 플랫폼에서 식별할 수 있는지 확인한다. MySQL의 모든 성능 저하 원인을 검증하는 실험은 아니다.

### 잠금 보유 트랜잭션과 대기 세션 식별

행 잠금은 트랜잭션이 변경 중인 행을 다른 트랜잭션이 동시에 변경하지 못하게 하는 장치다. 트랜잭션은 COMMIT으로 변경을 확정하거나 ROLLBACK으로 취소하는 작업 단위다. 공용 공책의 같은 칸을 두 사람이 고칠 때 먼저 고치는 사람이 끝날 때까지 기다리는 것과 같다. SQL 한 문장이 끝나도 트랜잭션이 종료되지 않았다면 잠금은 남을 수 있다.

세션은 클라이언트가 MySQL에 접속해 작업하는 연결이다. 연결 ID는 각 세션을 구분하는 번호다. 느린 요청의 연결 ID와 콘솔의 대기 세션 ID를 대조해야, 다른 요청의 잠금을 잘못 원인으로 지목하지 않을 수 있다.

재현 조건:

- 대상: 게임 A의 `coupon.id=1`
- 잠금 보유 세션: UPDATE 후 트랜잭션 종료를 150초 동안 지연
- 대기 세션: 같은 행에 UPDATE 실행
- SQL: `owner_id=owner_id`로 기존 값 유지. 실제 쿠폰 지급이 아니라 행 잠금 재현을 위한 요청.
- 해제: 보유 세션 ROLLBACK 후 대기 세션 완료와 잠금 대기 관계 제거 확인

```sql
-- 게임 A에 접속한 두 세션에서 각각 실행
SELECT CONNECTION_ID();
START TRANSACTION;
UPDATE coupon SET owner_id=owner_id WHERE id=1;
-- 보유 세션은 촬영 후 ROLLBACK, 대기 세션은 UPDATE 완료 후 COMMIT
```

[실행 코드](../../scripts/coupon-platform-experiment.py)의 `lock()`은 두 연결 ID를 기록하고, 잠금 조회 API에서 같은 연결 쌍을 찾는다.

```bash
python3 scripts/coupon-platform-experiment.py lock --hold 150 --out docs/experiments/coupon-20261205
```

관측 결과:

- 대기 세션: 연결 ID `209`, 트랜잭션 ID `1844`
- 잠금 보유 세션: 연결 ID `210`, 트랜잭션 ID `1843`
- 보유 세션 ROLLBACK 후: 대기 요청 완료, 해당 연결 쌍의 잠금 대기 관계 제거
- 총 대기 시간: 150.078초. 의도적으로 설정한 보유 시간이며 평상시 서비스 지연이 아님.
- 지급 행 수: 1건 유지. 잠금 실험은 새 지급을 추가하지 않음.

[대기 중 API·요청 기록](coupon-20261205/lock-held.json) · [해제 후 결과](coupon-20261205/lock-released.json)

![잠금 대기 화면. 요청에서 기록한 대기 연결 209와 보유 연결 210이 콘솔의 연결 ID와 일치한다.](../../output/playwright/coupon-lock-held.png)

![잠금 해제 후 화면. 새로 조회한 대기 목록에서 연결 209와 210의 차단 관계가 사라졌다.](../../output/playwright/coupon-lock-released.png)

### 잠금 보유 시간과 p95 응답 시간 비교

잠금 보유 시간은 잠금을 획득한 뒤 해제할 때까지의 시간이다. 공책을 받기 전에 쉬면 다른 사람이 사용할 수 있지만, 공책을 잡고 쉬면 뒤의 사람도 기다린다. 같은 지연을 잠금 획득 전과 후에 넣어 비교하면 잠금 보유가 다른 요청에 미치는 영향을 구분할 수 있다.

p95는 응답 시간을 짧은 순서로 정렬했을 때 95% 지점의 값이다. 이번에는 요청이 8개이고 nearest-rank 방식으로 계산하므로 각 반복의 p95는 가장 느린 요청 값이다.

- 대상: 게임 A
- 동시 요청: 8개
- 인위적 지연: 요청마다 200ms
- 반복: 조건별 3회
- 측정 코드: `benchmark()`
- 시간 범위: Docker CLI 실행·MySQL 연결·SQL 실행 포함

| 조건 | 반복 1 p95 | 반복 2 p95 | 반복 3 p95 | 관측된 차단 관계 수 최댓값 |
|---|---:|---:|---:|---:|
| 서로 다른 쿠폰, 잠금 후 지연 | 0.564초 | 0.390초 | 0.457초 | 0 |
| 같은 쿠폰, 잠금 후 지연 | 1.902초 | 1.767초 | 1.806초 | 28 |
| 같은 쿠폰, 잠금 전 지연 | 0.447초 | 0.444초 | 0.405초 | 0 |

모든 반복에서 8건이 완료됐고 타임아웃은 0건이었다. 같은 쿠폰을 잠근 뒤 지연시킨 조건에서 잠금 대기와 응답 시간 증가가 함께 관측됐다. 표의 28은 세션 수가 아니라 API가 반환한 대기·차단 관계의 수다. 다른 조건의 0은 조회 시점에 대기를 관측하지 못했다는 뜻이며, 아주 짧은 대기까지 없었다는 보장은 아니다. [연결별 측정 원본](coupon-20261205/benchmark.json)

## 2. 바이너리 로그 기반 시점 복구(PITR)

이 절은 **복구 시점 검증**의 하위 실험이다. 복원 명령의 성공 여부뿐 아니라, 복구본에 포함된 변경과 제외된 변경을 지급 ID로 확인한다.

시점 복구(PITR, Point-in-Time Recovery)는 백업을 복원한 뒤 변경 로그를 목표 지점까지만 적용해 과거 상태를 만드는 방법이다. 덤프가 한 시점의 장부 사진이라면, binlog는 그 이후 장부의 변경 기록에 해당한다. 덤프만 복원하면 백업 이후 정상 지급이 빠지고, binlog를 끝까지 적용하면 잘못된 수령자 변경까지 포함된다.

### 백업 Job·Task와 덤프 무결성

Job은 사용자가 요청한 운영 작업이고, Task는 그 작업을 처리하기 위해 Agent에 맡긴 실행 단위다. 덤프 무결성 검사는 백업 파일이 전달 과정에서 달라지지 않았는지 확인하는 검사다. 파일 내용으로 계산한 SHA-256 체크섬을 대조한다. 체크섬이 같다는 것은 파일이 일치한다는 근거이지 수령자 데이터가 올바르다는 뜻은 아니다.

- 원본 DB: 게임 B
- 백업 Job: `16`
- 백업 Task / 복원 검증 Task: `12` / `13`
- 덤프 파일: `coupon_lab-20261205-061307.sql`, 3,788바이트
- binlog 파일 / 재생 시작 위치: `mysql-bin.000003` / `2013`
- SHA-256: `afada76399087376a9587c3794acc5289b1723bec6117417b37a3d8664d07b35`
- 대조 결과: 덤프 주석과 API의 binlog 위치 일치. Agent 보고 체크섬과 실제 파일 체크섬 일치.

```bash
python3 scripts/coupon-platform-experiment.py backup --game game-b --label baseline-b --out docs/experiments/coupon-20261205
python3 scripts/coupon-platform-experiment.py task-evidence --out docs/experiments/coupon-20261205
```

[Job·Task·체크섬 대조](coupon-20261205/backup-task-chain.json) · [복원 검증 응답](coupon-20261205/baseline-b-verification.json) · [실제 덤프](coupon-20261205/job-16-backup.sql)

![Job 16 화면. 백업·검증 Task와 binlog 시작 위치 2013을 확인한다. 이 화면의 업무 규칙 결과는 덤프 복원 검사이며 PITR 결과가 아니다.](../../output/playwright/coupon-job-16-evidence.png)

### 수령자 불일치 탐지와 오류 트랜잭션 식별

수령자 불일치 탐지는 요청 기록의 기대 수령자와 실제 지급 수령자를 비교해 다른 행을 찾는 것이다. 오류 트랜잭션 식별은 그 행을 잘못 변경한 트랜잭션을 binlog에서 찾는 것이다. 진단 SQL에 지급 ID 101을 미리 넣지 않고 아래 대조로 영향받은 지급을 찾았다.

```sql
SELECT r.request_id,
       r.recipient AS expected_recipient,
       g.recipient AS actual_recipient
FROM request_receipt r
LEFT JOIN grant_record g ON g.request_id=r.request_id
WHERE g.request_id IS NULL OR g.recipient<>r.recipient
ORDER BY r.request_id;
```

반환 결과는 `101 / 10001 / 90001`이었다. 지급 101의 기대 수령자는 10001인데 현재 DB에는 90001이 저장돼 있다는 뜻이다. [오류 주입·영향 지급 결과](coupon-20261205/incident.json) · [실행 SQL 원본](coupon-20261205/sql.jsonl)

`recover()`는 binlog를 사람이 읽을 수 있는 행 변경 형태로 해석하고, 발견한 지급 ID와 잘못된 수령자 값이 포함된 UPDATE 이벤트를 검색한다. 해당 파일에서 후보가 정확히 하나인지 검사한다. 사고 시각만으로 종료 위치를 자동 선택하는 코드는 아니다.

- 변경 이벤트: 지급 101의 수령자 `10001 → 90001`
- 이벤트 시각: `06:19:31 UTC`
- 이벤트 위치: `8748`
- 해당 트랜잭션 시작 위치: `8513`

[binlog 분석 코드](../../scripts/coupon-platform-experiment.py) · [후보 이벤트와 선택 위치](coupon-20261205/boundary-discovery.json) · [해석한 binlog 원본](coupon-20261205/decoded-binlog.txt)

### binlog 재생 종료 위치와 트랜잭션 경계

binlog 위치는 로그 파일 안의 바이트 위치다. 지급 ID나 시각이 아니며 파일명과 함께 읽어야 한다. 트랜잭션 경계는 한 트랜잭션의 시작과 끝이다. 잘못된 변경이 포함된 트랜잭션 전체를 제외하기 위해 UPDATE 이벤트 위치 8748이 아니라 그 트랜잭션의 시작 위치 8513에서 재생을 멈췄다.

이번 재생 범위는 `mysql-bin.000003`의 **2013 이상, 8513 미만**이다. 시작 위치는 덤프에 기록된 값이며 종료 위치는 위 binlog 분석으로 찾았다.

```bash
# 독립 복원 서버에서 재생할 SQL 생성: 종료 위치의 트랜잭션은 제외
mysqlbinlog --verify-binlog-checksum \
  --start-position=2013 --stop-position=8513 /tmp/coupon-binlog

# 덤프 복원·binlog 재생·결과 저장을 수행하는 실험 코드
python3 scripts/coupon-platform-experiment.py recover --out docs/experiments/coupon-20261205
```

[실제 재생 SQL](coupon-20261205/job-16-replay.sql)

### 덤프 복원·PITR·선택적 데이터 교정 결과

선택적 데이터 교정은 현재 원본 전체를 과거로 돌리지 않고, 확인된 오류 행만 수정하는 것이다. 이번에는 복구본에서 지급 101의 원래 수령자를 확인하고, 원본의 해당 지급 ID와 교정 전 수령자를 조건으로 UPDATE했다. 변경 행 수가 정확히 1인지도 검사했다.

| 검사 대상 | 지급 101 수령자 | 지급 102 수령자 | 의미 |
|---|---|---|---|
| Job 16 덤프만 복원한 DB | 없음 | 없음 | 두 지급 모두 백업 이후 발생 |
| binlog 재생 후 과거 복구본 | 10001 | 없음 | 정상 지급 101 포함, 오류와 그 이후 지급 102 제외 |
| 지급 101만 교정한 현재 원본 | 10001 | 10002 | 잘못된 수령자만 수정하고 이후 정상 지급 보존 |

과거 복구본에서 102가 없는 것은 목표 시점에 맞는 결과다. 반대로 교정 후 현재 원본에서 102가 사라졌다면 정상 지급을 잃은 것이므로 실패다. [복구·교정 원본 결과](coupon-20261205/platform-pitr.json)

플랫폼은 덤프 생성과 덤프 복원 검증을 수행했다. binlog 분석·재생과 원본 교정은 별도 Python 코드가 수행했다. 콘솔에는 이번 종료 위치 8513을 선택해 PITR을 실행하는 UI가 없다.

## 3. 쿠폰 수령자 정합성 검증

이 절은 **복구본 정합성 검증**의 하위 실험이다. 행 수가 같아도 수령자가 잘못될 수 있으므로 업무 규칙으로 값을 검사한다. 교정된 현재 원본과 과거 PITR 복구본은 검사 대상을 구분한다.

### 행 수 검사와 업무 규칙 검사

정합성은 서로 맞아야 하는 데이터의 관계가 실제로 맞는지를 뜻한다. 행 수 검사는 기록의 개수를 세고, 업무 규칙 검사는 지정한 값의 관계를 대조한다. 선물 세 개 중 하나의 이름표가 바뀌어도 개수는 세 개인 것처럼, 수령자 변경은 행 수 검사만으로 찾을 수 없다.

검증 프로필 `COUPON_GRANT_V1`은 쿠폰 지급을 검사하는 규칙 묶음이다. Go Agent는 덤프를 임시 스키마에 복원한 뒤 아래 SQL로 수령자 위반 건수를 계산한다.

```sql
SELECT COUNT(*) AS violation_count
FROM grant_record g
LEFT JOIN coupon c ON c.id=g.coupon_id
WHERE c.id IS NULL OR g.recipient<>c.owner_id;
```

이 SQL은 연결된 쿠폰이 없거나 지급 수령자가 쿠폰 소유자와 다른 행을 센다. 앞 절의 영향 지급 탐지는 `request_receipt`와 비교하지만, Agent의 이 규칙은 `coupon.owner_id`와 비교한다. 두 검사에서 사용하는 기준 데이터가 다르다.

| 원본 데이터 상태 | Job | 백업 / 검증 Task | 검사한 쿠폰 / 지급 행 | 기술적 복원 | 수령자 위반 | 업무 규칙 |
|---|---:|---|---|---|---:|---|
| 수령자 오류 포함 | 17 | 14 / 15 | 10 / 3 | 통과 | 1 | 실패 |
| 지급 101 교정 후 | 18 | 16 / 17 | 10 / 3 | 통과 | 0 | 통과 |

두 백업 모두 덤프 복원에는 성공했고 검사한 행 수도 13행으로 같았다. 수령자 위반만 1건에서 0건으로 달라졌다. 13행은 쿠폰 10행과 지급 3행의 합이며 요청 기록 테이블은 이 합산에 포함하지 않는다. 위반 0건은 이 규칙을 통과했다는 뜻이지 모든 종류의 데이터 오류가 없다는 뜻은 아니다.

[규칙 정의](../../src/main/java/com/dbfleetops/backup/infra/CodeBusinessVerificationProfiles.java) · [Go 검사 코드](../../agent-go/internal/infra/restore/mysql_business_verifier.go) · [오류 상태 결과](coupon-20261205/damaged-verification.json) · [교정 상태 결과](coupon-20261205/corrected-verification.json)

![Job 17. 복원은 완료됐지만 수령자 위반 1건으로 업무 규칙 검사가 실패했다.](../../output/playwright/coupon-job-17-failed.png)

![Job 18. 교정 후에도 행 수는 13행이며 수령자 위반은 0건이다. 지급 102 보존 여부는 앞 절의 원본 SQL 결과로 확인한다.](../../output/playwright/coupon-job-18-corrected.png)

### PITR 복구본의 Agent 검증

현재 원본의 검사가 통과해도 과거 복구본까지 검사한 것은 아니다. 두 DB의 데이터 시점이 다르므로 PITR 결과도 별도로 확인했다.

- 입력: Job 16 덤프와 binlog로 만든 독립 복원 DB의 결과
- 전달: 게임 B의 새 스키마 `coupon_pitr`로 복사 후 지급 행 전체 대조
- 등록: 플랫폼 DB ID `4`, 담당 Agent B
- 검증 작업: Job `23`, 백업 Task `25`, 복원 검증 Task `26`
- 결과: 쿠폰 10행·지급 2행, 수령자 위반 0건
- 지급 구성: 기초 지급 1행과 지급 101. 지급 102는 없음.

실행 경로는 **Job 16 백업 → 별도 스크립트 PITR → 복구본 사본 → Job 23 Agent 검증**이다. Job 16 하나가 PITR까지 수행한 결과는 아니다. [복구본 전달·행 비교](coupon-20261205/pitr-agent-chain.json) · [Agent 검증 응답](coupon-20261205/pitr-copy-verification.json)

![Job 23. 과거 복구본 사본의 12행과 위반 0건을 확인한다. 화면의 binlog 위치는 사본을 다시 백업한 위치이며 원래 사고 트랜잭션 위치 8513과 다르다.](../../output/playwright/coupon-job-23-pitr-copy.png)

## 4. 데이터 규모와 다중 Agent 실행

이 절은 **진단·복구 검증 기능의 운영 조건을 확인하는 보조 실험**이다. 복구 데이터가 많아질 때의 처리 시간과, 한 Agent의 지연·정지가 다른 Agent의 백업 작업에 미치는 영향을 확인한다. 이 결과만으로 성능 저하 원인을 진단했거나 복구본의 정합성을 입증했다고 보지는 않는다.

### MySQL 데이터 규모별 복구 시간

복구 시간은 백업 데이터의 양과 실행 환경에 영향을 받는다. 책을 옮길 때 포장·운반·정리 시간이 각각 다르듯이, DB도 덤프 생성·복원, 로그 준비·재생, 업무 규칙 검사 시간을 나누어 측정해야 오래 걸리는 단계를 알 수 있다.

- 대상: 게임 A·B와 별도 Compose 프로젝트의 원본·복원 MySQL
- 원본: MySQL 8.0.41, ARM64
- 복원: MySQL 8.0.46, AMD64 에뮬레이션
- 자원: DB 각각 CPU 1개·메모리 1GiB
- 데이터 디렉터리: tmpfs. 메모리를 저장 공간으로 사용하는 파일 시스템.
- 동시 부하: 같은 Mac의 API·Worker·다른 실험 컨테이너 실행
- 반복: 발급 쿠폰 10만·100만 건 각각 2회, 최종 코드의 r3·r4
- 건수 측정: `COUNT(*)`. 용량은 `ANALYZE TABLE`과 통계 캐시 해제 후 조회.

[실행 코드](../../scripts/mysql-pitr-rehearsal.py) · [자원 설정](../../infra/mysql/pitr/compose.yml)

```bash
python3 scripts/mysql-pitr-rehearsal.py --coupons 100000 --evidence docs/experiments/coupon-20261205/scale-100000-r3
python3 scripts/mysql-pitr-rehearsal.py --coupons 100000 --evidence docs/experiments/coupon-20261205/scale-100000-r4
python3 scripts/mysql-pitr-rehearsal.py --coupons 1000000 --evidence docs/experiments/coupon-20261205/scale-1000000-r3
python3 scripts/mysql-pitr-rehearsal.py --coupons 1000000 --evidence docs/experiments/coupon-20261205/scale-1000000-r4
```

재실행할 때는 기존 증거를 덮어쓰지 않도록 새 `--evidence` 경로를 지정한다.

| 발급 쿠폰 | 사고 후 지급 행 | 테이블 데이터 바이트 | 보조 인덱스 바이트 | 덤프 바이트 | 보관 binlog 바이트 | 재생 구간 바이트 |
|---:|---:|---:|---:|---:|---:|---:|
| 100,000 | 10,002 | 14,532,608 | 163,840 | 1,590,113 | 1,037,961 | 504 |
| 1,000,000 | 100,002 | 92,422,144 | 1,589,248 | 17,070,693 | 10,347,651 | 504 |

데이터·인덱스 용량은 MySQL의 할당 통계다. 실제 재생 범위는 두 규모 모두 504바이트로, 큰 덤프를 복원한 뒤 작은 변경을 적용한 조건이다. 보관한 binlog 전체를 재생한 것은 아니다. 504바이트에는 통계 갱신 이벤트와 정상 지급 트랜잭션이 포함되며, 출력된 재생 SQL 파일은 각각 3,744·3,758바이트다.

| 규모 / 반복 | 덤프 생성 | 덤프 복원 | 로그 준비 | 로그 재생·결과 조회 | 업무 규칙 검사 |
|---|---:|---:|---:|---:|---:|
| 10만 / r3 | 0.098초 | 0.456초 | 0.362초 | 0.258초 | 0.114초 |
| 10만 / r4 | 0.177초 | 1.113초 | 0.388초 | 0.304초 | 0.097초 |
| 100만 / r3 | 0.300초 | 3.305초 | 1.260초 | 0.245초 | 0.172초 |
| 100만 / r4 | 0.270초 | 3.717초 | 1.236초 | 0.278초 | 0.336초 |

로그 재생 시간에는 결과 조회와 Docker 실행 비용이 포함된다. 업무 규칙 시간은 교정 후 원본에서 불일치 COUNT를 실행한 시간이며 Go Agent의 검사 시간과 다르다. 이 수치는 해당 로컬 환경의 관측값이며 운영 서버의 예상 복구 시간으로 일반화할 수 없다.

모든 반복에서 복구본의 지급 101은 10001, 지급 102는 없음으로 확인됐다. 교정한 원본에서는 101=10001·102=10002를 보존했고 불일치는 0건이었다.

[10만 r3](coupon-20261205/scale-100000-r3/result.json) · [10만 r4](coupon-20261205/scale-100000-r4/result.json) · [100만 r3](coupon-20261205/scale-1000000-r3/result.json) · [100만 r4](coupon-20261205/scale-1000000-r4/result.json). 각 폴더의 `backup.sql`, `mysql-bin.000003`, `replay.sql`이 복원 입력이다.

### Agent 간 동시 작업과 장애 격리

동시 작업은 한 Agent가 실행 중일 때 다른 Agent도 작업을 처리하는 것이다. 장애 격리는 한 Agent가 멈춰도 다른 Agent의 작업이 계속되는 것이다. 계산대 하나가 바쁜 상황과 고장 난 상황이 다르듯이 두 조건을 별도로 실행했다.

`agents_trial()`은 게임 A의 테이블 잠금으로 백업을 기다리게 한다. processlist에는 `Waiting for table flush`가 기록됐다. 긴 작업 구간을 확보하는 방법이며 대용량 백업 처리량을 측정하는 조건은 아니다.

```sql
-- 게임 A 백업이 대기하도록 유지하고, 실험 종료 시 해제
LOCK TABLES coupon WRITE;
-- 다른 세션에서 플랫폼 백업 실행
UNLOCK TABLES;
```

Task lease는 Agent가 해당 Task를 처리할 수 있는 권한의 유효 기간이다. 기한이 있는 작업표처럼, Agent가 사라졌을 때 실행권을 계속 점유하지 않도록 한다. lease 만료 뒤 Task가 다시 대기 상태가 되는지와 재시작 후 재시도가 성공하는지를 확인했다.

| 실행 | Agent A | Agent B | 관측 결과 |
|---|---|---|---|
| 동시 작업 | Job 19, `06:21:53.299–06:22:35.050 UTC` | Job 20, `06:21:58.354–06:22:02.161 UTC` | A 실행 구간 안에 B 요청·완료가 포함됨. 두 Job 성공. |
| Agent 정지 | Job 21의 Task 22 실행 중 Agent A 정지 | Job 22, `06:22:53.514–06:22:56.143 UTC` 성공 | A Task는 lease 만료 후 `RUNNING → QUEUED`. A 재시작 후 2차 시도로 성공. |

장애 실행에서 A의 마지막 heartbeat는 `15:22:45.961 KST`, Task lease 만료는 `06:23:49.955 UTC`, 재시작 후 Job 완료는 `06:24:41.397 UTC`였다. Job·Task는 UTC, Agent 기록은 KST이므로 비교할 때 KST에서 9시간을 뺀다.

[실행 코드](../../scripts/coupon-platform-experiment.py) · [동시 작업 시간순 기록](coupon-20261205/overlap-timeline.json) · [A 완료](coupon-20261205/overlap-a-final.json) · [B 완료](coupon-20261205/overlap-b-job.json) · [장애 시간순 기록](coupon-20261205/fault-timeline.json) · [A 재시도](coupon-20261205/fault-a-final.json) · [장애 중 B 완료](coupon-20261205/fault-b-job.json)

![동시 작업 반복 실행. Agent A의 Job 26이 실행 중일 때 Agent B의 Job 27은 성공했다.](../../output/playwright/docs-experiments-coupon-20261205-overlap-captured-r2-overlap-jobs.png)

위 화면은 별도 반복 실행이다. [Job 26·27 시간순 기록](coupon-20261205/overlap-captured-r2/overlap-timeline.json)에서 실행 구간을 확인할 수 있다.

![Agent 장애 실행. A가 정지한 뒤 Job 21이 아직 실행 중인 동안 B의 Job 22는 성공했다.](../../output/playwright/coupon-agent-fault-jobs.png)

### Heartbeat 타임아웃과 Agent 상태

Heartbeat는 Agent가 서버에 주기적으로 보내는 생존 신호다. “저 살아 있어요”라는 연락과 같다. 타임아웃은 정해진 시간 동안 신호를 받지 못한 상태다. 신호 단절은 Agent 정지나 네트워크 문제로 발생할 수 있으므로 컴퓨터 전원 종료를 확정하는 근거는 아니다.

수정 전에는 heartbeat가 109초 끊겨도 API가 저장된 `ONLINE`을 그대로 반환했다. 장애 촬영 반복인 Job 28·29에서도 Agent A의 경과 시간은 늘어났지만 상태는 연결로 남았다. [수정 전 장애 기록](coupon-20261205/fault-captured/fault-timeline.json)

![수정 전 화면. Agent 2의 heartbeat 경과 1분과 Agent 3의 3초가 보이지만 둘 다 연결로 표시됐다.](../../output/playwright/docs-experiments-coupon-20261205-fault-captured-fault-heartbeat.png)

목록·상세가 공유하는 [API 응답 코드](../../src/main/java/com/dbfleetops/agent/dto/AgentConsoleResponse.java)에서 조회 시점의 heartbeat 경과 시간을 반영하도록 수정했다.

- heartbeat 주기: 실험 Agent 기준 5초
- 표시 기준: 저장 상태가 ONLINE일 때, 경과 60초 이상 또는 heartbeat 기록 없음이면 응답을 OFFLINE으로 변경
- 새 heartbeat 수신: 기존 처리 코드가 ONLINE과 수신 시각 갱신
- 기존 DISABLED·명시적 OFFLINE: 조회 시 그대로 유지
- 화면 갱신: 새로고침 시 조회. 자동 실시간 갱신은 아님.
- 변경 범위: 콘솔 조회 응답. DB 저장 상태의 주기적 갱신, Task 배정 정책, Prometheus 저장 상태 집계는 변경하지 않음.

```java
if (observedStatus == AgentStatus.ONLINE
        && (delaySeconds == null || delaySeconds >= HEARTBEAT_TIMEOUT_SECONDS)) {
    observedStatus = AgentStatus.OFFLINE;
}
```

[경계값 테스트](../../src/test/java/com/dbfleetops/agent/dto/AgentConsoleResponseTest.java)는 60초 직전·정확히 60초·기록 없음·상태 유지·heartbeat 복귀를 검사한다. [실제 정지 검증 코드](../../scripts/verify-agent-heartbeat.py)는 Agent A만 정지하고, 검사 종료 시 다시 시작한다.

```bash
python3 scripts/verify-agent-heartbeat.py --out docs/experiments/coupon-20261205/heartbeat-fix-r2
```

| 수정 후 관측 | Agent A 목록·상세 | Agent B |
|---|---|---|
| `06:45:15 UTC`, A heartbeat 경과 61초 | OFFLINE | ONLINE, 경과 4초 |
| `06:45:22 UTC`, A 재시작 후 새 신호 수신 | ONLINE, 경과 2초 | ONLINE |

[정지 전](coupon-20261205/heartbeat-fix-r2/before.json) · [정지 후](coupon-20261205/heartbeat-fix-r2/offline.json) · [재시작 후](coupon-20261205/heartbeat-fix-r2/recovered.json) · [시간순 응답](coupon-20261205/heartbeat-fix-r2/api.jsonl) · [검증 결과](coupon-20261205/heartbeat-fix-r2/result.json)

원본의 `a`·`b`는 각 Agent의 목록 응답, `detail`은 A의 상세 응답이다. `heartbeatDelaySeconds`는 마지막 신호 이후 지난 초다.

![수정 후 목록. Agent 2는 경과 62초로 OFFLINE, Agent 3은 경과 1초로 ONLINE이다.](../../output/playwright/agent-heartbeat-heartbeat-fix-r2-offline-list.png)

![수정 후 상세. 같은 Agent 2가 경과 64초로 OFFLINE이다. API 저장·목록 촬영·상세 촬영의 조회 시점이 달라 경과 시간도 다르다.](../../output/playwright/agent-heartbeat-heartbeat-fix-r2-offline-detail.png)

![재시작 후 목록. Agent 2가 새 heartbeat를 보내 ONLINE으로 돌아왔고 Agent 3도 ONLINE을 유지했다.](../../output/playwright/agent-heartbeat-heartbeat-fix-r2-recovered-list.png)

## 검증 범위와 재현 자료

- 잠금 진단: 같은 실행의 요청 연결 ID·차단 관계·해제 후 완료 확인. 게임 HTTP 요청의 종단 지연은 미측정.
- PITR: 플랫폼 백업과 별도 재생 코드로 사고 트랜잭션 제외 확인. 플랫폼 UI 단독 PITR은 미구현.
- 업무 정합성: 요청 기록·쿠폰 소유자가 올바르다는 가정에서 수령자 오류 검출. 기준 데이터의 동시 손상은 검증하지 않음.
- 규모 측정: MySQL 10만·100만 건 덤프와 작은 binlog 재생 구간. 운영 환경 성능 보장은 아님.
- Agent 격리: 같은 Mac에서 Agent 하나의 정지 영향 검사. 호스트·공통 네트워크 장애 격리는 미검증.

[증거 검증 코드](../../scripts/verify-coupon-evidence.py)는 연결 ID, Job·Task, 파일 체크섬, 복구 결과, 반복 측정, Agent 재시도, 문서 링크를 대조한다. [검증 결과](coupon-20261205/evidence-verification.json) · [컨테이너·소스 정보](coupon-20261205/final-environment.json)

```bash
python3 scripts/verify-coupon-evidence.py
```

기존 실험은 아래 자료로 구분한다. 본문의 콘솔 캡처는 실제 앱 화면이며, 아래 SQLite 결과표와 MySQL 로그 이미지는 원본 결과를 재구성한 자료다.

| 기존 실험 | 확인 범위 | 원본·이미지 |
|---|---|---|
| SQLite 10·10만·100만 건 | 수령자 오류 1건 탐지, 선택 교정 후 0건. MySQL 복원 성능과 무관. | [결과 JSON](coupon-preflight.json), [결과표](../images/coupon-reconciliation.jpg) |
| 독립 MySQL 10건 PITR | `mysql-bin.000003`의 `[1697, 2010)` 재생. 101 복구·102 제외, 원본 교정 후 102 보존. 본문의 Job 16 실행과 다른 실험. | [실행 로그](coupon-mysql-10.log), [로그 발췌](../images/coupon-mysql-10.jpg) |

위 MySQL 10건 실험의 덤프 복원·binlog 재생 합계 0.337초는 단일 측정값이다. 본문의 규모별 분리 측정값과 같은 지표로 비교하지 않는다. 실험에 사용한 덤프·binlog·SQL·원본 응답은 각 증거 폴더에 보존한다.
