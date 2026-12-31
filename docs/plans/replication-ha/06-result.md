# Step 06. 안전한 전환과 후속 보호 복원

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

상태: 구현·수용 검증 완료. 기준 `3c44406`, 브랜치 `feat/step06-transition-ha`.

## 무엇을 왜 바꿨는가

| 변경 | 이유 한 줄 | 주요 코드 |
|---|---|---|
| 서비스·직접 SQL·Agent 관리 경로를 별도 관측 | Proxy 장애나 보고 누락을 DB 장애로 오인해 승격하지 않는다 | `ha/application/HAObservationService.java`, `FailoverCoordinator.java` |
| 관측 정책의 주기·timeout·신선도·연속 횟수 저장 | 환경에 맞게 장애 판단을 조정하고 변경 전 관측을 재사용하지 않는다 | `ha/domain/HAConfiguration.java`, `ha/adapter/HAController.java` |
| 최종 GTID와 실제 차단을 확인한 전환 | 사본 승격 속도보다 성공 응답한 거래 보존과 중복 Primary 방지가 우선이다 | `ha/application/TransitionService.java`, `replication/transition.go` |
| PITR 승인 내용 고정과 별도 전환 경로 | 복구한 과거 데이터에 잘못된 DELETE를 다시 적용하지 않는다 | `ha/application/PitrTransitionService.java`, `replication/transition_pitr.go` |
| 재시작 후 실제 상태·기존 commit 대조 | 응답이 없다는 이유로 승격·라우팅·업무 쓰기를 다시 실행하지 않는다 | `application/managed_operation_executor.go`, `replication/transition_reconcile.go` |
| 새 Primary의 백업·사본 보충 | 서비스 재개만으로 보호까지 복원되었다고 표시하지 않는다 | `ha/application/ProtectionRebinder.java` |
| 전환 근거·승인·후속 보호 화면 | 운영자가 전환 이유와 안전 차단, 남은 복구 작업을 직접 확인한다 | `ClusterDetailPage.vue`, `RecoveryPage.vue` |

Java 축약 경로는 `src/main/java/com/dbfleetops/`, Go는 `agent-go/internal/`(replication은 `infra/replication/`), 화면은 `db-fleetops-console/src/pages/` 기준이다. 기존 Job·Task·백업·복구 실행 경로를 재사용하며 새 Compose나 workflow 엔진은 추가하지 않았다.

## PITR 전환은 이렇게 동작한다

예를 들어 정상 주문을 삭제한 뒤 삭제 직전으로 복구했다면, **복구본 검증 → 운영자 승인 → 제외 데이터·재처리 영향 확인 → 명시적 전환 요청**이 필요하다. 승인 유효시간은 10분이다. 요청 UUID와 승인 당시 후보·계획·규칙·토폴로지를 고정하며, 후보나 승인 내용이 바뀌면 새 검증·승인을 요구한다.

전환 직전에 원본 Binlog 파일·위치가 승인한 제외 범위와 같은지 확인한다. 그 사이 새 거래가 발생했다면 임의로 버리지 않고 전환을 중단한다. 원본 쓰기 차단 후에도 경계를 다시 확인하며, 최신 원본 GTID를 복구본에 replay하지 않는다. 따라서 초기 PITR 전환은 업무 쓰기를 멈춰 승인 경계를 유지할 수 있는 상황에서 사용한다.

복구본은 격리된 상태에서 인증을 준비하고 관리 네트워크에 연결한다. 기존 Primary를 중지하고 재시작 금지를 확인한 뒤 접속점을 바꾸며, 실제 서비스 접속점의 commit까지 확인해야 `SERVICE_RESTORED`로 기록한다. 기존 데이터·볼륨은 보존한다. 이후 새 Primary의 백업을 실제 복원 검증하고 사본을 보충한 경우에만 `PROTECTED`가 된다.

## 직접 확인

1. 기존 Compose를 이번 브랜치로 다시 빌드한다. 기존 metadata에는 001~005 다음으로 [006 migration](../../migrations/006-transition-ha.sql)을 적용한다. 마이그레이션은 자동 반복 실행용이 아니며, 운영 데이터 적용 전 백업한다.
2. 관리형 MySQL 8.4.13과 적격 Replica, 보호 정책을 준비한다. 호스트 예산에는 복구본·새 사본·보존하는 이전 볼륨 비용을 포함한다.
3. `/clusters`에서 **관측 조건 설정**을 저장하고 정책 버전 증가와 새 관측을 확인한다. **자동 HA 켜기** 이후 Primary의 데이터 네트워크만 끊고 Agent 관리 경로를 유지하면 사건 → Job → 새 Primary → 실제 INSERT → 후속 보호가 연결된다. Primary 자체를 강제 종료하면 최종 GTID를 확인할 수 없어 `BLOCKED`가 정상이다.
4. DB의 복구 화면에서 **새 DB로 서비스 재개**를 선택한다. 잘못된 DELETE 전 시점으로 복구·검증·승인하고 두 영향 확인 항목을 선택한 뒤 전환한다. 연결된 Job과 클러스터 전환 상세에서 단계별 시각과 차단 근거를 확인한다.
5. 기존 Proxy 쓰기 포트로 다시 연결해 삭제 전 행과 `SELECT @@server_uuid`를 확인하고 새 행을 INSERT한다. 이전 Primary는 `docker inspect`에서 `Running=false`, `RestartPolicy.Name=no`여야 한다. 직접 공개했던 이전 Primary 포트는 이동하지 않으므로 서비스 접속점은 Proxy를 사용한다.
6. `SERVICE_RESTORED` 이후 새 UUID의 백업과 `PROTECTED`를 별도로 확인한다. 읽기 포트에서는 새로 보충한 Replica의 데이터가 조회되어야 한다.

자동화된 확인:

```sh
./gradlew test
go -C agent-go test ./...
npm --prefix db-fleetops-console run build
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*TransitionAcceptanceTest'
```

Docker 수용 보고서: `build/reports/tests/platformAcceptanceTest/index.html`. 일반 Go 테스트에서는 Docker 전용 검증이 제외되므로 아래 실제 MySQL 증거와 구분한다.

## 확인한 결과

- Java 전체 **442개**, 실패·오류·생략 0개. Go 전체 패키지 테스트 및 콘솔 타입 검사·빌드 통과.
- 실제 MySQL의 `TestPitrRejectsNewSourceWritesOutsideApprovedBoundary`: 여러 원본 UUID가 남은 상태에서도 정확한 승인 경계를 판독하고, 승인 후 새 쓰기는 거부.
- 실제 MySQL·Proxy의 `TestReconcileReadsActualFenceRouteAndCommitWithoutNewWrites`: 기존 commit과 차단을 대조하며 대조 전후 GTID 불변. 완료 원장이 없으면 접속 가능하더라도 성공으로 처리하지 않음.
- 실행기 재시작 테스트: 같은 Task·시도·보고 ID로 결과를 보내고 명령 Dispatcher 호출 0회.
- 동시성 테스트: 정상화 관측과 전환 결과 처리의 잠금 교착을 재현한 뒤 Job → 복구 승인 → Cluster 순서로 수정. 승인 변경·만료·이전 요청 재사용·변경된 DB 연결의 결과 반영도 차단.
- 신규 8.4 격리·인증·승인 범위 및 기존 8.0 PITR의 실제 MySQL 회귀 4개 통과. 기존 8.0에서는 원본 0행, 복구본 2행·합계 30을 확인하고 볼륨을 보존했다.
- 006 SQL은 테스트 metadata 복제 테이블에서 기존 행을 유지하며 적용됐다. 실제 운영 DB의 백업·롤백 절차까지 검증한 결과는 아니다.
- 전체 Docker 수용 **9개**, 실패·오류·생략 0개. 자동 HA → 계획 전환 → PITR → 백업·Replica 복원까지 한 실행에서 통과했다.
- 첫 쓰기 차단부터 서비스 commit 확인까지 실측: 자동 HA 13.682초, 계획 전환 13.385초, PITR 17.608초. 소규모 단일 실행의 값이며 전체 RTO나 성능 보장값이 아니다.

[실행 증거](../../experiments/platform/STEP-06/2026-12-20/README.md) · [결정과 한계](../../adr/0008-strict-failover-proof.md)

## 지원 범위와 비용

- 단일 Controller·호스트별 활성 Agent 하나·같은 Mac의 Docker 환경이다. 물리 호스트 HA 또는 분산 합의의 보장이 아니다.
- 기존 쓰기 트랜잭션 대기는 최대 30초다. 그 뒤 첫 쓰기 차단부터 실제 서비스 commit 검증까지 별도의 **총 30초 예산**을 적용한다. 초과 시 추가 전환을 중단하며 이미 바뀐 상태를 자동 원복하지 않는다. 외부 명령 취소가 실제 종료를 보장하지는 않는다.
- 최종 GTID·차단·실행 완료 근거가 부족하면 `BLOCKED` 또는 `REQUIRES_INSPECTION`을 유지한다. 미확정 예약을 자동 해제하거나 같은 명령을 재실행하지 않는다.
- PITR은 동일 호스트의 관리형 8.4.13 전체 서비스 스키마와 지원 계정·객체 프로필에 한정한다. 기존 8.0 복구는 유지하지만 서비스 전환 대상으로 자동 업그레이드하지 않는다.
- 작은 테스트 데이터의 기능 검증이며 대용량 데이터의 30초 전환, p95 RTO, 물리 호스트 손실의 RPO를 보장하지 않는다. 브라우저 수동 조작은 수행하지 않았고 UI는 빌드와 대응 API·실제 SQL로 확인했다.
- 읽기 사본 차단·편입에는 기존 readiness 검사 주기에 따른 지연이 있다. 전환 직후 최신성이 필요한 조회는 Primary 접속점을 사용한다.
- 기존 콘솔 번들 크기 경고가 남아 있다. 이전 Primary·사본 볼륨은 자동 삭제하지 않으므로 디스크 예산에 계속 포함된다.
