# Step 05. Replica 생성과 읽기 경로

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

상태: 구현·수용 검증 완료. 기준 main `3cad697e`. 기능 브랜치 `feat/step05-replica-lifecycle`.

## 무엇을 왜 바꿨는가

| 변경 | 이유 한 줄 | 코드 위치 |
|---|---|---|
| 관리 Primary와 Replica를 클러스터로 연결 | 논리 DB 백업과 인스턴스 전체 복제의 범위를 혼동하지 않는다 | `replication/application/ClusterService.java`, `ReplicaService.java` |
| 전체 업무 스키마 seed·출처·GTID·행 SHA-256 검증 | 일부 스키마만 복원하고 전체 복제라고 표시하지 않는다 | `agent-go/internal/infra/replication/{builder,inventory,seed}.go` |
| 최대 30초 쓰기 중지와 서버 세션 만료 | Agent가 사라져도 영구 쓰기 금지 설정을 남기지 않는다 | `replication/pause.go` |
| Job·Task·자원 예약·실행 journal 재사용 | 응답 유실로 같은 사본을 또 만들거나 예산을 초과하지 않는다 | `ReplicaAdmissionService`, `ReplicaOperationService`, 기존 `ManagedOperationExecutor` |
| 백업과 독립된 복제 관측 | 긴 작업 중에도 GTID·receiver·applier 상태를 확인한다 | `application/replication_monitor.go`, `replication/mysql_probe.go` |
| 실제 Proxy 반영 결과 분리 | DB 조건 충족만으로 읽기 경로 반영까지 성공했다고 표시하지 않는다 | `ReplicationObservationService`, `routing/haproxy.go` |
| 읽기 배출 후 컨테이너 제거·볼륨 보존 | 사용 중인 읽기를 끊거나 데이터 볼륨까지 지우지 않는다 | `replication/retirement.go` |

Java 경로는 `src/main/java/com/dbfleetops/`, Go의 축약 경로는 `agent-go/internal/infra/` 기준이다.

Java 391개·기존 플랫폼 수용 17개·Step 05 Docker 수용 11개가 실패 0·skip 0으로 통과했다. 기존 회귀 결과를 보존하고, 관측 대기 조건을 수정한 Step 05는 선택 실행으로 다시 검증했다. Go 전체 패키지와 콘솔 빌드도 통과했다. [실행 증거](../../experiments/platform/STEP-05/2026-12-14/README.md).

## 직접 확인

기존 Compose로 API·Worker·Agent·콘솔을 실행하되 이번 브랜치로 이미지를 다시 빌드한다. 기존 metadata에는 `docs/migrations/005-replica-lifecycle.sql`을 001~004 이후 적용한다. 기존 ID와 백업/PITR 이력은 보존한다. 새 Compose 파일은 추가하지 않는다.

1. **인스턴스**에서 관리형 MySQL 8.4.13 Primary를 준비한다. 호스트 자원 예산에 Replica 1개당 1 CPU·1 GiB 메모리·10 GiB 논리 디스크와 최초 Proxy 0.25 CPU·128 MiB·16 MiB 여유를 둔다.
2. **클러스터와 읽기 사본**(`/clusters`)에서 Primary와 별도의 읽기 계정을 등록한다. 최소 사본 수는 목표 정책이며 등록만으로 사본을 자동 생성하지 않는다.
3. **Replica 추가**를 누른다. 원본 쓰기를 최대 30초 멈출 수 있다는 안내 뒤 생성 요청이 기존 Job으로 이어진다. `생성 → 동기화·관측 대기 → 읽기 조건 충족`과 `라우팅 반영 확인`을 확인한다.
4. 상세 근거에서 새 UUID·볼륨, seed의 전체 스키마/원본 UUID/GTID/체크섬, 쓰기 중지 시간과 단계 시각을 확인한다. 작업 링크는 기존 Job 화면으로 연결된다.
5. 화면의 분산 읽기 포트에 읽기 계정으로 접속해 `SELECT @@server_uuid;`를 실행한다. Replica를 두 개 만들고 **새 연결을 반복 생성**하면 두 UUID로 분산된다. 기존 연결은 같은 서버에 남는다. 최신 읽기는 쓰기/Primary 접속점을 사용한다.
6. 다른 적격 사본이 최소 수 이상 남을 때 배출을 요청한다. 긴 읽기 연결이 남으면 축소가 취소되고 목표 수를 유지한다. 연결이 모두 끝나면 컨테이너만 제거하고 볼륨을 남긴다.

자동화된 실제 Docker 확인:

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*ReplicaLifecycleAcceptanceTest'
```

보고서: `build/reports/tests/platformAcceptanceTest/index.html`. 실제 결과 자료: `build/reports/platform/replica-*.json`, `replica-native-seed.txt`.

## 테스트가 확인하는 것

| 테스트 | 눈으로 확인할 결과 |
|---|---|
| `partialSchemaCannotSeedWholeInstance` | 부분 seed 요청 400, 컨테이너 생성 0 |
| `lostCreateReplyKeepsOneReplica` | 같은 요청을 다시 보내도 Job·UUID·볼륨 동일 |
| `candidateMustBeCaughtUpAndReadOnly` | SQL applier 중지 시 편입 제외, 읽기 접속 실패, 재개 후 복귀 |
| `connectionsReachNewReplica` | 두 사본에 20개 새 연결 분산, 쓰기 계정의 읽기 접속 거부 |
| `longReadCancelsScaleDown` | 8초 읽기와 1초 drain 제한에서 제거 취소·목표 유지 |
| `proxyRestartRejectsReadsUntilReconciled` | Agent 일시 정지 중 Proxy 재시작 시 접속 실패, 재관측 후 복귀 |
| `drainedReplicaStopsButKeepsItsVolume` | 컨테이너 없음, 볼륨 존재, 목표 수 1 감소 |
| `staleAgentCannotKeepServingReads` | Agent 정지 후 관측 만료 시 새 읽기와 기존 연결 차단 |
| `primaryEndpointRecoversWithoutEligibleReplica` | 모든 사본의 SQL applier 중지 상태에서도 Proxy 재시작 후 Primary INSERT 성공 |
| `failedRetirementQuarantinesAndClosesExistingReads` | Drain 이전 식별 오류로 격리된 사본의 기존 연결 종료·새 읽기 제외 |
| `boundedSeedAndAbandonedLockUseRealMysql` | 실제 잠금/시간 초과/유휴 세션 만료, 두 스키마 행 대조, journal 재전송 실행 1회 |

## 지원 범위와 비용

- 같은 Docker 호스트·전용 네트워크, 클러스터당 최대 4 Replica를 먼저 지원한다. 실제 여러 물리 호스트의 네트워크·스토리지·장애 격리는 별도 검증이 필요하다.
- 전체 업무 스키마는 InnoDB·PK와 지원 이름 형식을 요구한다. View·Trigger·Routine·Event, 복제 필터, 다른 원본을 복제 중인 Primary는 거절한다. 시스템 스키마와 기존 사용자 계정은 복제 seed로 옮기지 않고 필요한 계정을 별도로 만든다.
- 컨테이너 준비 후 잠금 획득 최대 5초·seed 작업 최대 23초·해제 확인 최대 1초, 전체 30초 제한이다. 정상 MySQL의 타이머를 전제로 하며 서버 Hang/VM 정지까지 30초 복구를 보장하지 않는다. 제한 초과/종료 불명은 격리한다.
- Proxy는 클러스터별 고정 포트 쌍(20000~59999)을 사용한다. 충돌 시 생성 실패로 남기며 다른 클러스터를 임의 재설정하지 않는다.
- Replica 포트는 Mac에 직접 공개하지 않는다. Primary 기존 포트와 Proxy의 쓰기/읽기 포트는 Mac 로컬로 제공한다. Docker 관리 네트워크와 관리자 권한은 신뢰 경계 안이다.
- Proxy가 1초 주기로 Controller readiness를 직접 확인한다. 15초 관측 만료·격리·Controller 응답 실패 시 분산 읽기 신규/기존 연결을 차단한다. 검사 주기·1초 연결/검사 timeout 만큼 추가 지연이 있을 수 있다. 정상 배출은 기존 연결을 유지한다. Controller/metadata 장애 때 분산 읽기도 차단되는 비용이 있다. Primary 경로는 독립적으로 조정한다.
- seed 파일, 실패 자원, 종료한 Replica 볼륨, 원본의 사본별 복제 계정은 자동 삭제하지 않는다. 예산과 디스크 비용이 남는다. 일반 사용자 데이터 계정과 복제 전용 계정은 분리한다.
- 이번 단계는 수동 Replica 생성·배출과 관측 기반 읽기 편입이다. 부하 기반 자동 확장·Primary 장애 전환은 후속 단계다. 작은 테스트 데이터/20개 연결 결과를 처리량 향상이나 RPO 보장으로 해석하지 않는다.
- 브라우저 수동 조작은 수행하지 않았다. UI는 타입 검사·빌드와 대응 API·실제 SQL 수용 테스트로 확인한다.
