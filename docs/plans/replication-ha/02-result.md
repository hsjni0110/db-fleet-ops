# Step 02. 실행 안전 경계 확인

검증 상태: 전체 회귀 및 최종 코드 검토 진행 중. 기준 커밋 `f985e25`.

## 변경과 확인 위치

| 변경 | 이유 | 확인 방법 |
|---|---|---|
| 같은 요청 ID의 내용 비교 및 DB 잠금 | 서로 다른 요청을 기존 Job으로 오인하지 않도록 한다 | `sameRequestReturnsSameJob`, `rejectsSameRequestKeyWithChangedContent` |
| 순수 OperationGuard와 기존 Task/설정 변경 진입 검사 | 오래된 대상·다른 호스트·상충 명령의 실행을 차단한다 | `OperationGuardTest`, `unscopedMutationCannotBeAcquired` |
| 호스트별 예산과 영속 예약 | 동시 생성이 같은 여유 자원을 중복 사용하는 것을 막는다 | `budgetCannotBeDoubleReserved` |
| Agent 명령 원장과 동일 결과 재전송 | 응답 유실을 SQL/컨테이너 재실행으로 처리하지 않는다 | `lostReplyDoesNotRepeatSideEffect` |
| 취소 요청과 종료 확인 구분 | 취소 요청만으로 예약을 반환하지 않는다 | `TaskCancellationTest`, `TestSafetyCancellationDoesNotBlockMonitoring` |
| Job 상세의 실행 안전 상태 | 차단 이유·취소 대기·예약 유지를 운영자가 확인한다 | 콘솔 → 작업 → 해당 Job 상세 → 실행 안전 상태 |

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

예산 1 CPU/1 GiB/10 GiB에서 복구본 하나를 예약한 뒤 두 번째를 요청하면 예산 부족으로 차단된다. 첫 번째 복구본의 컨테이너가 남아 있으면 성공 후에도 예약이 남는다. 생성에 실패했거나 취소·종료가 불명인 경우에도 보수적으로 유지한다.

같은 백업 API와 `Idempotency-Key`로 동일 내용을 두 번 보내면 Job ID가 같고 내용을 바꾸면 거절된다. Job 상세의 취소 요청은 실행 종료를 보장하지 않는다. 다음 Lease 갱신에서 Agent가 Context를 취소하며, 외부 실행 확인 전에는 예약을 반환하지 않는다.

## 범위와 제한

- 이 단계는 충돌 판정·예약·실행 결과 보존을 구현한다. Replica 생성과 HA 전환 명령 자체는 후속 단계다. 충돌표의 미래 명령은 순수 정책 테스트로 검증한다.
- 관측과 Lease/취소 처리는 기존 독립 goroutine을 사용한다. 일반 Task 실행기는 1개로 제한한다.
- 디스크 예약은 논리 예산이며 볼륨 quota가 아니다. 예산 미설정 상태에서는 새 복구본 생성을 차단한다.
- 시작 기록만 남은 명령은 재실행하지 않는다. PITR 자원은 Docker 소유권 조회 결과를 원장에 보강하지만 컨테이너 실행 상태만으로 SQL 완료를 판정하지 않는다. SQL 적용 완료가 불명이면 자동 복구 대신 차단한다.
- 원장 경로는 `AGENT_STATE_FILE` 설정값 뒤의 `.commands` 디렉터리다. Agent 재생성 시에도 보존해야 한다. 원장을 지워 차단을 우회하지 않는다.
- UI는 빌드 검증과 API/자동 테스트로 확인하며 브라우저 수동 조작 검증 여부는 최종 결과에 명시한다.

설계 근거: [ADR 0014](../../adr/0014-operation-admission-and-durable-results.md).
