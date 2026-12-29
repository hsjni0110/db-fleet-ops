# SQL Editor 사용하기

SQL Editor는 FleetOps에 등록된 관리형 MySQL에 SQL을 실행하는 화면이다. DB마다 별도 접속 정보를 입력할 필요가 없다. 왼쪽에서 DB를 선택하면 Agent가 해당 컨테이너 내부의 root 계정으로 연결한다. DB 비밀번호는 브라우저에 전달하지 않는다.

## 화면 열기

콘솔 왼쪽 메뉴의 **SQL Editor**를 선택한다. DB 상세 화면의 **SQL Editor** 링크를 누르면 해당 DB가 선택된다. 모의 테스트에서도 선택한 클러스터의 DB로 이동할 수 있다.

최초 접속에는 서버 `.env`의 `SQL_EDITOR_ACCESS_TOKEN`을 입력한다. 이는 DB 비밀번호가 아니라 SQL Editor 접근키다. 값이 없거나 32자 미만이면 서버가 접근을 차단한다. 접근키는 브라우저 저장소에 보관하지 않는다.

설정 변경 후에는 API 컨테이너에 환경변수를 반영한다.

```sh
docker compose up -d --no-deps db-fleetops-api
```

현재 구현은 로컬 운영자용 단일 접근키 방식이다. 사용자별 권한·SSO·사용자별 감사 이력을 제공하는 다중 사용자 인증 체계는 아니다.

## DB 선택부터 결과 확인까지

1. DB 이름을 검색하고 선택한다. 상단에서 DB 이름, Primary 여부, 실제 서버 UUID를 확인한다. 화면을 연 뒤 Primary가 변경되면 실행을 거절한다. **대상 새로고침**으로 새 인스턴스를 확인하고 SQL을 검토한 뒤 다시 실행한다.
2. 테이블 옆 **새로고침**을 누른다. 실제 MySQL의 테이블 목록을 조회한다.
3. 테이블 이름을 누르면 컬럼 구조를 조회한다. **SELECT** 버튼은 조회 SQL을 편집기에 작성하며 자동 실행하지 않는다.
4. SQL을 입력하고 **실행**을 누른다. 선택한 문자열이 있으면 그 영역만 실행한다. 단축키는 Cmd+Enter 또는 Ctrl+Enter다.
5. 결과에서 조회 데이터, 변경된 행 수, 소요 시간, 오류 코드를 확인한다. `NULL`과 빈 문자열은 다르게 표시하며 큰 정수와 소수는 문자열로 보존해 정밀도가 줄지 않는다.

첫 확인에는 다음 SQL을 실행한다.

```sql
SELECT DATABASE(), CURRENT_USER(), @@server_uuid;
```

결과의 DB 이름과 서버 UUID가 화면의 대상과 같아야 한다. `CURRENT_USER()`는 컨테이너 내부 root 연결을 보여준다.

## 모의 테스트에 필요한 TRIGGER 권한 추가

모의 테스트가 트리거 조회 권한 부족으로 차단되면, 대상 DB의 **서비스 계정**에 필요한 테이블 권한을 추가한다. SQL Editor에 접속하는 root와 서비스 계정은 서로 다르다.

다음 SQL의 DB·테이블·계정 이름을 실제 값으로 바꾸고 한 문장씩 실행한다.

```sql
SHOW GRANTS FOR '서비스계정'@'%';
```

```sql
GRANT TRIGGER ON `대상DB`.`대상테이블` TO '서비스계정'@'%';
```

다시 `SHOW GRANTS`를 실행해 권한을 확인하고, **모의 테스트 → 대상과 스키마 → 조회**를 다시 실행한다. 테이블에 실제 트리거가 있으면 현재 모의 테스트의 트리거 제한이 별도로 적용된다. TRIGGER 권한은 조회 전용 권한이 아니며 트리거 생성·삭제도 허용한다.

계정·권한 SQL은 현재 인스턴스에 적용하며 Binlog로 복제하지 않는다. Replica에 아직 없는 서비스 계정에 GRANT를 재생해 복제가 중단되는 것을 막기 위해서다. 일반 CREATE TABLE·INSERT·UPDATE·DELETE는 계속 복제된다.

SQL 실행 후 Agent는 서비스 계정의 실제 권한을 조회한다. 기본 DML 권한과 해당 DB의 테이블별 TRIGGER 권한은 저장되며, 원래 Primary가 종료되어도 승격 대상에 복원된다. 다른 역할·계정·비밀번호 변경까지 자동 복원하는 것은 아니다. 서비스 계정이 자동 복원 범위를 벗어난 권한을 가지면 결과에 표시하며 전환을 차단한다. 권한 목록이 변경되면 이전 목록을 사용하던 대기 중 전환 명령도 무효화한다.

## 실행 범위와 결과 미확정

- 실행마다 새 연결을 만들고 autocommit으로 단일 SQL을 실행한다. 다중 문장, DELIMITER, SET·USE·CALL, 여러 실행에 걸친 BEGIN/COMMIT 세션은 지원하지 않는다. 따옴표 내부 백슬래시는 거부하므로 인용 문자 자체는 두 번 작성한다.
- 실행은 최대 30초, SQL 입력은 64KiB, 결과는 최대 1,000행·1MiB로 제한한다. 결과 제한은 변경 SQL의 영향 행 수 제한이 아니다. UPDATE·DELETE의 범위는 운영자가 WHERE 조건으로 결정한다.
- 요청이 한 번 접수되면 Agent 재시작이나 응답 유실 때문에 자동 재실행하지 않는다. **결과 다시 확인**은 기존 실행 결과만 조회한다.
- **결과 미확정**은 실패와 다르다. SQL이 커밋됐지만 응답을 받지 못했을 수 있다. 데이터를 조회해 확인하기 전 같은 변경 SQL을 다시 실행하지 않는다.
- DB 세션 종료까지 확인할 수 없으면 관리 작업 예약을 유지한다. 이 상태는 다른 전환과 겹치지 않도록 차단하며 별도 운영 점검이 필요하다.
- 외부 등록 DB, Replica 직접 관리, 여러 DB 연결에 걸친 트랜잭션은 현재 대상에 포함하지 않는다.

## 코드 구조

```text
Vue SQL Editor
  → 접근키가 필요한 SQL Editor API
  → SqlExecution: 대상 고정, SQL·결과 암호화, CONFIGURE 예약
  → 호스트 Agent의 독립 SQL Monitor
  → 관리 컨테이너 신원 확인
  → 컨테이너 내부 SQL executor → MySQL
  → 결과 보고 → 예약 해제 → 화면 표시
```

| 위치 | 책임 |
| --- | --- |
| `db-fleetops-console/src/features/sql-editor/` | DB 선택, SQL 입력, 결과·실행 기록 |
| `src/main/java/com/dbfleetops/sqleditor/` | 접근 통제, 실행 상태, 대상·Agent 검증 |
| `agent-go/internal/infra/sqleditor/` | 한 번만 실행, 내부 root 연결, 결과 제한 |
| `agent-go/cmd/sql-editor-executor/` | 관리 컨테이너 내부에서 동작하는 실행 진입점 |
| `topology/domain/ServiceAccountPolicy.java` | 승격 후 복원할 서비스 권한 |
| `agent-go/internal/infra/replication/transition_accounts.go` | 전환 후보 권한 검증과 복원 |

화면 구성의 근거와 검토한 제품은 [ADR-0022](adr/0022-integrated-sql-editor.md)에 정리했다.

## 구현 검증에서 확인한 것

| 검증 | 확인한 의미 |
| --- | --- |
| SQL Editor API 테스트 | 접근키가 없으면 실행 불가, 다른 Agent가 결과를 보고할 수 없음, 같은 요청을 다른 SQL로 재사용할 수 없음 |
| 콘솔 테스트 | 선택 영역만 실행, 응답이 끊겨도 SQL을 다시 보내지 않음, 늦은 조회가 새 실행을 덮지 않음 |
| 격리 MySQL 실행 | NULL·빈 문자열·큰 정수·소수가 구분되며 GRANT 후 실제 권한이 조회됨 |
| 격리 Source–Replica 복제 | 서비스 계정이 없는 Replica에서도 권한 변경 때문에 applier가 멈추지 않으며 업무 테이블 생성·INSERT는 계속 복제됨 |
| 원본 없는 권한 복원 | 원본에 접속하지 않고 저장한 테이블별 TRIGGER 권한으로 승격 계정을 복원할 수 있음 |
| timeout | 연결을 종료했는지와 SQL이 커밋됐는지를 구분하여, 종료만 확인한 실행을 성공으로 표시하지 않음 |

검증용 GRANT·DML·DDL은 별도로 만든 MySQL fixture에서만 실행했다. 현재 사용자 DB의 업무 데이터와 권한을 검증 목적으로 변경하지 않는다.

```sh
./gradlew test --tests 'com.dbfleetops.sqleditor.*'
(cd db-fleetops-console && node --test tests/sql-editor.test.mjs)
(cd agent-go && go test ./internal/infra/sqleditor ./internal/infra/replication ./internal/infra/mysql)
```

Docker fixture 테스트는 `SQL_EDITOR_DOCKER=true`와 `SQL_EDITOR_HELPER_DIRECTORY`에 빌드된 Linux helper 경로를 지정해야 실행된다. 기본 Go 테스트만으로 Docker 통합 검증까지 수행한 것으로 보지 않는다.

로컬 실제 환경에서는 SQL Editor API를 통해 현재 Primary의 DB명·접속 계정·UUID와 테이블 목록을 조회했다. 화면 대상 UUID와 일치하고 NULL·빈 문자열·큰 정수가 구분되는 것을 확인했다. 잘못된 UUID 요청은 실행 이력을 만들기 전에 거절됐다. 브라우저 자동 제어 연결은 사용할 수 없어 실제 화면 클릭 검증은 수행하지 못했다.

## DB·테이블 탐색

왼쪽 DB 행을 누르면 해당 DB를 선택하고 테이블을 조회한다. 테이블 행을 펼치면 컬럼과 타입을 확인할 수 있다. 테이블 옆 `SQL` 버튼은 해당 테이블의 `SELECT … LIMIT 100`을 편집기에 넣으며 자동 실행하지 않는다. 실제 실행은 `실행` 또는 `⌘/Ctrl + Enter`로 한다. 실행 중에는 대상 전환을 막고, 응답이 유실돼도 SQL을 자동 재실행하지 않는다.

DB·테이블·컬럼을 계층으로 선택하는 방식은 [DBeaver Database Navigator](https://dbeaver.com/docs/dbeaver/Database-Navigator/)를 참고했다. 연결 바에는 DB 이름·역할·실행 계정만 표시하며 반복되는 UUID와 안내 문장은 제거했다. 화면에서 실행 제약 설명을 제거해도 서버의 단일 SQL·Autocommit·타임아웃·결과 크기 제한은 그대로 적용된다.
