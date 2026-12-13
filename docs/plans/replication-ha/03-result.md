# Step 03. 관리형 MySQL 구축 결과

상태: 최종 회귀 검증 중. 기준 커밋 `8515476`.

## 무엇을 왜 바꿨는가

| 변경 | 이유 | 구현·확인 위치 |
|---|---|---|
| 구축 API와 기존 Job/Task 연결 | 실행 중 DB 생성도 기존 작업 이력과 안전 경계에서 처리해야 한다 | `InstanceProvisioningService`, `InstanceOperationExecution` |
| 구축 전 식별·실패 상태 저장 | 초기화 실패를 자원 없는 실패로 오인하지 않는다 | `InstanceDeployment`, `ManagedVolume`, Job 상세 |
| 프로필 기반 Docker 생성 | 이미지·네트워크·경로를 임의 명령으로 실행하지 않는다 | Go `infra/runtime/managed.go`, 기존 `docker.go` |
| 서비스·관리 계정 분리 | 애플리케이션에 관리 권한을 전달하지 않는다 | `ProvisioningCredential`, 기존 `DatabaseCredential`, 인증된 Task credential API |
| SQL 기반 AVAILABLE 판정 | 컨테이너 실행만으로 실제 사용 가능 여부를 알 수 없다 | Go `infra/mysql/bootstrap.go`, `TestRunningButUninitializedIsNotAvailable` |
| 관리형 UUID·늦은 결과 보호 | 대상 변경 뒤 옛 실행 결과나 관측이 자산을 덮어쓰지 않는다 | `TopologyServiceTest`, `ProvisioningApiTest` |
| 볼륨 보존 정리 | 서비스 중단과 데이터 삭제의 결정을 분리한다 | `/api/instances/{id}/retire`, CPU·메모리 예약 반환, 디스크 예약 유지 |
| 콘솔 생성·접속점·상태·정리 | 운영자가 생성부터 실제 접속과 작업 결과까지 확인해야 한다 | DB 목록·상세의 `FleetOps 관리형 DB` 영역 |

## 직접 확인

Docker를 실행한 상태에서 저장소 루트에서 실행한다. 수용 테스트는 별도 API·Worker·Agent·메타데이터 MySQL·업무 MySQL을 생성하고 자신이 만든 자원만 정리한다.

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests 'com.dbfleetops.failure.platform.ProvisioningAcceptanceTest'
```

보고서: `build/reports/tests/platformAcceptanceTest/index.html`.

- `createdDatabaseAcceptsRealTrafficAndRetirementKeepsVolume`: 실제 구축 API 요청 → 서비스 INSERT/SELECT → 기존 진단·설정 → 컨테이너 정리 → 볼륨 존재 확인.
- `failedBootstrapRetainsOwnedEvidenceAndNeverDeletesExistingVolume`: 기존 볼륨이 같은 이름으로 있을 때 사용/삭제하지 않고 확인 필요 상태와 동일 Job을 유지.
- `runningButUninitializedIsNotAvailable`: 실행 중 컨테이너·잘못된 내구성 설정은 거부하고 초기화·설정·권한·SQL 검증 완료 시 통과.
- `ProvisioningApiTest`: 동일 요청·변경된 요청 충돌, 예산 미설정 차단, 늦은 결과의 대상 변경 거부.

## 콘솔에서 사용

1. 기존 Compose를 갱신해 API·Worker·Agent를 실행한다. `fleetops-managed` 네트워크에 세 서비스가 연결된다. 기존 서비스·볼륨을 삭제할 필요가 없다.
2. DB 목록 → **새 MySQL 구축** → 호스트 선택 → 추가 CPU·메모리·디스크 예산을 입력하고 저장한다. 1개 구축에는 1 CPU·1 GiB·논리 디스크 10 GiB가 필요하다.
3. 프로필·스키마·서비스 사용자·비밀번호를 입력하고 구축 요청한다. **구축 중**은 성공이 아니다. 해당 Job에서 차단/오류를 확인한다.
4. **초기 검증 완료**가 되면 표시된 `127.0.0.1:<포트>`로 접속한다. 비밀번호는 다시 표시하지 않으며 입력했던 값을 사용한다.
5. 기존 DB 상세에서 현재 관측·연결 점검·진단을 확인한다. 컨테이너 정리는 명시적 요청으로 수행하며 볼륨과 디스크 예약을 보존한다.

```bash
mysql -h127.0.0.1 -P <표시된포트> -u <서비스사용자> -p <스키마>
```

서비스 계정은 테이블 생성/계정 관리를 할 수 없다. 업무 테이블은 관리 절차로 준비한 뒤 INSERT/SELECT한다. 수용 테스트는 전용 테이블을 준비하고 서비스 계정으로 값 37을 기록·조회하며 다른 스키마 접근 거부까지 확인한다.

API 순서는 `POST /api/instance-credentials` → `POST /api/instances` → `GET /api/instances/{id}`다. 생성 입력은 `requestId(UUID), hostId, profileId, databaseName, credentialRef`다. 같은 요청을 재전송할 때 ID와 내용을 유지한다. 호스트·프로필 목록은 `/api/instance-hosts`, `/api/instance-profiles`에서 조회한다.

## 배포와 한계

기존 metadata에는 [003 마이그레이션](../../migrations/003-instance-provisioning.sql)을 적용한다. ID와 이력을 유지하는 추가형 변경이며 기존 fixture에 001→002→003을 적용해 확인한다. 실제 운영 metadata 복제본에 적용한 것은 아니다.

Mac 한 대의 Docker 환경이며 외부 공개·물리 호스트 HA·자동 Replica 확장은 포함하지 않는다. 생성 자원은 관리형 MySQL 8.4.13, 기존 PITR은 MySQL 8.0 프로필을 유지한다. 디스크 예약은 물리 quota가 아니다. AVAILABLE은 초기 검증 결과이고 현재 생존 상태는 별도 관측으로 확인한다.

내부 관리 계정은 운영 작업에 필요한 강한 권한을 가진다. Docker 관리자 및 metadata 암호화 키는 신뢰 경계다. 실패·취소·응답 유실 뒤 실제 상태가 불명이면 자동 재생성/예약 반환을 하지 않는다. 불필요한 credentialRef·완료 원장의 보관 정리는 후속 운영 정책이며 성능 오버헤드는 이번 기능 검증에서 측정하지 않았다.

설계 근거: [ADR 0015](../../adr/0015-managed-mysql-provisioning.md).
