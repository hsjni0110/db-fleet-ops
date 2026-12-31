# Schema-based Workload Testing Implementation Plan

> 기능 개발 당시의 계획이다. 현재 동작과 검증 범위는 [HA/DR 실험 기록](../../ha/experiments.md)과 해당 ADR에서 확인한다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 실제 테이블의 스키마를 확인하고 생성 규칙 기반 INSERT 부하를 콘솔에서 실행·중지·관측한다.
**Architecture:** Spring은 실행 명세·Job·자원 예약·보고 순서를 관리한다. Agent의 독립 루프가 별도 Docker Runner를 관리하며 Runner가 스키마 조회·미리보기·실제 트랜잭션을 실행한다. 기존 GTID 관측과 HA 제어는 독립적으로 유지한다.
**Tech Stack:** Java/Spring/JPA, Go/MySQL/Docker, Vue/TypeScript.
**Spec:** docs/adr/0021-schema-based-workload-testing.md

## Global Constraints

- 실제 테이블 INSERT만 지원하고 UPDATE/DELETE/자유 SQL/자동 정리는 제공하지 않는다.
- 동시 연결 1~32, 목표 TPS 1~5,000, 실행 시간 1~300초, 트랜잭션당 1~100행. 기본 4/100/30/1.
- 준비된 SQL·식별자 인용·스키마 fingerprint 재검증·InnoDB만 사용. 권한을 자동 확장하지 않는다.
- 기존 서비스 계정으로 클러스터 쓰기 엔드포인트만 이용한다.
- COMMIT 응답 유실은 UNKNOWN이며 자동 재실행하지 않는다. Runner 재시작도 자동 재실행하지 않는다.
- 생성·실행 프로세스는 별도 Docker 자원 예약을 요구하고 상한 없는 실행을 허용하지 않는다.
- 주석은 필요한 공개 인터페이스에 한글로 작성한다. 기존 미커밋 HA/GTID 변경을 보존하고 현재 작업 브랜치에서 진행한다.

## Review Focus

- DDL 변경 및 생성 컬럼/복합 FK/UNIQUE에서 미리보기와 실제 입력이 일치해야 한다: Task 1 schema/generator tests.
- 중복 명령·종료 응답 유실로 같은 부하를 두 번 실행하지 않아야 한다: Task 1 Docker identity/recovery tests, Task 2 idempotency tests.
- 높은 TPS에서 무제한 메모리 큐나 무제한 결과 파일을 만들지 않아야 한다: Task 1 bounded scheduling/report tests.
- 다른 Agent나 클러스터가 실행·결과를 가로채지 못해야 한다: Task 2 auth/ownership/version tests.
- 화면의 이전 요청 응답이 새 대상의 미리보기나 실행으로 연결되지 않아야 한다: Task 3 UI state tests.

## Shared contract

API base `/api/workloads`. `GET /` 최근 목록, `GET /{id}` 상태. `POST /inspect`와 `POST /preview`는 `{requestId,clusterId,spec}`을 받아 비동기 작업을 만든다. `POST /start`는 `{requestId,previewId}`로 완료된 미리보기를 고정하여 실행한다. `POST /{id}/stop`은 새 요청 생성을 중지한다. 모든 응답은 View `{id,clusterId,jobId,kind,state,createdAt,updatedAt,deadline,stopRequested,runtimeStopped,reason,spec,result}`.

Agent `POST /internal/v1/agents/{agentId}/workloads/commands` body `{agentToken}` → Command[]; `POST /internal/v1/agents/{agentId}/workloads/{id}/reports` body `{agentToken,sequence,state,result,reason,runtimeStopped}`. Command `{id,clusterId,hostId,kind,state,lastSequence,spec,endpoint:{host,port,username,password},deadline,stopRequested,cpu,memoryBytes,storageBytes}`. 종류 `INSPECT/PREVIEW/RUN`. 상태 `QUEUED/RUNNING/SUCCEEDED/STOPPED/FAILED/REQUIRES_INSPECTION`. result는 JSON이며 인증정보를 포함하지 않는다. 보고 sequence는 실행별 단조 증가 값. 재시작해도 기존 sequence보다 큰 값만 보고한다.

Spec `{databaseName,tableName,fingerprint,rules,foreignKeyRules,options}`. Rule `{column,kind,value,start,step,min,max,values,template,nullPercent}` 문자열 숫자는 정밀도 보존. kinds `DEFAULT/CONSTANT/SEQUENCE/INTEGER/DECIMAL/CHOICE/TEMPLATE/UUID/DATE/NULL`. foreignKeyRules `[{constraint,tuples:string[][]}]`. options `{concurrency,tps,durationSeconds,rowsPerTransaction,seed}`. 모든 속성 선택 여부는 실행 종류·생성 규칙별 검증.

INSPECT result `{databases:string[],tables:[{name,engine}],schema?:Schema}`. Schema `{databaseName,tableName,engine,fingerprint,columns:[{name,dataType,columnType,nullable,defaultValue,extra,maxLength,precision,scale}],indexes:[{name,unique,columns}],foreignKeys:[{name,columns,referencedSchema,referencedTable,referencedColumns}],checks:[{name,clause}],triggers:[{name,event,statement}],blockedReasons:string[]}`.
PREVIEW result `{schema,sql,rows:Record<string,unknown>[],estimatedTransactions,estimatedRows,blockedReasons}`. RUN result `{attempted,committed,failed,unknown,notStarted,insertedRows,elapsedSeconds,actualTps,p50Millis,p95Millis,p99Millis,errors:Record<string,number>,complete:boolean}`。 미기록 지표는 성공 0으로 단정하지 않는다.

## Task 1: Go Runner와 Agent 실행 루프

**Files:** Create `agent-go/internal/infra/workload/{types,schema,generator,runner,docker,monitor}.go` 및 대응 tests, `agent-go/internal/infra/http/workload.go`. Modify `agent-go/cmd/db-fleet-agent/main.go` (runner subcommand 및 독립 monitor 연결).
**Interfaces:** 위 Command/Spec/Report 계약. Runner `RunFile(ctx,path) error`; Agent Monitor가 기존 client의 WorkloadCommands/ReportWorkload를 사용한다. Docker 동일 Agent 이미지의 `workload-runner /workload/request.json` 실행. 소유권 라벨·deadline·restart=no·read-only root·CPU/메모리 제한·제한된 결과 저장 공간을 적용한다.
- [x] Step 1: 생성 범위/DECIMAL/길이/seed/복합 FK, metadata 식별자, schema drift, COMMIT unknown, 큐 포화/stop 회귀 테스트 작성. 발견한 결함은 수정 전 실패와 수정 후 성공을 확인.
- [x] Step 2: Schema와 generator를 구현하여 미리보기 10행을 생성하고 INSERT 인자를 바인딩한다. 트리거의 원자성을 확인할 수 없으면 차단한다.
- [x] Step 3: deadline과 제한 큐를 가진 runner 구현. SQL timeout, 오류 코드 분류, 지연 분포, 원자적인 result checkpoint 구현.
- [x] Step 4: Agent 전용 loop, Docker idempotency·소유권·결과 복구·중지·자원 제한 구현. 미확정 결과에 대한 재실행 금지.
- [x] Step 5: `GOCACHE=/tmp/fleetops-go-cache go test ./...`, 필요한 Docker 격리 테스트로 실제 INSERT/취소/결과 검증.

## Task 2: Spring 실행·미리보기·자원 예약 API

**Files:** Create `src/main/java/com/dbfleetops/workload/{domain,application,adapter}/...`, tests under `src/test/java/com/dbfleetops/workload`, `docs/migrations/010-workload-runs.sql`. Modify JobType/Job expiry integration narrowly.
**Interfaces:** Shared REST/Agent 계약. 기존 CredentialCipher/ManagedHost/OperationReservation/OperationJob 사용. Runner 예약 기본 CPU 0.5, RAM 256MiB, storage 64MiB; 예산 미설정 또는 초과 차단. 클러스터당 활성 작업 하나. READ-only inspect/preview도 Runner 자원을 예약한다.
- [x] Step 1: 타 클러스터/Agent 접근 거부, 예산 부족, 중복 start, 완료되지 않은 preview, 구버전 보고, deadline 만료 테스트 작성 후 실패 확인.
- [x] Step 2: WorkloadRun 상태 모델·spec JSON·report sequence·runtimeStopped와 Job 동기화 구현. 실행 Job은 자동 재시도하지 않는다.
- [x] Step 3: 클러스터·호스트 잠금 순서 고정, 예산 합계 확인 후 예약; 실제 종료 확인 전 예약 유지. 중지·미확정 명령은 Agent에 재실행이 아닌 조회/중지로 전달.
- [x] Step 4: schema/preview/run REST와 Agent 인증·호스트 바인딩 계약 구현. 서비스 계정은 응답 View·로그에서 제외.
- [x] Step 5: `./gradlew test bootJar` 및 API 계약 수용 테스트.

## Task 3: 모의 테스트 콘솔

**Files:** Create `db-fleetops-console/src/features/workload/{api,types,workloadForm}.ts`, components and `WorkloadPage.vue`; modify router, AppSidebar. Tests under console/tests.
**Interfaces:** Shared REST 계약을 사용하고 종류별 비동기 결과를 poll한다. 선택한 cluster/database/table에 묶인 preview만 start 가능.
- [x] Step 1: 대상 변경 시 이전 preview 폐기, generated/auto column 제외, 숫자 정밀도, 실패·미확정 표시 테스트 작성.
- [x] Step 2: 실제 DB·테이블·스키마 조회, 타입별 생성 규칙 편집과 FK tuple 입력, options 작성.
- [x] Step 3: SQL·10행 미리보기·실제 대상 확인, 실행·중지·결과 지표·작업/클러스터 링크 연결. 왼쪽 메뉴 `모의 테스트` 추가.
- [x] Step 4: `node --test tests/*.test.mjs`, `npm run build`, 실제 API 응답을 사용한 렌더링·상태 흐름 검증.

## Task 4: 전체 검증·문서·로컬 반영

- [x] 스키마·부하·Agent 보고 계약을 실제 테스트 MySQL에서 연결해 입력 행과 커밋 지표를 대조한다.
- [x] Runner 종료 후 반복 polling이 새 INSERT를 시작하지 않는지 검증한다.
- [x] 실제 사용자 업무 테이블에는 자동 부하를 실행하지 않는다. 작은 격리된 테스트 대상에서만 수용 테스트한다.
- [x] ADR 상태/실습 문서를 갱신하고 로컬 API·Worker·Agent를 반영한다.
- [x] 새로운 전체 변경에 독립 리뷰를 수행하고 중요 결함을 수정한다.


## 현재 확인 범위

로컬 API→Agent→Runner의 실제 스키마 조회와 종료·자원 해제를 확인했다. 실제 INSERT·중지·재실행 방지는 격리 MySQL/Docker에서 검증했으며, 운영 콘솔부터 실제 INSERT와 HA 전환까지 한 번에 수행한 수용 검증은 아직 하지 않았다. 브라우저 연결도 사용할 수 없어 클릭·레이아웃 검증 대신 실제 API 응답의 Vue 렌더링과 상태 테스트를 수행했다.

현재 로컬 서비스 계정에는 TRIGGER 메타데이터 조회 권한이 없으므로 설계대로 실행을 차단한다. 메타데이터 조회만 기존 내부 관리 계정으로 분리할지는 운영자 선택 대기 중이다. 답변 전에는 권한이나 계정 사용 범위를 변경하지 않는다.
