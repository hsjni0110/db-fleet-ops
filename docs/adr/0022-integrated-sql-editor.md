# ADR-0022. 등록된 DB에 연결되는 SQL Editor

**상태:** 채택 — 관리형 DB 내부 root 접속 · **날짜:** 2026-12-26

## 목적

운영자가 DB를 추가할 때마다 별도 클라이언트의 접속 정보를 다시 구성하지 않고 FleetOps 안에서 대상 DB를 선택해 SQL을 실행한다. SELECT뿐 아니라 GRANT와 DDL·DML을 직접 실행하고 결과와 오류를 확인할 수 있어야 한다. 실제 SQL 실행은 운영자가 실행 버튼을 눌렀을 때만 수행한다.

## 레퍼런스와 반영 범위

| 레퍼런스 | 확인한 사용 방식 | FleetOps 반영 |
| --- | --- | --- |
| [DBeaver SQL Editor](https://dbeaver.com/docs/dbeaver/SQL-Editor/) | SQL을 유지하며 접속 대상·스키마 변경 | 상단 대상·DB 선택, 입력한 SQL 유지 |
| [CloudBeaver SQL Editor](https://dbeaver.com/docs/cloudbeaver/SQL-Editor/) | 웹에서 연결 선택, SQL 작성, 결과 탭 확인 | 별도 앱 설치 없이 콘솔 내 SQL Editor |
| [DataGrip Query Consoles](https://www.jetbrains.com/help/datagrip/query-consoles.html) | 콘솔과 데이터 소스 연결, 결과와 출력 분리 | 실행 대상 고정, SELECT 결과와 변경 결과 구분 |
| [MySQL Workbench SQL Query Tab](https://dev.mysql.com/doc/workbench/en/wb-sql-editor-query-panel.html) | 스키마 탐색기·입력창·결과 그리드 | 왼쪽 DB·테이블 탐색기, 중앙 SQL, 하단 결과 |
| [pgAdmin Query Tool](https://www.pgadmin.org/docs/pgadmin4/latest/query_tool.html) | 객체 탐색기에서 편집기 진입, 실행 기록·오류 확인 | DB 상세·모의 테스트에서 대상이 선택된 편집기로 이동 |

CloudBeaver 자체를 추가 배포하는 대안은 별도 로그인·접속 정보·수명주기를 관리해야 한다. 현재 등록 자원과 Agent를 재사용하는 내장 Editor를 우선한다. 참조 제품의 전체 기능을 복제하지 않는다.

## 화면과 최초 실행 계약

- 왼쪽 메뉴에 SQL Editor를 추가한다. DB 상세·클러스터·모의 테스트에서도 해당 대상을 선택한 상태로 진입한다.
- 등록 DB를 이름·환경으로 검색한다. 실행 전 실제 인스턴스·역할·DB·사용 계정을 항상 표시한다. 선택 변경으로 이전 결과를 새 DB의 결과처럼 보여주지 않는다.
- 테이블·컬럼을 실제 메타데이터에서 읽는다. 테이블 선택 시 이름을 편집기에 넣거나 SELECT 문을 작성할 수 있으나 자동 실행하지 않는다.
- SQL 입력, 선택 영역 실행, 실행 단축키, 결과 그리드, 영향 행 수·실행 시간·SQL 오류 코드와 실행 기록을 제공한다.
- 최초 버전은 실행마다 새 연결을 사용하는 단일 SQL·autocommit 방식이다. 다중 문장 스크립트와 여러 요청에 걸친 BEGIN/COMMIT 세션은 포함하지 않는다. 이 제한을 화면에서 명시한다.
- SQL 길이·실행 시간·반환 행 수·반환 바이트 수에 상한을 두고 잘린 결과를 표시한다. 결과 제한은 전체 테이블을 읽어도 된다는 실행 비용 보장이 아니다.
- 요청 ID는 실행 내용을 고정한다. 응답 유실·Agent 재시작으로 변경 SQL을 자동 재실행하지 않으며, 결과 미확정은 실패나 성공으로 추정하지 않는다.
- SQL 원문에 비밀번호가 들어갈 수 있으므로 애플리케이션 로그·Job 요약에 원문을 남기지 않는다. 접속 비밀번호는 브라우저에 전달하지 않는다.

## 실행 구조

Vue SQL Editor → SQL 실행 API → 대상 호스트 Agent → MySQL → 결과 API → 결과 그리드.

백업 Task 완료를 기다리는 순차 실행 큐에 편집기를 붙이지 않는다. 별도 제한된 SQL 실행 경로를 사용한다. 대상은 서버가 등록 자원에서 결정하며 브라우저가 임의 host·port·Docker 명령을 전달하지 않는다. 실행 요청의 expectedInstanceId·expectedServerUuid를 화면에서 확인한 대상으로 고정하고 서버의 현재 대상과 다르면 거절한다. 연결 소유권·인스턴스 신원·전환 중 상태를 실행 직전에 재확인한다.

## 관리 계정 결정

현재 내부 `fleetops_admin`에는 GRANT OPTION이 없으므로 해당 계정으로 연결하는 것만으로 GRANT 요구를 충족하지 못한다.

관리형 DB는 Agent의 기존 컨테이너 내부 root 접속을 사용한다. 운영자가 이 방식을 승인했다. DB별 DBA 계정을 추가 등록하는 대안은 최초 범위에서 제외한다. 외부 등록 DB는 이 실행 경로의 대상에 포함하지 않는다.

SQL Editor API는 `X-SQL-Editor-Key`와 서버의 `SQL_EDITOR_ACCESS_TOKEN`으로 인증한다. 접근키가 미설정이거나 32자 미만이면 차단한다. 키는 브라우저 메모리에만 보관한다. CORS는 인증을 대신하지 않는다. SQL과 결과는 기존 CredentialCipher로 암호화해 저장하고 HTTP 응답은 `Cache-Control: no-store`를 적용한다.

Agent는 대상 컨테이너의 불변 ID·관리 label과 MySQL server UUID를 확인한다. 아키텍처에 맞는 정적 SQL executor를 대상 컨테이너에 잠시 복사하고 stdin JSON으로 실행한다. executor가 내부 root 파일을 읽으므로 비밀번호를 호스트 API나 브라우저로 가져오지 않는다. 사용 후 실행 파일을 제거한다. MySQL driver를 사용해 컬럼 메타데이터·NULL·문자열 정밀도를 보존하며, native CLI 출력 파싱은 사용하지 않는다.

실행마다 새 연결·autocommit을 사용한다. SET·USE·트랜잭션 세션·CALL·DELIMITER는 첫 버전에서 거부한다. 복합 trigger 본문과 따옴표 내부 백슬래시도 지원하지 않는다. 결과를 받지 못한 변경 SQL은 자동 재실행하지 않는다.

## HA 연동에서 반드시 해결할 사항

현재 `transition_accounts.go`는 서비스 계정의 권한이 초기 DML 네 가지와 정확히 같은지 검사한다. 따라서 SQL Editor에서 TRIGGER를 추가한 뒤 기존 검증을 그대로 두면 HA 전환이 막힐 수 있다. 기존 안내의 GRANT SQL만으로 전체 운영 흐름이 해결되는 것은 아니다.

SQL 실행 성공과 HA 관리 가능 상태를 별개로 검증한다. 이번 요구에 해당하는 관리형 서비스 계정의 대상 테이블 TRIGGER 권한은 승격 후에도 보존·재현할 수 있어야 하며, 원본 장애로 조회할 수 없는 경우를 포함해야 한다. 이 연동은 SQL Editor의 수용 기준에 포함한다. 임의 계정·역할·비밀번호 변경까지 모두 자동 재현할 수 있다고 주장하거나 기존 HA 검증을 통째로 제거하지 않는다.

Replica seed에는 읽기 계정만 생성되고 서비스 계정은 승격 시 생성된다. 따라서 계정·권한 SQL을 Binlog로 전파하면 존재하지 않는 사용자에 대한 GRANT 때문에 복제가 중단될 수 있다. GRANT·REVOKE와 USER/ROLE 관리 명령은 현재 인스턴스에서 `sql_log_bin=0`으로 실행하고, 지원하는 서비스 권한은 플랫폼 정책으로 보존·복원한다. 일반 업무 DDL·DML은 새 연결의 `sql_log_bin=1`을 유지한다. 이 구분은 SQL Editor와 HA가 함께 참조하는 MySQL 권한 정책 코드로 관리한다.

## 성공 기준

1. DB 상세에서 SQL Editor를 열면 대상이 미리 선택되고 이름·역할·접속 계정을 확인할 수 있다.
2. SELECT 결과가 실제 DB와 일치하며 숫자 정밀도·NULL·결과 제한을 구분한다.
3. 격리된 테스트 DB에서 운영자 관리 SQL로 GRANT를 실행한 뒤 SHOW GRANTS와 모의 테스트의 스키마 재조회로 권한 반영을 확인한다.
4. 해당 권한을 가진 서비스 계정이 승격 후에도 동일한 작업을 수행할 수 있음을 격리 HA 테스트로 확인한다.
5. 다른 Agent의 실행·보고를 거부하고 중복 요청·응답 유실·전환 중 대상 변경 때문에 SQL이 다른 인스턴스에서 재실행되지 않는다.
6. 사용자 업무 DB에는 구현 검증용 GRANT·INSERT·DDL을 자동 실행하지 않는다. 실제 변경은 사용자가 Editor에서 실행한다.
