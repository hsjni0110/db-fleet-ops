# 통합 SQL Editor 구현 계획

> 기능 개발 당시의 계획이다. 현재 동작과 검증 범위는 [HA/DR 실험 기록](../../ha/experiments.md)과 해당 ADR에서 확인한다.

Spec: `docs/adr/0022-integrated-sql-editor.md`

## Global Constraints

- 기존 브랜치와 미커밋 작업을 보존한다. 별도 worktree, 자동 커밋·push를 하지 않는다.
- 주석과 외부 인터페이스 설명은 한글로 작성한다. 기존 라이브러리를 재사용한다.
- 사용자 업무 DB에 검증용 GRANT·DML·DDL을 실행하지 않는다. 격리 fixture만 변경한다.
- 관리형 DB 내부 root 연결을 사용한다. SQL·비밀번호를 로그나 Job 요약에 노출하지 않는다.
- SQL Editor API는 `X-SQL-Editor-Key`와 서버 환경변수 `SQL_EDITOR_ACCESS_TOKEN`으로 보호한다. 미설정 시 차단한다.
- 실행당 단일 SQL·새 연결·autocommit, SQL 64KiB, 최대 30초, 결과 1000행·1MiB. NULL과 문자열 값을 구분하고 숫자 정밀도를 보존한다.
- 실행 ID는 UUID이며 Agent는 실행 전 영속 marker를 기록한다. 응답 유실·재시작 후 자동 재실행하지 않는다.
- 관리형 현재 인스턴스만 지원한다. 서버가 대상 runtimeId·serverUuid·hostId·instanceId를 고정하고 Agent가 소유권과 UUID를 확인한다.

## 공통 계약

외부 `/api/sql-editor`: GET `/targets`, POST `/executions`, GET `/executions/{id}`.
Target: `{databaseId,name,databaseName,instanceId,hostId,serverUuid,role,serviceUsername}`.
POST: `{requestId,databaseId,sql,expectedInstanceId,expectedServerUuid}`. View: `{id,databaseId,instanceId,serverUuid,state,createdAt,deadline,runtimeStopped,result}`.
내부 POST `/internal/v1/agents/{agentId}/sql-editor/commands` 본문 `{agentToken}`.
Command: `{id,hostId,instanceId,runtimeId,serverUuid,databaseName,serviceUsername,sql,deadline,lastSequence}`.
내부 POST `/internal/v1/agents/{agentId}/sql-editor/{id}/reports`: `{agentToken,sequence,state,runtimeStopped,result}`.
State: QUEUED, RUNNING, SUCCEEDED, FAILED, REQUIRES_INSPECTION.
Result: `{columns:[{name,type}],rows:[[string|null]],affectedRows:string|null,lastInsertId:string|null,elapsedMillis:number,truncated:boolean,errorCode:string,errorMessage:string,executionStarted:boolean,serviceGrants:[string],haCompatible:boolean}`.
SQL 오류 메시지는 SQL이나 비밀번호를 포함할 수 있으므로 보호된 결과에만 저장하며 일반 로그·Job 요약에는 기록하지 않는다.

### Task 1: Agent SQL 실행과 HA 권한 보존

근거: 실제 DB에 연결하고 중복 변경을 막는 실행 계층이 있어야 화면의 실행 결과를 신뢰할 수 있다.

`agent-go/internal/infra/sqleditor`에 독립 monitor, executor, 단일 SQL 검증, 결과 제한을 구현한다. 기존 HTTP client와 main에 연결한다. 컨테이너 내부 root 파일을 사용하는 작은 Go executor를 추가해 mysql driver로 결과 컬럼과 값을 얻는다. Dockerfile에서 amd64·arm64 정적 helper를 빌드하고 대상 아키텍처에 맞게 복사한다. 실행 전 immutable Docker ID와 host/instance label 및 DB UUID를 검사한다. SQL은 stdin JSON으로만 전달한다. helper 자체 timeout과 연결 종료를 구현하고 종료 불확실 시 REQUIRES_INSPECTION을 보고한다. 재시작 marker가 있으면 SQL을 재실행하지 않는다. SQL 원문·결과는 영속 Agent marker에 평문 저장하지 않는다(terminal 결과는 메모리 재보고, 재시작 시 UNKNOWN 처리 가능).

서비스 계정 기본 DML에 해당 스키마의 table-level TRIGGER를 추가한 형태만 HA 호환으로 인정한다. `transitionRequest.serviceGrants`로 저장된 권한을 받아 source 검증과 target 계정 복원에 사용한다. 기존 과도한 권한 거부 테스트는 유지한다. 결과의 serviceGrants는 실제 SHOW GRANTS다. SQL 성공과 HA 호환 여부를 구분한다.

검증: 단일 SQL lexer, NULL·대용량·정밀도, 실행 timeout, marker 재시작 재실행 금지, ownership/UUID 거부, 권한 정책 테스트. 격리 MySQL SELECT/GRANT와 권한 복원 테스트.

### Task 2: API와 실행 상태 관리

근거: 대상 변경과 HA 전환을 직렬화하고 민감한 실행 결과에 대한 접근을 통제해야 한다.

`sqleditor` 모듈에 실행 엔티티·대상 조회·실행 서비스·Agent 인증 API·접근키 검증을 구현한다. CredentialCipher로 SQL과 결과를 암호화 저장한다. 대상은 AVAILABLE InstanceDeployment와 현재 ManagedDatabase 연결로 확인한다. 클러스터→호스트 잠금 후 CONFIGURE 예약으로 전환과 충돌을 막는다. 종료 확인 때만 예약 해제한다. 같은 requestId의 다른 SQL은 거부한다. 인증 Agent에게만 명령을 제공하고 보고 sequence를 확인한다. SQL 실행은 비재시도 경로다.

`topology`에 논리 DB 기준 ServiceAccountPolicy를 저장하고 HA taskParameters에 desired grants를 전달한다. SQL 성공·호환성 확인된 snapshot만 변경한다. 오래된 보고가 현재 정책을 덮어쓰지 않게 한다.

검증: 인증 누락·불일치, 타 Agent 보고, 중복 ID, 전환 충돌, drift, 결과 암호화, 종료 미확인 예약 유지 테스트.

### Task 3: SQL Editor 화면

근거: 운영자가 접속 정보를 다시 입력하지 않고 대상과 실행 결과를 한 화면에서 확인해야 한다.

기존 Vue 구성과 스타일로 SQL Editor 메뉴를 추가한다. 접근키는 메모리에만 보관한다. 대상 검색·선택, 현재 DB/역할/root 표시, 테이블·컬럼 탐색, SQL 입력·선택 실행·Cmd/Ctrl+Enter, 결과 그리드와 출력/이력을 제공한다. 메타데이터도 같은 실행 API로 실제 조회한다. 선택 바뀌면 이전 결과를 분리하며 실행 중 대상/SQL 스냅샷을 표시한다. 사용자 클릭 없이 DML·GRANT를 실행하지 않는다. DB 상세·모의 테스트에서 databaseId로 이동한다. 처음에는 textarea를 사용하여 새 에디터 라이브러리를 추가하지 않는다.

검증: 대상 유지, 선택 영역 실행, 진행 중 중복 실행 방지, NULL·행 제한·오류·UNKNOWN 표시, SQL/키 localStorage 미저장, 기존 콘솔 tests/build.

### Task 4: 통합 검증과 운영 문서

근거: API·Agent·DB·화면이 실제로 연결되어야 사용자가 기능을 검증할 수 있다.

격리 fixture에서 SELECT→GRANT→SHOW GRANTS→권한 복원 흐름을 확인한다. Go/Java/UI 검증 후 현재 API·Agent만 배포한다. 실제 사용자 DB는 SELECT만 사용한다. 문서에는 실행 방법, 접근키 설정, 단일 SQL 제한, HA 호환 범위와 결과 미확정 처리법을 기록한다. 가능한 경우 실제 브라우저 화면으로 확인하고 불가 시 제한을 명시한다.
