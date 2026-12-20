# Step 06 실행 증거

## 검증 범위

한 Mac의 Docker 컨테이너에서 관측 기반 HA → 새 Primary 백업·사본 보충 → 계획 전환 → PITR 전환 → 다시 백업·읽기 사본 생성 흐름을 검증한다. Controller·Agent·Proxy·관리 MySQL은 실제 프로세스이며 메타데이터는 테스트용 MySQL이다. 업무 데이터는 소규모 `orders.ha_commits` 테이블이다.

PITR은 잘못된 DELETE 이전으로 복구한 뒤 삭제 전 행과 신규 INSERT를 확인한다. 최신 원본 데이터를 다시 replay하지 않으며, 원본 컨테이너 중지·재시작 금지와 새 사본의 전용 읽기 계정 조회까지 확인한다. 물리 호스트 장애 또는 대규모 부하의 성능 보장은 아니다.

**결과:** Java 442개·Docker 수용 9개 실패/오류/생략 0개, 별도 실제 MySQL 검증 6개 통과. Go 전체와 콘솔 빌드 통과.

## 실행과 판정

- `verification.json`: 실행 명령, Java/Docker 테스트 개수·실패·생략, 환경 정보.
- `platform-native.log`: 전체 Docker 수용 결과.
- `reconcile-native.log`: 실제 MySQL 다중 UUID의 승인 경계 판독·변경 거부, 실제 차단/Proxy/기존 commit 대조. 대조 전후 GTID 불변.
- `recovery-native.log`: 신규 8.4 격리·인증·승인 범위와 기존 8.0 PITR 회귀.
- `go-suite.log`, `console-build.log`, `migration-native.log`: 전체 Go, 콘솔, 테스트용 metadata 복제 테이블의 006 적용 결과.
- `ha-final.json`, `topology-after.json`: 실제 API에서 수집한 전환 근거·단계 시각·보호 상태와 최종 Primary. 인증 정보는 제거한다.

30초는 첫 쓰기 차단부터 실제 서비스 commit 검증까지의 실행 예산이다. 기존 트랜잭션 대기와 장애 감지·후속 보호 시간을 포함한 전체 RTO가 아니다. `ha-final.json`의 `WRITE_PAUSE_STARTED`와 `SERVICE_COMMITTED`로 각 전환의 구간을 확인할 수 있다. 단일 기능 검증의 시간을 p95 또는 운영 보장값으로 해석하지 않는다.

## 재현

```sh
./gradlew test
go -C agent-go test ./...
npm --prefix db-fleetops-console run build
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*TransitionAcceptanceTest'
```

Docker 전용 Go 검증은 Linux/amd64 실행 파일로 빌드해 Docker 소켓·전용 테스트 네트워크·MySQL 클라이언트가 있는 Agent 이미지에서 실행했다. 일반 `go test ./...`의 Docker 테스트 생략을 실제 MySQL 통과로 집계하지 않는다. 네트워크는 먼저 `docker network create fleetops-step06-tests`로 준비한다.

```sh
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go -C agent-go test -c -o /tmp/fleetops-transition.test ./internal/infra/replication
docker run --rm --platform linux/amd64 --network fleetops-step06-tests \
  -e FOUNDATION_DOCKER=true -e FOUNDATION_NETWORK=fleetops-step06-tests \
  -v /var/run/docker.sock:/var/run/docker.sock -v /tmp/fleetops-transition.test:/tests:ro \
  --entrypoint /tests fleetops-foundation-agent:step01 -test.v \
  -test.run 'TestPitrRejectsNewSourceWritesOutsideApprovedBoundary|TestReconcileReadsActualFenceRouteAndCommitWithoutNewWrites'
```

위 Agent 이미지는 `./gradlew foundationAgentImage`로 만든다. 복구 회귀는 `./internal/infra/recovery`를 같은 방법으로 빌드해 `TestFoundationRecoveryIntegration|TestPreparedPitrCandidateAllowsManagedTCPControl|TestRecovery84StartsWithDurableGTIDWhileIsolated|TestCutoverVerificationRejectsUnapprovedScope`를 실행한다.

[변경 내용과 UI 확인 순서](../../../../plans/replication-ha/06-result.md)
