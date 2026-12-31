# Step 02. 실행 안전 경계 확인

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

검증 상태: 완료. 기준 커밋 `f985e25`, 최초 구현 `f50027c`, 이후 보완은 이 문서와 같은 커밋에 포함한다.

## 변경과 확인 위치

| 변경 | 이유 | 확인 방법 |
|---|---|---|
| 같은 요청 ID의 내용 비교 및 DB 잠금 | 서로 다른 요청을 기존 Job으로 오인하지 않도록 한다 | `sameRequestReturnsSameJob`, `rejectsSameRequestKeyWithChangedContent` |
| 순수 OperationGuard·생성 시 대상 버전 고정·기존 진입 검사 | 오래된 대상·다른 호스트·상충 명령의 실행을 차단한다 | `OperationGuardTest`, `unscopedMutationCannotBeAcquired` |
| 호스트별 예산과 영속 예약 | 동시 생성이 같은 여유 자원을 중복 사용하는 것을 막는다 | `budgetCannotBeDoubleReserved` |
| Agent 명령 원장과 동일 결과 재전송 | 응답 유실을 SQL/컨테이너 재실행으로 처리하지 않는다 | `lostReplyDoesNotRepeatSideEffect` |
| 취소 요청과 종료 확인 구분 | 취소 요청만으로 예약을 반환하지 않는다 | `TaskCancellationTest`, `TestSafetyCancellationDoesNotBlockMonitoring` |
| Job 상세의 실행 안전 상태 | 차단 이유·취소 대기·예약 유지를 운영자가 확인한다 | 콘솔 → 작업 → 해당 Job 상세 → 실행 안전 상태 |

## 실제 검증 결과

- Java 회귀 362개, Docker 수용 12개: 실패·skip 0.
- Go 전체 패키지 테스트와 콘솔 TypeScript/Vite 빌드 통과. 기존 번들 크기 및 Gradle/Mockito 경고는 남아 있다.
- 실제 Docker 생성 1회, SQL 재생 후 행 1개, 삭제 1회: 응답을 버린 후 새 실행기로 같은 명령을 받아도 효과가 중복되지 않았다.
- 취소 실험 중 관측 17회, 미확인 작업 재실행 차단. 관측 주기를 단축한 테스트 값이며 운영 처리량 측정이 아니다.
- 실제 MySQL 메타데이터의 동시 예약에서 예산 1개분에 하나만 허용했다. 예산 GET/PUT과 Lease 만료 후 동일 완료 응답 2회 처리도 API 테스트로 통과했다.
- 기존 PITR 복원·재생·검증 회귀를 유지했다. 초기화 임시 MySQL 대신 TCP로 최종 서버 준비를 확인하도록 변경했다.
- 로컬 증거: `docs/experiments/platform/STEP-02/2026-12-13/`. 기능 신설에 대한 실패/성공 검증이며 전후 성능 비교 실험은 아니다.

## 직접 확인

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests 'com.dbfleetops.failure.platform.OperationSafetyAcceptanceTest'
./gradlew test
(cd agent-go && go test ./...)
(cd db-fleetops-console && npm run build)
```

수용 테스트 보고서: `build/reports/tests/platformAcceptanceTest/index.html`.
Docker/SQL 및 취소 로그: `build/reports/platform/safety.txt`.

기존 호스트 ID는 DB 상세의 Topology 또는 `POST /internal/v1/agents/{agentId}/topology/host` 응답에서 확인한다. 새 PITR 컨테이너를 실행하기 전에 운영 예산을 설정한다. 아래 예산은 실험 예시이며 Mac의 다른 컨테이너 사용량을 고려해 지정한다.

```bash
curl -X PUT "http://localhost:8080/api/v1/hosts/$HOST_ID/budget" \
  -H 'Content-Type: application/json' \
  -d '{"cpu":2,"memoryBytes":2147483648,"storageBytes":21474836480}'
curl "http://localhost:8080/api/v1/hosts/$HOST_ID/budget"
curl "http://localhost:8080/api/v1/jobs/$JOB_ID/safety"
```

예산 1 CPU/1 GiB/10 GiB에서 복구본 하나를 예약한 뒤 두 번째를 요청하면 예산 부족으로 차단된다. 첫 번째 복구본의 컨테이너가 남아 있으면 성공 후에도 예약이 남는다. 외부 변경을 시작하기 전에 거절된 경우는 예약을 반환하고, 생성·취소·종료 상태가 불명인 경우에는 유지한다.

같은 백업 API와 `Idempotency-Key`로 동일 내용을 두 번 보내면 Job ID가 같고 내용을 바꾸면 거절된다. Job 상세의 취소 요청은 실행 종료를 보장하지 않는다. 다음 Lease 갱신에서 Agent가 Context를 취소하며, 외부 실행 확인 전에는 예약을 반환하지 않는다.

## 배포와 비용

기존 메타데이터에는 [002 마이그레이션](../../migrations/002-operation-safety.sql)을 적용한다. ID와 작업 이력은 유지한다. 이전 버전에서 생성해 대상 버전이 없는 대기 DB 작업은 안전하게 차단되므로 대상을 확인한 뒤 새 요청으로 실행한다. 예산 설정은 기존 컨테이너의 제한을 변경하지 않고 FleetOps의 추가 생성 허용량을 정한다.

실행 전 메타데이터 행 잠금과 Agent 원장 fsync가 추가된다. 완료 원장을 매 폴링에 조회하는 비용도 있으며 처리량·지연 오버헤드는 이번 단계에서 측정하지 않았다. 단일 Controller·호스트별 활성 실행기 전제이며 분산 제어권 합의를 제공하지 않는다.

## 범위와 제한

- 이 단계는 충돌 판정·예약·실행 결과 보존을 구현한다. Replica 생성과 HA 전환 명령 자체는 후속 단계다. 충돌표의 미래 명령은 순수 정책 테스트로 검증한다.
- 관측과 Lease/취소 처리는 기존 독립 goroutine을 사용한다. 일반 Task 실행기는 1개로 제한한다.
- 디스크 예약은 논리 예산이며 볼륨 quota가 아니다. 예산 미설정 상태에서는 새 복구본 생성을 차단한다.
- 시작 기록만 남은 명령은 재실행하지 않는다. PITR 자원은 Docker 소유권 조회 결과를 원장에 보강하지만 컨테이너 실행 상태만으로 SQL 완료를 판정하지 않는다. SQL 적용 완료가 불명이면 자동 복구 대신 차단한다.
- Lease 만료 뒤에는 `RECONCILING` 상태에서 원래 실행 번호의 결과를 기다린다. 새 실행을 만들지 않는다. 원본 DB가 내려가 있어도 유효한 계획에 따른 격리 PITR 복원·재생은 허용한다.
- 일반 Task 생성 API는 호스트 상태 수집만 받는다. DB 변경은 기존 검증된 workflow에서 생성해야 한다.
- 원장 경로는 `AGENT_STATE_FILE` 설정값 뒤의 `.commands` 디렉터리다. Agent 재생성 시에도 보존해야 한다. 원장을 지워 차단을 우회하지 않는다.
- UI는 빌드와 실제 서비스/API 테스트로 검증했다. 브라우저 직접 조작은 수행하지 않았다.

설계 근거: [ADR 0014](../../adr/0014-operation-admission-and-durable-results.md).
