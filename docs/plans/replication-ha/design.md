# FleetOps DB 운영지원 플랫폼 설계 계약

**상태:** Step 00~08 완료 · [전체 수명 수용 결과](08-result.md)
**근거:** [실험 목적과 결과](../../ha/experiments.md), [ADR-0012](../../adr/0012-host-agent-docker-platform.md), [ADR-0013](../../adr/0013-platform-operation-contracts.md)

## 1. 목적·범위·전역 제약

DB 등록/구축 → 관측/진단 → 백업 → 복구/검증 → 복제 → 전환 → 후속 보호 → 보존/정리를 연결한다. FleetOps + 호스트별 Agent + Docker를 사용하며 신규 범용 workflow 엔진·Kubernetes·별도 마이크로서비스는 추가하지 않는다. 기존 성능 진단·설정 관리·Recovery 업무 규칙은 보존한다.

- Spring Controller 1개, 호스트별 활성 실행기 1개. 클러스터 변경은 중앙의 하나의 영속 조정 경로에서 직렬화한다. 로컬 잠금은 분산 합의/fencing이 아니다.
- 외부 등록은 소유권 이전이 아니다. `EXTERNAL` DB에는 명시적으로 허용한 작업만, `FLEETOPS_MANAGED` 자원에는 생성/재구축/축소 정책을 적용한다.
- Mac 한 대는 호스트 하나다. 다중 호스트 배치·백업 접근은 별도 Linux/VM 수용 환경에서 검증하고 물리 호스트 HA를 주장하지 않는다.
- 기존 MySQL 8.0 복구 호환성을 유지한다. 신규 Docker 구축의 첫 지원 프로필은 Step 00의 MySQL 8.4.13 digest를 기준으로 검증하되 기존 볼륨의 자동 업그레이드는 금지한다. MySQL 간 버전/형식 호환성은 프로필별로 검사한다.
- 쓰기/최신 읽기는 Primary, 분산 읽기는 적격 Replica로 보낸다. 쓰기 확장은 제외한다.
- 주석·운영 설명은 한글로 쓴다. 자격 증명은 별도 암호화 참조로 전달하고 원장/명령 로그에 평문을 남기지 않는다.
- 신규 영속 변경은 추가형 migration과 기존 데이터 복제본 검증을 거친다. 기존 전체 스키마를 전면 재작성하지 않는다.
- 일반 Job/Task를 유지한다. Lease는 결과 수락 경계이며 외부 명령 취소나 DB 쓰기 권한의 증거가 아니다.

## 2. 책임과 코드 경계

```mermaid
flowchart TD
    UI[API / 운영 콘솔] --> ASSET[database / topology 자산·접속·소유권]
    UI --> OP[operation 작업·권한·충돌·예약]
    OP --> BACKUP[backup 백업 정책·산출물]
    OP --> RECOVERY[recovery 계획·복원·검증]
    OP --> HA[replication / ha 복제·전환·확장]
    BACKUP --> AGENT[대상 호스트 Go Agent]
    RECOVERY --> AGENT
    HA --> AGENT
    AGENT --> RUNTIME[InstanceRuntime / Docker]
    AGENT --> SQL[MySQL 도구·관리 명령]
    AGENT --> STORAGE[백업·Binlog 저장소]
    AGENT --> OBS[독립 관측]
    OBS --> ASSET
    HA --> ROUTE[HAProxy 접속점]
```

기존 `operation/workflow/backup`, `recovery`, `health`, `database`를 재사용한다. 신규 `topology`는 자산/구축, `replication`은 복제 관측/seed, `ha`는 전환/확장 정책을 담당한다. 동작별 코드가 너무 커질 때만 더 분리한다. API의 작업 이력은 기존 Job ID를 재사용하고 Action은 장기 제어의 단계 기록으로 연결한다. 두 개의 독립 작업 시스템을 만들지 않는다.

Runtime은 생성/조회/중지/제거/볼륨을 다루고 DB 업무 판단을 하지 않는다. 백업은 Docker 생성 없이 실행할 수 있다. 기존 임시 스키마 검증은 DB 작업이며 무조건 Runtime 호출로 감싸지 않는다. 신규 격리 검증 대상이 필요한 시점에 Runtime을 사용한다.

## 3. 최소 공통 식별과 상태

| 개념 | 필수 계약 | 추가 시점 |
|---|---|---|
| ManagedHost | hostId, Agent 배정, daemon identity(해당 시), 장애 영역, 상태·관측 시각, 자원 한도 | 01; 예약은 02 |
| DatabaseInstance | instanceId, hostId 또는 외부 접속 참조, serverUuid, ownership, purpose, runtimeRef, credentialRef | 01 |
| ManagedVolume | volumeId, hostId, instanceId, runtimeRef, 보존 상태, 크기·예약·삭제 근거 | 01 식별; 정책은 04 |
| ManagedDatabase | 기존 ID 유지, 논리 스키마/서비스 endpoint, 외부/관리 인스턴스 관계 | 01/03 |
| DatabaseCluster | clusterId, 토폴로지 version, Primary ID, 목표/READY/예약 Replica 수, 정책 | 05 |
| 작업 대상 | jobId/commandId, hostId, instanceId, sourceUuid, scope, topologyVersion(해당 시), operation kind, expected state | 01 계약; 02 검증 |
| BackupArtifact / BinlogSegment | artifactId, 실제 출처·범위·버전·기준점, 저장 위치/hostId, checksum, 검증 상태, 보호 참조 | 01 계약; 04 영속 |

instanceId는 서버 UUID/주소/컨테이너 ID와 다르다. 같은 물리 사본의 컨테이너 재연결은 실제 UUID·볼륨을 확인한 후 기존 자산으로 대조하며, 새 seed/새 볼륨으로 만든 사본은 새 instanceId다. 라벨만으로 소유권을 인정하지 않고 중앙 기록과 대조한다. 다중 Agent가 같은 daemon을 별도 호스트로 위장 등록하지 못하게 한다.

실행 상태와 업무 적격 상태를 분리한다. 컨테이너 `RUNNING`은 DB `READY`가 아니다. 인스턴스는 PROVISIONING/AVAILABLE/STOPPED/QUARANTINED, DB 역할·복제 적격성·복구 검증 결과는 별도 필드다. 모든 작업을 하나의 거대한 enum/state machine으로 합치지 않는다.

## 4. 작업의 입력·출력과 연결 조건

아래 API/형식은 신규 설계 계약이다. 기존 endpoint와 이력은 유지하고 신규 경로만 추가한다. 각 요청은 requestId를 받아 같은 ID/같은 내용이면 같은 Job을, 다른 내용이면 충돌을 반환한다. 응답의 jobId는 접수이며 사용 가능 성공이 아니다.

| 요청/작업 | 입력 | 완료 출력과 다음 작업의 전제 |
|---|---|---|
| 등록(기존 API 유지) | endpoint, 스키마, credentialRef | EXTERNAL 자산. 소유권/자동 변경 권한 없음 |
| `POST /api/instances` 구축 | requestId, hostId, profileId, databaseName, credentialRef | instanceId, 실제 UUID/볼륨, 검증된 endpoint. SQL/설정/관측 검증 후 AVAILABLE |
| 백업(기존 Job 연결) | 논리 DB ID → 시작 시 고정된 실제 source, scope, 정책 version | BackupArtifact. checksum 통과와 restore-verified 상태 분리 |
| 복구(기존 Recovery 연결) | artifactId, target point, targetHostId, purpose, 규칙 version | 독립 recoveryRunId/instanceId, 적용 범위·검증 근거. 원본 변경 없음 |
| `POST /api/clusters` | requestId, 관리형 Primary instanceId, 정책 | 명시적인 클러스터 생성. 외부 DB의 자동 소유권 변경 없음 |
| `POST /api/clusters/{id}/replicas` | requestId, targetHostId, seed source | 새 instanceId, seed lineage/GTID. 검증 전 읽기 0 |
| 서비스 전환 | source/target, endpoint version, 검증/차단 근거, 전환 의도 | topology version, 실제 서비스 probe, 정책 재연결 상태. endpoint 변경만으로 성공 아님 |
| `POST /api/instances/{id}/retire` | requestId, retainVolume=true, 예상 상태 | 트래픽/작업 배출 후 중지·제거. 볼륨은 별도 삭제 요청 |
| 볼륨/백업 정리 | 대상 ID, 정책/명시적 요청, 기대 version | 참조·보존 조건 확인 후 삭제 결과. 이미 삭제됐어도 소유 기록과 조회로 판단 |

백업은 `SCHEMA`와 `INSTANCE_USER_DATA` 범위를 구분한다. 기존 단일 스키마 덤프를 서버 전체 seed라고 표시하지 않는다. Replica seed는 모든 업무 스키마와 일관된 snapshot/GTID, bootstrap 계정/설정 검증을 요구한다. 백업 프로필에 GTID가 없으면 필요한 작업을 거부한다. 형식은 동일한 메타데이터 계약을 공유하되 데이터 내용이 같다고 가정하지 않는다.

과거 백업 선택은 당시 sourceInstanceId/UUID와 lineage·호환성·저장소 접근성으로 판단한다. 현재 서비스 주소가 바뀌었다고 기록을 고치거나 다른 출처로 간주하지 않는다. 과거 결과에 증거가 없으면 UNKNOWN으로 보존하고 자동 seed/전환에 사용하지 않는다.

## 5. 좁은 실행 인터페이스

Step 01에서 `agent-go/internal/port/instance_runtime.go`에 다음 경계를 정의하고 필요한 메서드만 구현한다. 타입도 같은 파일에 두되 DTO가 커지면 그때 분리한다.

```go
// 식별·소유권과 실행 전 조건을 포함한 제한된 자원 명령이다.
type InstanceRuntime interface {
    Ensure(ctx context.Context, spec InstanceSpec) (RuntimeInstance, error)
    Inspect(ctx context.Context, ref InstanceRef) (RuntimeInstance, error)
    Stop(ctx context.Context, ref InstanceRef) error
    Remove(ctx context.Context, ref InstanceRef) error
}
```

`InstanceSpec`은 CommandID/HostID/InstanceID/VolumeID/ImageDigest/CPU/MemoryBytes/StorageBytes/NetworkMode/CredentialRef, `InstanceRef`는 HostID/InstanceID/RuntimeID/ExpectedVersion을 가진다. `RuntimeInstance`는 확인된 RuntimeID/VolumeID/State를 반환한다. Remove는 볼륨을 삭제하지 않는다. Ensure는 명령 ID·실제 소유 자원 대조 없이 생성하지 않는다. Step 01의 기존 PITR 경로에 필요한 최소 인자를 먼저 적용하고 예약·인가 검증은 Step 02에서 경계 밖의 조정 계층에 연결한다.

백업/복구의 기존 Runner 인터페이스는 유지한다. Java의 신규 `OperationGuard.evaluate(OperationIntent, ResourceSnapshot): OperationDecision`는 충돌표·소유권·자원 조건을 순수 계산하고 실제 예약은 metadata transaction에서 다시 검증한다. OperationIntent는 kind/targetIds/expectedVersion/requestId/resourceRequest, ResourceSnapshot은 ownership/activeOperations/reservations/observations, OperationDecision은 ALLOW/BLOCKED와 reason이다. 파일은 `operation/workflow/application/service/OperationGuard.java` 및 인접 값 타입에 둔다. 이 계약을 실행기용 범용 명령 언어로 확장하지 않는다.

## 6. 충돌·중단·재시작 계약

| 동시 상황 | 규칙 | 소유 단계 |
|---|---|---|
| 백업 + 관측/진단 | 허용, 관측 pool/context/time budget 독립 | 01/02 |
| 백업 + Primary 전환 | 신규 백업 일시 중지, 실행 중 백업은 고정 UUID만 사용. 전환이 해당 source를 중지해야 하면 취소/종료 확인 후 전환; 미완료 artifact는 사용 불가 | 02/06 |
| 백업 + PITR/seed | 자원 예산 내 허용. 참조 artifact/구간을 pin하고 삭제와 경쟁하지 않음 | 02/04/05 |
| 자동 HA + 수동 전환/설정 변경 | 같은 클러스터 변경은 직렬. read_only 해제 등 충돌 명령 거부 | 02/06 |
| seed + HA | 취소·실제 종료 확인 후 전환. 확인 불가면 BLOCKED | 02/06 |
| 인스턴스 정리 + 진행 작업 | 신규 작업 차단 → 실행 중 작업 종료/취소 확인 → 보존 정책 적용 | 02/04 |
| 보존 정리 + 복구 참조 생성 | 동일 transaction으로 pin/정리 의도 경쟁을 제어. 실제 파일 삭제 직전 재확인 | 04 |

Job/Task lease 만료만으로 승격/seed/재생/삭제를 재실행하지 않는다. 실행기 journal에 commandId·자원 ID·SQL session/원격 작업·프로세스 식별을 기록한다. 재시작하면 DB/Docker/Proxy/파일을 조회해 완료·미완료·불명을 구분한다. 이전 외부 작업이 살아 있는지 모르면 새 작업이나 호스트 재배정을 중단한다. 로컬 PID만으로 신원을 판단하지 않는다.

관측과 시간에 민감한 관리 실행을 긴 백업 Task의 동기 대기열에서 분리하되 제한된 worker/연결/CPU 예산을 둔다. 진행 상태와 취소 결과를 API에서 구분한다. 무제한 retry/큐는 두지 않는다.

## 7. 데이터 보호·복구와 정책 재연결

Step 04 구현은 [ADR-0016](../../adr/0016-data-protection-and-retention.md)과 [실측 결과](04-result.md)를 따른다. 신규 보호 정책은 MySQL 8.4.13의 SCHEMA 범위이며 기존 8.0 수동 백업/PITR 호환은 유지한다. 복제 seed와 GTID 적격성은 Step 05의 별도 계약이다. 현재 확정 경계는 파일·위치와 완전한 거래 시각으로 게시하며, 수집 진행 중 상태는 artifact의 VALIDATED와 수신/확정 좌표로 표시한다.

정기 백업은 단순 interval/보존 정책부터 제공하고 policyId+dueAt으로 중복 기동을 막는다. Binlog는 관리형 소스의 연속 수집 구간과 공백을 기록한다. 외부 DB는 권한/보존 조건이 충족되는 범위만 표시하며 데이터가 없는 구간을 복구 가능하다고 표시하지 않는다. 요청 시 수집한 과거 자료를 연속 보호 정책으로 과장하지 않는다.

저장소 첫 구현은 Agent가 접근 가능한 지정 경로와 host affinity다. 무분별한 경로/타 호스트 파일을 허용하지 않는다. 원본 DB 볼륨과 분리하며 Mac 로컬 저장이 사이트 장애를 보호한다고 주장하지 않는다. 다른 호스트로 복구할 때 공유/복사된 artifact와 checksum을 사전 검증하거나 BLOCKED로 둔다. object storage 제공자는 당장 늘리지 않는다.

복구 가능한 구간은 완전한 base backup + 연속 Binlog + 호환 프로필 + 접근 가능한 artifact를 기준으로 계산한다. 기술 복원/업무 규칙 검증을 분리하고 규칙 version을 기록한다. 결과 만료/입력 변경 후 이전 승인을 재사용하지 않는다. 신규 복원 검증은 가능하면 격리된 관리 인스턴스를 사용하고 기존 임시 스키마 방식의 호환 경로를 명시적으로 유지한다.

전환 후 정책의 논리 대상은 유지하고 다음 실행의 물리 출처만 새 topology version으로 해석한다. 이전 source의 백업/관측/복제 세션을 정리하고 새 source에 연결한다. 과거 artifact는 불변이다. 서비스 commit이 재개된 시점과 보호 재개 시점을 따로 기록한다. 후속 백업/복제가 실패하면 서비스 복구와 운영 보호 저하를 함께 표시하며 전체 정상으로 숨기지 않는다.

PITR은 운영자가 검증 결과와 제외되는 데이터 범위를 확인한 뒤 명시적으로 전환 요청해야 한다. 정책 충족만으로 자동 전환하지 않는다. 복구본 검증과 서비스 전환은 별도 작업이다. 과거 시점으로 전환하면 이후 데이터의 의도적 제외 범위·애플리케이션 재처리/중복 방지 영향을 명시해야 한다. HA의 ACK 무손실 기준을 그대로 적용하거나 강제 데이터 유실 전환을 자동 허용하지 않는다. 단일 SCHEMA 복구본으로 여러 스키마를 가진 클러스터 전체를 교체하지 않는다. 서비스 전체 범위·계정/설정·애플리케이션 접속 조건이 충족되지 않으면 복구본 제공만 허용하고 전환은 차단한다.

### 7.1. 복구 가능 구간의 확정

**이유 한 줄:** 수신한 바이트와 장애 후에도 복원할 수 있는 완전한 트랜잭션은 다르다.

BinlogSegment는 sourceUuid, 파일/시작·끝 위치, GTID 범위, checksum, 저장 위치와 `COLLECTING / AVAILABLE / INVALID` 상태를 가진다. 수신 위치와 별도로 마지막 영속 저장 완료 트랜잭션의 파일/위치·GTID를 기록한다. 시간 표시는 이 경계에서 파생하며 파일 수정 시각이나 마지막 수신 시각으로 복구 범위를 늘리지 않는다.

- 수집 중인 파일과 미완료 트랜잭션은 복구 가능 구간에서 제외한다. 열린 원본 Binlog도 완전한 트랜잭션 경계까지 별도 불변 구간으로 확정할 수 있으며 원본 회전까지 기다릴 필요는 없다.
- 트랜잭션 경계·이벤트 무결성·이전 구간과의 연속성을 검사한 후 파일 fsync → 확정 경로로 atomic rename → 부모 디렉터리 fsync → manifest/체크포인트 영속화 → metadata AVAILABLE 게시 순으로 처리한다. 해당 영속화 보장을 제공하지 못하는 저장소에서는 확정하지 않는다.
- metadata와 파일은 단일 transaction이 아니므로 재시작 시 재대조한다. 게시 전 중단된 파일은 다시 검증해 멱등 게시하거나 격리한다. metadata만으로 사용하지 않으며 파일 누락/손상은 INVALID와 공백으로 표시한다. 체크포인트는 실제 검증·저장된 경계보다 앞설 수 없다.
- 재연결은 마지막 확정 경계에서 시작하고 겹친 구간은 출처/위치/checksum으로 대조한다. 로그 회전과 수집 중단을 넘어 연속성을 입증하지 못하면 공백을 유지한다. 원본 보존 만료로 잃은 로그를 수집 완료로 처리하지 않는다.
- API/UI의 복구 가능 끝점은 base backup에서 연속으로 연결된 AVAILABLE 구간의 마지막 완전한 트랜잭션이다. 이는 복구 시도 자격이며 실제 복원 검증 완료 표시는 별도로 유지한다. UI에는 수집 위치·확정 위치·공백 원인을 구분한다.

## 8. HA·Replica 안전 계약

GTID 단일 Primary 복제를 사용하며 snapshot/lag=0/Semisync 표시만으로 무손실을 추정하지 않는다. 최초 자동 관리 대상은 동일 지원 프로필·통제된 업무 스키마의 관리형 클러스터다. 복제 필터·빈 GTID skip·우회 쓰기·미관리 DDL은 감지 시 편입/승격을 차단한다.

HA/계획 전환의 원본 접근 가능 경로: 관측·작업 충돌 확인 → 후보 선정 → 기존 쓰기 종료 대기 → 원본 쓰기 차단 → 최종 GTID 확보 → 후보 catch-up과 스키마·데이터 비교 → 기존 컨테이너 종료·재시작 금지와 SQL 실행 불가 확인 → 승격·라우팅 변경 → 서비스 commit 확인. 후속 백업·Replica 보충은 서비스 재개와 별도로 진행한다. 정확한 코드 순서와 후보 선택 방식은 [HA 아키텍처](../../ha/architecture.md)를 따른다.

전환 전 기존 쓰기 트랜잭션은 최대 30초 동안 종료를 기다린다. 기한 안에 끝나지 않으면 전환을 중단하며 업무 연결 강제 종료·강제 롤백·후보 승격을 수행하지 않는다. 대기 완료만으로 안전하다고 판단하지 않고, 새 쓰기 차단과 최종 F 확보를 별도로 확인한다. 첫 쓰기 차단 명령 직전부터 서비스 commit 검증까지 전체 30초 예산을 공유한다. 초과 시 추가 전환을 중단하고 실제 상태 점검이 필요한 상태로 남기며 자동 원복하지 않는다. 이미 전달된 외부 명령의 미실행이나 30초 이내 서비스 복구를 보장하는 정책은 아니다.

LOSSLESS는 Primary 강제 종료/hang으로 최종 GTID를 얻지 못하면 중단한다. BEST_EFFORT는 운영자가 유실 가능성에 동의하고 원본 컨테이너 종료를 확인한 경우, 후보 GTID·Relay Log·Fencing 검증 후 전환할 수 있다. 최종 GTID와 유실량은 미확인으로 남긴다. 두 전략 모두 호스트/Agent/Docker에 접근하지 못해 차단을 확인할 수 없으면 중단한다. [ADR-0020](../../adr/0020-configurable-failover-strategy.md)을 따른다. 물리 호스트 차단 장치가 없으면 해당 장애를 자동 복구한다고 주장하지 않는다. 죽은 볼륨 격리 복구로 F를 얻는 자동화는 후속이다. 이 제한은 Safety 통과와 Availability 복구 성공을 구분한다.

GTID/행/업무 검증을 모두 적용한다. 전체 데이터 검증은 쓰기 중단과 공통 기준점에서 수행하고 온라인 범용 checksum은 후속이다. ACK 원장은 실험 판정용이며 Controller의 비공개 정답 입력으로 사용하지 않는다. UNKNOWN과 snapshot별 원장 cutoff, 재시도 전후 판정을 유지한다.

Replica는 생성→seed→catch-up→적격→읽기 편입. 생성 중은 예약, READY만 목표 수 충족으로 계산한다. 실패는 상한/backoff 후 목표 미달로 표시한다. drain 취소 시 목표 수를 줄이지 않고, 실제 중지 확인 후 목표/예약을 갱신한다. 응답 유실은 실제 상태로 대조한다. PITR 복구본을 기존 Primary의 Replica로 자동 연결해 의도한 복구 시점을 파괴하지 않는다.

### 8.1. 전환 의도별 자격 검증

**이유 한 줄:** 최신 데이터를 보존하는 HA와 승인된 과거 상태를 반영하는 PITR은 같은 GTID 조건으로 판정할 수 없다.

`TransitionService`는 `HA_FAILOVER / PLANNED_SWITCHOVER / PITR_CUTOVER` 의도를 필수로 받는다. HA 실패를 PITR로 자동 재분류하지 않는다. 작업 기록·충돌 조정·차단 어댑터·라우팅·후속 보호는 공유하되 자격 판단을 분기한다.

| 의도 | 후보 자격 | 전환 후 판정 |
|---|---|---|
| LOSSLESS HA / PLANNED_SWITCHOVER | 원본 최종 GTID 포함, 전체 seed 출처·동기화·적격성 검증 | 확인 가능한 성공 응답 거래의 보존과 서비스 commit |
| BEST_EFFORT HA | 실제 종료·재시작 금지, 전체 후보 신원·GTID 포함 관계·Relay Log 적용 | 서비스 commit과 유실 가능성을 함께 기록. 최종 GTID 미확인 시 무손실 주장 금지 |
| PITR_CUTOVER | 승인된 recoveryRunId/targetInstanceId/복구 기준점·범위/검증 결과 version/규칙 version/topology version 및 제외 범위·재처리 영향에 연결된 명시적 요청 | 승인 시점 데이터와 업무 규칙 유지, 제외 범위를 HA 유실로 집계하지 않음 |

PITR 전환 승인은 승인 검증 완료 후 10분간 유효하다. 만료 시 재검증·재승인이 필요하며, 후보·검증 규칙·토폴로지가 바뀌면 남은 시간과 관계없이 무효다. 기존 승인 기록에 만료 시각이 없으면 전환에 재사용하지 않는다.

전환 요청은 요청 ID와 함께 승인 시각·만료 시각·후보 식별값·계획·검증 기대값을 고정한다. 같은 요청의 재전송은 같은 Job을 반환하되, 대기 중 재검증·재승인이 이루어져도 이전 요청에 새 승인 내용을 덮어쓰지 않는다. 변경된 승인으로 실행하려면 새 요청 ID가 필요하며 작업 충돌 검사는 그대로 적용한다.

PITR 순서: 명시적 요청·현재 승인 확인 → 작업 충돌/전체 서비스 범위 확인 → 구 Primary 쓰기·기존 연결 처리 및 외부 차단 검증 → 최종 제외 범위와 복구본 불변성 재확인 → 복구본 쓰기 활성화·endpoint 변경 → 실제 서비스 probe → 새 기준 백업·복제/관측 재구성. 변경 때문에 승인 내용이 달라지면 중단하고 재확인을 요구한다. 승인한 복구 기준점보다 뒤로 replay하거나 기존 Primary의 복제를 연결하지 않는다. 최신 F 포함은 요구하지 않으며 새 Replica는 복구본을 기준으로 구성한다.

F가 없더라도 PITR이라는 이유만으로 전환을 허용하지 않는다. 차단 또는 의도적 제외 범위/업무 영향의 증거가 불충분하면 BLOCKED다. 새 쓰기 이후 자동 원복은 금지한다.

HA 결과는 `안전 조건 충족 여부`와 `서비스 복구 여부`를 별도로 표시한다. Primary 강제 종료/Hang으로 F를 얻지 못한 BLOCKED는 안전성 테스트의 기대 결과일 수 있지만 자동 복구 성공이나 성공 RTO 표본으로 세지 않는다. 전체 장애 시도 수·전환 성공 수·차단 수·실패 수를 함께 보고한다.

### 8.2. 관측에서 자동 전환 요청까지

**이유 한 줄:** 안전한 전환 함수를 직접 호출하는 테스트만으로는 관측 기반 자동 HA를 입증할 수 없다.

기존 Controller의 제한된 관측 루프에서 서비스 endpoint SQL probe, Proxy를 우회한 Primary 데이터 경로 SQL probe, 호스트 Agent의 관리 경로 SQL/Docker 관측을 구분한다. Agent heartbeat는 DB 정상 판정이 아니다. 동일 Mac의 경로 분리는 물리적으로 독립된 장애 관측이나 quorum을 뜻하지 않는다.

초기 실험 정책은 probe 주기 2초·각 timeout 1초·신선도 6초·장애 확정 연속 실패 3회·정상화 연속 성공 2회다. 설정 가능하며 SLA가 아니다. Controller가 발행한 probeId/요청 시각·응답 기한과 instanceId/serverUuid/topologyVersion/관측 경로를 연결한다. SQL 요청이 timeout으로 끝났다는 관측 결과는 유효한 실패 표본이다. 관측 결과 자체가 보고 기한을 넘기거나 누락된 경우는 UNKNOWN이며 실패 횟수에 넣지 않는다. 보고 기한은 SQL timeout 결과를 전달할 시간을 포함한다. 역순·중복 보고는 새 표본으로 세지 않는다. 재시작 후 저장된 표본으로 장애 횟수를 이어가지 않고 신규 관측을 요구한다. 장애 사건과 진행 Job은 영속 상태로 재대조한다.

| 관측 | 판단 및 동작 |
|---|---|
| 단발성 timeout, 실패 3회 미만 | SUSPECT, 자동 전환 Job 생성0. 정상화 2회면 해소 |
| 필요한 경로의 보고 누락/신선도 초과/대상 식별 불일치 | UNKNOWN, 누락을 DB 실패 표본으로 세지 않음. 신규 전환 실행 금지 |
| 서비스 endpoint 실패, 직접 데이터 경로와 관리 SQL 정상 | ROUTING_FAILURE, Proxy/접속 경로 문제 표시, DB 승격0 |
| 직접 데이터 경로 3회 연속 실패, 서비스 endpoint도 3회 실패, 관리 경로의 신선한 관측 존재 | 지속 장애 사건 확정. autoFailover 활성일 때 HA 판단 Job 1개 생성, 기존 안전 게이트로 실행 가능성 판단 |
| 모든 경로의 신선한 정상 표본 2회 | 장애 해소. 아직 변경을 시작하지 않은 자동 전환은 취소 |

관리 경로가 DB 종료/Hang을 보고한 경우에도 장애는 기록할 수 있으나 F/차단을 확보하지 못하면 Job은 BLOCKED다. autoFailover 비활성은 관측/사건만 남긴다. 단순 p95 상승이나 Replica lag만으로 Primary 장애를 확정하지 않는다.

`FailoverPolicy.evaluate(ObservationWindow, HAPolicy): FailureAssessment`는 상태·사유·근거 probeId·topologyVersion을 반환한다. `FailoverCoordinator`는 장애 사건 incidentId를 영속화하고 `(clusterId, topologyVersion, incidentId, HA_FAILOVER)`를 멱등 키로 같은 사건의 Job을 한 번만 만든다. 평가·사건/Job 생성은 기존 중앙 조정 transaction과 유일성 제약으로 보호한다. 반복 보고/Controller 재시작은 기존 Job을 재대조하고, BLOCKED 사건은 새 Job을 반복 생성하지 않는다. 증거 갱신 후 같은 Job에서 재평가하되 변경 직전 최신 관측·정책·충돌/안전 조건을 다시 확인한다.

쓰기 중단·fencing 등 첫 외부 변경 전 정상화되면 취소하고 부작용0을 확인한다. 외부 변경 후에는 정상 보고 하나로 원복하지 않고 기존 journal/전환 복구 절차를 따른다. 해소된 사건은 닫고 새 연속 실패만 새 사건으로 인정한다. topology 변경 후 이전 사건/표본은 새 Primary 전환 근거로 사용하지 않는다.

자동 HA 수용 테스트는 정책 활성화와 실제 네트워크 장애 주입만 수행한다. 전환 API 호출, Coordinator 직접 호출, DB 실패 상태를 metadata에 주입하는 방식은 종단 간 자동 HA 증거로 인정하지 않는다. 판단 규칙의 단위 테스트는 별도로 허용한다. UI에는 관측 경로/최근 표본·정책 version·사건/Job·차단/취소 이유를 연결한다.

## 9. 읽기·확장 계약

HAProxy는 SQL을 분류하지 않는다. 클라이언트가 쓰기/최신 읽기와 분산 읽기 endpoint를 선택한다. 복제 적격성과 신선한 관측을 통과한 노드만 신규 읽기를 받고 오류/STALE는 제외한다. 후보 0이면 명시적 오류이며 Primary로 무제한 fallback하지 않는다. 정상 축소는 drain timeout 시 취소하고 오류 격리의 연결 종료와 구분한다.

Proxy는 Controller의 HTTP readiness를 1초 주기로 확인한다. Agent 관측이 15초 이상 갱신되지 않거나 사본이 격리되거나 Controller 응답을 확인하지 못하면 분산 읽기를 차단하고 기존 연결을 종료한다. 정상 drain은 기존 연결을 유지한다. Controller/metadata 장애는 분산 읽기 가용성도 낮추는 선택이다. Primary 경로는 읽기 사본 적격성과 독립적으로 신원·쓰기 가능 상태를 확인한다. Proxy 재시작 기본값은 비활성이며 재조정 후 편입한다. 엄격한 최신 읽기는 Primary로 보낸다.

자동 확장은 [ADR-0009](../../adr/0009-read-only-autoscaling.md)를 따른다. Agent의 할당량 기준 CPU·Disk Read·사용자 읽기 활동을 입력으로 사용하며 애플리케이션 메트릭 보고 계약은 제거했다. 기본 증설 60초, 축소 600초, 다음 증설 Cooldown 300초다. 축소는 저부하·실행 중 쿼리 없음의 지속 여부로 판단하고 과거 백업 보호·증설 효과 평가는 조건으로 사용하지 않는다. 최소·최대 수와 자원 예약, 진행 작업 충돌, 읽기 적격성과 연결 배출은 유지한다. 기존 연결은 자동 재분산되지 않으므로 새 연결에서 신규 Replica의 실제 응답을 확인한다.

## 10. 수용 및 범위의 끝

각 단계는 구현 파일·입출력·실패 assertion·사용자 동선·변경 전후 결과를 가진다. 신규 Gradle `platformAcceptanceTest`는 Step 01에서 기존 failureTest source set에 등록하며 필수 Docker 부재/선택 테스트 0개/skip을 완료로 세지 않는다. 예정 테스트명과 현재 구현을 구분한다.

최종 산출물은 재현 가능한 구축→관측→백업→복구→복제→전환→다음 백업→정리와 차단 대조군이다. Metadata/Agent 상태/암호화 키의 독립 보관·복구 순서도 검증한다. 자동 제어부 HA·원격 DR·쓰기 샤딩·무중단 업그레이드·범용 스케줄링은 후속이다. Docker/Compose 단일 Mac 실험을 모든 물리 장애·운영 규모 보장으로 일반화하지 않는다.
