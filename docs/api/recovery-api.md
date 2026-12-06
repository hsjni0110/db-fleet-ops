# MySQL 복구 워크플로

진입점은 **운영 작업 → 복구**이며 **복구 계획 → 복구 실행 → 검증 결과**로 진행한다. 검증 메뉴는 **복구 검증 / 백업 검증**으로 구분한다.

## 실행 구조

관제 서버가 검증을 통과한 백업 Job·Task와 테이블 검사 결과를 선택한다. Worker가 복구 Task를 배정하고 Go Agent가 백업 파일 검사, 원본 binlog 수집, 계획 분석, 격리 인스턴스 복원, binlog 재생, 해당 인스턴스 검증을 수행한다. 기존 Task 인증·lease·실행 번호·중복 보고 방어를 사용한다.

- 특정 DB명·테이블명·요청 ID·과거 백업 파일 경로를 코드에 고정하지 않는다.
- 백업 Task의 host·port·schema·Agent 및 백업 당시 server_uuid를 현재 원본과 대조한다.
- 백업의 SHA-256과 binlog 좌표를 기준으로 필요한 로그 파일을 수집한다. 현재 파일은 수집 시점의 이벤트 경계까지만 보관한다.
- 검증된 백업의 테이블 행 수에 재생 대상 ROW 이벤트의 INSERT·DELETE 증감을 반영하여 기대값을 계산한다.
- 기존 백업 검증 프로파일의 규칙과 DB별 등록한 복구 검증 규칙을 계획에 저장한다. 복구 검증 규칙 등록은 백업 검증 설정을 변경하지 않는다.
- 로그 누락·불완전 트랜잭션·DDL·STATEMENT 이벤트·여러 스키마의 트랜잭션은 자동 실행을 차단한다. 제외 거래 이후의 변경은 업무 의존성 확인이 필요하므로 차단한다.
- 현재 자동 복구는 MySQL 8.0 논리 백업과 ROW binlog에 한정한다. 다른 DBMS는 별도 백업·로그 어댑터가 필요하다.

검증은 복구 인스턴스에서 테이블 무결성, 계획 기대 행 수, 설정된 업무 규칙을 검사한다. 전체 테이블 데이터를 해시해 이후 승인 시 변경 여부를 확인한다. **행 수와 테이블 무결성 통과는 업무 데이터의 의미적 정합성 보장이 아니다.** 업무 규칙이 없으면 서비스 전환 승인을 차단한다.

운영 DB 보정은 업무별 수정 정책이 필요하므로 현재 선택 불가다. 실제 서비스 라우팅도 미연동이며 `/switch`는 요청을 거부한다. 확인하지 않은 운영 반영을 완료 상태로 표시하지 않는다.

## 배포

기본 `docker-compose.yml`의 API·Worker·Agent를 함께 갱신한다. Agent에는 mysql·mysqldump·mysqlbinlog·Docker CLI 및 Docker daemon 접근이 필요하다. API·Worker에는 Docker 접근이 필요 없다.

- `BACKUP_CAPTURE_BINLOG_POSITION=true`: 백업에 binlog 좌표와 원본 UUID 기록. 원본 계정의 백업·binlog 수집 권한 필요.
- `BACKUP_DIRECTORY`: 기존 백업 저장 경로. 수집한 복구 로그·불변 manifest는 하위 `recovery/`에 보관한다. catalog 조회용 임시 파일은 제거한다.
- DB에 ONLINE Agent와 접속 인증 정보 지정. 복구 가능한 백업은 해당 Agent에서 생성·검증한 것만 선택한다.
- 기존 메타데이터 업그레이드: [MySQL](../../infra/migrations/20261206-recovery-agent-mysql.sql), [H2](../../infra/migrations/20261206-recovery-agent-h2.sql). 기존 Job·Task·등록 데이터를 보존한다.
- 복구 인스턴스는 별도 Docker 컨테이너·데이터 볼륨, `--network none`, 재생 후 `super_read_only=ON` 상태다. 원본 데이터 볼륨을 덮어쓰지 않는다.
- 복원·재생 Task는 첫 lease 만료 시 시간 초과로 종료한다. 재시도는 신규 후보·Job을 생성한다. Agent도 실행 번호가 2 이상인 복원·재생을 거부한다.
- 서버 재시작 후 DB에 저장된 Job·Task를 계속 추적한다. 메모리 실행 스레드나 Python 복구 프로세스는 없다.

## API

기준 경로: `/api/v1/database-instances/{databaseId}/recoveries`

| 요청 | 결과 |
|---|---|
| POST `/catalog` | 백업·binlog 분석 준비 요청 |
| POST `/preview` | `purpose`, `incidentAt`, `excludedTransactions` 기반 준비 요청 |
| GET `/preparations/{id}` | 준비 상태, 완료 `result`, 실패 `message` |
| POST `/` | 동일 입력·`approvalToken`으로 불변 계획 저장 |
| GET `/`, `/{id}` | 복구 이력·상태·검증 결과 |
| POST `/{id}/execute` | 복원 → 재생 → 검증 |
| POST `/{id}/retry` | 신규 인스턴스 재복구 |
| POST `/{id}/reverify` | 검사 실행 오류 재검증 |
| POST `/{id}/approve` | 현재 후보·근거 재검증 후 승인 |
| POST `/{id}/switch` | 미검증·미승인·서비스 라우팅 미연동 요청 거부 |

준비 요청은 `preparationId`와 `PENDING`을 반환한다. 콘솔은 같은 요청을 조회하며 화면 단계를 추가하지 않는다. 현재 DB 매핑·백업·로그·후보가 변경되면 이전 계획 또는 승인을 무효화한다.

## 복구 검증 규칙 등록

복구 계획의 **검증 규칙 관리**에서 이름과 SQL을 등록한다. DB별로 저장하며 다음 계획부터 자동 적용한다. 현재 계획의 규칙을 수정하거나 삭제하면 계획을 다시 생성해야 한다. 이전 검증 결과는 규칙 변경 후 승인에 사용할 수 없다.

- `GET /api/v1/database-instances/{databaseId}/recovery-rules`: 등록 규칙 목록
- `PUT /api/v1/database-instances/{databaseId}/recovery-rules`: 목록 전체 저장. 항목은 `id`(신규 생략), `name`, `query`.
- SQL은 `SELECT COUNT(*) FROM ... WHERE ...` 형식의 단일 쿼리. 위반 건수 0이면 통과, 양수이면 데이터 불일치. 한 행 한 컬럼의 0 이상 정수 반환 필수.
- 최대 20개, 이름 120자, SQL 8,000자. 주석, 세미콜론, 파일 접근 및 잠금 함수 제한.
- 원본 DB에서는 실행하지 않는다. 복구 DB에 SELECT 권한만 부여한 계정으로 읽기 전용 트랜잭션에서 실행한다. 규칙별 기본 제한 시간 5초.
- SQL 실행 실패와 위반 건수 발생은 별도로 표시한다. 실행 실패 시 나머지 검사 결과도 보존한다.
- 메타데이터 수동 업그레이드: [규칙 테이블](../../infra/migrations/20261206-recovery-rules.sql). 기본 Compose는 Hibernate 스키마 갱신 사용.

```json
[{"name":"음수 주문 금액","query":"SELECT COUNT(*) FROM orders WHERE amount < 0"}]
```

## 확인 근거

실제 기본 배포의 화면별 절차와 확인 범위는 [운영 DB 복구 워크플로](../experiments/coupon-recovery.md)를 기준으로 한다. 테스트는 `./gradlew test`, `cd agent-go && go test ./...`, `npm run build --prefix db-fleetops-console`로 실행한다.
