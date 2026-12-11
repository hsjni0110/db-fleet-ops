# FleetOps 자동 HA·Replica 복원·읽기 자동 확장 설계

**상태:** 호스트별 Agent + Docker 아키텍처 채택 · Step 00 완료, 이후 제품 기능 구현 전

## 확정된 요구

- Mac 한 대의 Docker 환경에서 여러 MySQL 컨테이너 종료·네트워크 분할·중복 장애를 재현한다. 물리 호스트 장애 대응은 증명하지 않는다.
- FleetOps가 실제 관측을 근거로 장애 판단·쓰기 차단·승격·트래픽 전환을 수행한다. MySQL 자체 선출에 위임하지 않는다.
- 장애 후 부족한 Replica를 새 컨테이너로 복원한다. 읽기 부하에 따라 Replica를 자동 증설·축소한다.
- 성공한 거래 보존 또는 구 Primary 쓰기 차단을 확인하지 못하면 자동 전환을 중단한다.
- 쓰기는 Primary, 분산 가능한 읽기는 Replica, 쓰기 직후 최신성이 필요한 읽기는 Primary로 보낸다. 쓰기 처리량 자동 확장은 제외한다.
- 유지보수 가능한 단순 구조, 한글 주석, 단계별 한 줄 근거·실행 가능한 테스트/실제 UI·변경 전후 효과 보고가 필요하다.

## 확정 아키텍처와 구현 기본안

기존 Spring Boot 안에 Controller를 두고 기존 Go Agent에 관측/실행 흐름을 추가한다. 처음에는 **Controller 1개 + 호스트별 활성 Agent 실행기 1개**를 사용한다. 클러스터 변경은 Controller에서 직렬 조정하고 각 단계의 명령은 자원을 소유한 호스트의 Agent로 전달한다. Mac 검증 환경은 호스트 하나이며 여러 컨테이너를 여러 물리 호스트로 계산하지 않는다. 구성 숫자, 타임아웃, 부하 임계값은 아래 실험 기본안이며 사용자 확정 요구가 아니다.

| 방식 | 판단 |
|---|---|
| MySQL 자체 HA + FleetOps 관측 | FleetOps가 전환 판단을 담당한다는 요구와 다르므로 주 구현에서 제외 |
| FleetOps 단일 Controller + 호스트별 Agent | 채택: 기존 코드 재사용, 상태 판단과 실행 경계 명확, 별도 합의 서비스 없음 |
| 다중 Controller + etcd + 별도 운영 서비스 | 후속 확장: 제어부 자체 HA가 필요할 때; 현재 Mac 실험의 필수 구성으로 두지 않음 |

단일 Controller/Agent/Proxy 장애 중에는 자동 제어가 중단될 수 있다. 이미 정상인 DB 트래픽은 가능한 범위에서 계속 처리하지만, 제어부 자체 고가용성은 이번 완료 조건이 아니다. 같은 클러스터에 두 변경 조정자를 활성화하지 않는다. 서로 다른 호스트의 Agent는 동일 클러스터를 관측·실행할 수 있지만 명령 단계는 하나의 영속 Action으로 조정한다. etcd를 제거했다고 Task lease가 DB fencing을 대신하는 것은 아니다.

Compose는 Metadata DB·API/Worker·Agent·HAProxy·실험 클라이언트 등 기반 서비스만 기동한다. 관리 MySQL은 Agent의 `InstanceRuntime` 어댑터가 Docker CLI를 인자 배열로 호출하여 생성한다. 기존 recovery의 Docker 실행 코드를 공통 Runtime으로 추출하여 PITR 복구본과 Replica가 함께 사용한다. 복원·재생·검증과 복제·승격 절차는 각각 유지한다. Docker API 직접 사용으로 교체하더라도 도메인/정책은 유지한다.

`docker compose --scale`만으로 DB를 증설하지 않는다. 인스턴스별 ID·UUID·볼륨·데이터 초기화·복제 편입 절차가 필요하다. Compose와 Agent가 같은 DB 컨테이너를 동시에 소유하지 않는다. Docker 접근 권한은 관리 실행기에만 주고 UI/API에 임의 명령 실행을 노출하지 않는다.

## 운영지원 플랫폼의 자원 소유권

[ADR-0012](../../adr/0012-host-agent-docker-platform.md)의 호스트 Agent + Docker 구성을 따른다. 기존 등록 DB는 `EXTERNAL`, 플랫폼이 생성한 인스턴스/볼륨은 `FLEETOPS_MANAGED`로 구분한다. 외부 DB의 관측·백업·명시적으로 허용한 작업은 유지하되 등록만으로 삭제·재생성·자동 승격을 허용하지 않는다. 초기 자동 HA/증설은 관리형 클러스터에 한정한다.

PITR도 플랫폼 기능이다. 원본 DB와 별개로 복구본의 hostId/instanceId/volumeId, 출처·복구 시점·진행 작업·검증·보존 기간을 관리한다. 복구본은 격리 상태에서 검증하고 제공하며, 검증 통과만으로 원본을 대체하거나 읽기 풀에 편입하지 않는다. 자원 정리와 데이터 볼륨 삭제는 별도 작업이다.

허용 호스트 목록과 CPU·메모리·디스크 예산에서 PITR/Replica의 예약을 함께 검사한다. 실패/중지 볼륨도 예산에 포함한다. 백업·Binlog의 출처/범위/저장 위치/호스트 접근 가능성과 버전 호환성을 실행 전에 확인한다. 처음부터 범용 스케줄러나 Kubernetes 어댑터를 추가하지 않는다. 기존 8.0 복구 경로를 8.4 실험 이미지로 일괄 변경하지 않는다.

제품 사용자는 API/UI로 복구와 증설을 요청한다. 기능별 Compose는 fixture만 담당하며 Step 03 이후 신규 통합 시나리오는 제품 API를 호출한다. 기존 fixture 자원을 자동 인수하지 않고 제품 생성 자원과 식별·소유권을 구분한다.

## 기반 정리의 선행 순서

Step 01은 기존 PITR 회귀 기준 확보 → 최소 hostId/instanceId/소유권 계약 → 기존 PITR의 공통 Runtime 추출 및 실제 회귀 → 독립 관측 연결 순서다. 기존 동작을 검증한 실행 경계 위에 신규 기능을 쌓아 Recovery와 HA의 실행 방식이 갈라지는 것을 막는다. Step 02는 안전 명령·자원 예약, Step 03은 Replica 연결과 PITR/Replica의 전체 보존·정리 정책을 담당한다.

## 구성과 모듈 경계

```mermaid
flowchart LR
    Client[업무 클라이언트] -->|쓰기·최신 읽기| Write[HAProxy 쓰기 접속점]
    Client -->|분산 읽기| Read[HAProxy 읽기 접속점]
    Write --> Primary[Primary]
    Read --> Replicas[읽기 가능한 Replica]
    Monitor[Agent 관측 루프] --> Primary
    Monitor --> Replicas
    Monitor --> Controller[FleetOps Controller]
    Controller --> Executor[대상 호스트 Agent 관리 실행기]
    Executor --> Docker[Docker 생성·격리·중지]
    Executor --> SQL[MySQL 초기화·복제·승격]
    Executor --> Proxy[HAProxy 라우팅 변경]
    Executor --> Recovery[PITR 복구본 생성·보존·정리]
    Controller --> UI[클러스터 상태·결정 근거·작업 이력]
```

새 Java 업무 모듈은 `topology`, `replication`, `ha` 세 개만 먼저 추가한다. 자동 확장은 `ha` 안의 작은 정책으로 둔다. 서비스/범용 workflow engine/이벤트 버스/dr 모듈을 선제적으로 만들지 않는다.

| 책임 | 입력 → 출력 | 경계 |
|---|---|---|
| Topology | 구성 요청 → 클러스터·인스턴스·논리 DB 연결 | 관측 역할과 구성 의도를 구분 |
| ReplicationMonitor | 물리 대상 → 시각·UUID·수신/적용 상태·GTID·오류 | 백업 Task와 별도 context/pool/timeout |
| ClusterReconciler | 관측 + 정책 + 진행 작업 → 다음 행동 또는 보류 이유 | Spring 단일 주기 루프, 계산과 I/O 분리 |
| FailoverPolicy / ReadScalePolicy | 불변 snapshot → 결정 사유 | Docker/SQL/HTTP 의존 없는 테스트 가능한 함수 |
| ClusterActionExecutor | 명령 + 실행 전 조건 → 실제 결과 | Agent; 클러스터별 직렬 변경, 상태 조회 후 실행 |
| InstanceRuntime / MySqlAdmin / TrafficRouter | 제한된 관리 의도 → 외부 명령 | Docker·MySQL·HAProxy별 작은 어댑터 |

기존 operation은 작업 표시·감사 이력을 재사용한다. HA 명령은 일반 백업 Task의 순차 대기열이나 무조건 lease 재시도로 보내지 않는다. 기존 백업/복구는 Replica 초기화에 적합한 계약만 재사용하고 코드가 비슷하다는 이유로 전체 RecoveryService를 호출하지 않는다.

## 최소 데이터 모델

- `DatabaseCluster`: stable ID, 현재 Primary ID, 목표 Replica 수, 정책 버전, 진행 Action ID. 목표 수는 부하 정책이 정하는 희망값이다.
- `ManagedHost`: stable hostId, Agent 배정, Docker daemon 식별, 관측 상태, 자원 한도·예약. Agent 재시작은 hostId를 바꾸지 않으며 동일 daemon의 중복 호스트 등록을 거부한다.
- `ManagedVolume`: stable volumeId, hostId, 소유 instanceId, Docker volume ID/label, 보존 상태·정리 정책. 컨테이너 수명과 분리한다.
- `DatabaseInstance`: stable ID, hostId, ownership, purpose(서비스/Replica/PITR 복구본), 확인된 serverUuid, Docker 자원 ID·소유 label, 접속정보, lifecycle. 컨테이너 재생성은 새 instance ID로 구분한다.
- 논리 DB의 클러스터 연결: 기존 ManagedDatabase ID는 유지한다. 기존 standalone DB는 기존 물리 연결을 유지한다. 클러스터에 연결된 논리 DB는 **서비스 접속점**을 가리키고 각 노드의 스키마 사본은 관측 관계로 표현한다. 모든 사본마다 관리 DB를 중복 등록하지 않는다.
- 실행 시 실제 출처: 백업/복구 Task가 시작할 때 instanceId·serverUuid·GTID/binlog 기준을 고정한다. 나중의 Primary 변경이 이전 출처를 바꾸지 못한다.
- `InstanceObservation`: UUID, channel, receiver/applier 상태, GTID, lag, 오류, read_only, sampledAt/receivedAt/sequence/session, 수집 시간.
- `ClusterAction`: actionId, requestId, clusterVersion, kind, targetId, phase, 실행 전 조건, 원격 결과, 판정 근거. 하나의 작은 영속 상태 전이를 사용한다.

새 테이블 및 nullable 클러스터 연결 변경은 기존 데이터 복제본에서 검증한다. 신규 영속 기능 배포 전에 명시적 SQL migration을 적용한다. 기존 전체 스키마를 Flyway로 전환하는 작업은 복제 실험의 선행 조건에서 분리한다.

## 실제 상태에 맞추는 제어 루프

매 루프는 관측 신선도 확인 → 진행 Action 재조정 → HA 필요 판단 → 부족한 Replica 복원 → 읽기 증설/축소 순서로 동작한다. 관측이 없거나 시각/UUID가 불일치하면 정상으로 간주하지 않는다.

한 클러스터에는 변경 Action 하나만 진행한다. 메타데이터의 조건부 갱신/유일 제약으로 중복 생성 요청을 막고, Agent 실행기도 동일 클러스터의 변경 명령을 직렬화한다. Controller 재시작 시 기존 Action부터 조회한다. 실행 중인 명령이 timeout됐다고 곧바로 새 반대 명령을 발행하지 않는다.

각 호스트의 실행기는 해당 호스트의 영속 상태 디렉터리 배타 잠금으로 하나만 허용한다. 이 잠금은 다른 호스트의 Agent를 잠그지 않으므로 Controller의 클러스터 단위 Action/단계 조정과 구분한다. 새 실행기를 임의 다른 상태 디렉터리로 등록하는 것은 클러스터 재배정 작업이며 자동 허용하지 않는다. actionId와 명령 순서/예상 상태를 영속 기록한다. 재시작 시 `진행 중`은 재실행이 아니라 실제 DB·Docker·Proxy 조회로 복구한다. 외부 명령 완료를 확정하지 못하면 해당 클러스터 변경을 중단한다. 이 방식은 다중 호스트 분산 제어권 합의가 아니다.

실행기 잠금을 얻어도 이전 외부 작업이 끝났다고 가정하지 않는다. journal에는 Docker 자원 ID/label, SQL connection ID·작업 phase, 자식 프로세스 그룹과 실행 식별자를 저장한다. 재시작 시 같은 자원에 대한 진행 여부를 조회하고 잔존 작업을 종료/격리한 뒤 실제 종료를 확인한다. PID 재사용만으로 작업을 식별하지 않는다. SQL 세션 소실만으로 commit 취소를 단정하지 않고 변경 후 상태를 확인한다. 중지/배출/생성/seed/승격/라우팅 각각의 완료·취소 증거를 테스트로 고정하고 판정 불가면 BLOCKED로 둔다. Docker daemon이 이미 접수한 비동기 변경은 CLI 종료만으로 취소됐다고 간주하지 않는다. 명령에는 대상 hostId·소유권·Action 단계·버전을 포함하고 할당이 다른 Agent는 거부한다. 이전 호스트의 실행 종료를 확인하지 못하면 다른 호스트로 작업을 자동 재배정하지 않는다.

오래 걸리는 복제 초기화 중에도 관측은 계속한다. Primary 이상이 감지되면 초기화 취소를 요청하고, 자식 프로세스 종료 및 변경 작업 정지를 확인한 뒤 HA를 진행한다. 취소/중지 여부가 불명확하면 병렬로 승격하지 않고 보류한다. 단순한 안전성을 위해 초기 버전은 이 지연을 허용하고 수치로 공개한다.

## 안전한 자동 전환의 범위

첫 주 구현은 GTID 기반 단일 Primary 복제다. Async/Semisync 중 어떤 모드여도 **관측 snapshot이나 Semisync 활성 표시만으로 무손실을 증명하지 않는다.**

1. 복수 경로(Proxy/업무 probe와 Agent DB probe)의 관측으로 장애를 의심한다. 다수결 자체를 DB quorum으로 부르지 않는다.
2. 쓰기 접속점의 신규 연결을 차단하고 기존 연결 종료를 확인한다. 현재 서비스 쓰기를 중단한 사실을 기록한다.
3. 구 Primary의 직접 쓰기 경로까지 격리하고 read-only 전환, 진행 transaction 정리와 timeout을 확인한다. **쓰기가 더 발생하지 않는 상태에서 최종 GTID 기준 F를 수집**한다. 최종 F 이전의 snapshot을 사용하지 않는다.
4. Docker 컨테이너 ID를 확인해 구 Primary를 중지하고 재시작 정책을 해제한다. 정지 상태를 Docker 경로로 확인하고 별도 직접 write probe 결과도 확인한다. 권한 가진 수동 우회 재시작은 시험 중 금지한다.
5. 후보가 신뢰된 초기화 이력과 동일 복제 범위를 갖고 실행 집합이 F를 포함하는지, 미적용 로그·독립 거래·필터/skip 등의 이상이 없는지 검사한다. 적용 대기는 제한 시간 내 수행한다. 새 Primary가 결정되기 전에는 workload retry를 보류한다.
6. 후보를 승격하고 Proxy 쓰기 경로를 변경한 뒤 신규 연결의 실제 commit을 확인한다. 구 Primary 쓰기 거부와 재시도 전 ACK 보존을 별도 검증한다.
7. 새 Primary 기준으로 나머지 Replica의 복제 소스를 재조정한다. 구 Primary는 격리 상태를 유지하고 데이터 확인 또는 새 볼륨 재구축 후 Replica로만 편입한다.

**강제 종료·hang 등으로 F를 얻을 수 없는 경우 첫 버전은 BLOCKED로 멈춘다.** 성공 응답 거래를 보존했다고 추정해 자동 승격하지 않는다. 죽은 Primary 볼륨을 네트워크 격리 상태로 복구해 F를 얻는 자동 절차는 후속 설계 대상이다. 이는 사용자가 선택한 안전 우선 정책의 결과이며, 모든 컨테이너 장애에서 자동 서비스 복구를 보장하지 않는다. 제어 경로가 살아 있는 데이터 경로 장애에서는 위 절차의 자동 전환을 증명한다.

호스트 또는 Agent 도달 불가를 DB 정지 증거로 사용하지 않는다. 해당 호스트와 독립된 차단 증거가 없고 구 Primary 중지 확인도 불가능하면 중단한다. 빈 Replica 새로 생성은 사라진 데이터의 증거를 대신하지 않는다. Docker/Metadata/Agent에 접근할 수 없을 때도 자동 변경을 멈춘다. 자동화가 중단된 이유와 운영자 확인에 필요한 자료를 UI에 표시한다.

## Replica 생성·복원·제거

컨테이너 lifecycle은 `CREATING → SEEDING → CATCHING_UP → READY → DRAINING → STOPPED`와 `FAILED/QUARANTINED`다. 실행 중이라는 이유로 READY로 올리지 않는다.

- actionId/instanceId 소유 label과 고유 server_id·UUID·볼륨으로 생성한다. 명령 응답 유실 시 label로 기존 자원을 찾고 중복 생성하지 않는다.
- 초기 범위는 동일 버전 InnoDB, 복제 필터/빈 GTID skip 없음, 초기화 중 DDL 없음으로 제한한다. 일관된 논리 덤프와 GTID 기준을 얻고 실제 동시 쓰기에서 그 기준이 맞는지 먼저 검증한다. Clone 등 다른 초기화 수단은 나중에 Seed 어댑터로 교체한다.
- 최초 자동 관리 대상은 FleetOps 플랫폼이 생성한 동일 버전의 전용 클러스터다. 모든 업무 스키마가 하나의 복제 범위이며 일부 스키마만 덤프한 뒤 서버 전체 GTID를 적용 완료로 기록하지 않는다. 사용자 데이터 전체의 일관된 snapshot과 그 기준 GTID를 함께 복원하고, MySQL 시스템 계정/설정은 고정 bootstrap 계약으로 별도 대조한다. 실험 중 미관리 스키마 추가·계정 DDL·필터·빈 거래 skip·binlog 우회 쓰기·기존 외부 인스턴스 무검증 편입은 지원하지 않는다. 범위 밖 변경이 발견되면 자동 편입/승격을 차단한다.
- Source와 후보의 내구성 설정(초기 `sync_binlog=1`, `innodb_flush_log_at_trx_commit=1`)과 crash 범위를 manifest로 고정한다. GTID 부여만 된 불완전한 사본을 막기 위해 seed 시 전체 업무 스키마 목록·기준 snapshot·행 데이터 대조·업무 불변식을 확인하고, 이후에는 통제된 쓰기/복제 경로만 허용한다. GTID 포함관계를 임의 외부 DB의 데이터 정합성 증명으로 일반화하지 않는다.
- 데이터 복원 후 GTID auto-position으로 복제한다. 기준점·스키마/업무 표본·read-only·최근 관측·receiver/applier 정상 검사를 통과해야 READY다.
- 초기화 도중 Primary가 바뀌면 출처 UUID와 topology version을 재검증한다. 증분 재사용의 안전성을 입증하지 못하면 새 출처로 재초기화하고 기존 실패 볼륨은 증거로 남긴다.
- 목표 Replica 수에는 READY만 충족분으로 계산한다. 진행 중 생성은 예약 수로 계산해 중복 보충을 막는다. FAILED 무한 반복은 backoff와 실패 횟수 상한으로 차단한다.
- 축소는 읽기 라우팅 제외 → 연결 배출 → 실행 중 read 종료 확인 → 복제 중지/컨테이너 중지다. drain timeout이면 축소를 취소하고 이유를 남긴다. 실험 첫 버전은 장기 조회를 강제 종료해 축소하지 않는다.
- 볼륨은 자동 즉시 삭제하지 않는다. STOPPED 보존 자원도 디스크 상한에 포함하며 명시적 정리 작업으로 삭제한다. 모든 삭제는 소유 label을 검사한다.

### 목표 수와 진행 작업

| 사건 | 목표 수와 예약 처리 |
|---|---|
| 부하 증설 승인 | 기존 목표+1을 저장하고 생성 예약 1개를 같은 metadata transaction으로 기록 |
| 생성 실패 | 목표는 유지, 예약 해제 후 제한된 복원 retry; 실패 상한이면 목표 미달/BLOCKED 표시 |
| 축소 시작 | 목표는 아직 유지, removal 예약으로 repair가 중복 보충하지 않게 함 |
| drain 취소 | 예약 해제, 목표 유지, cooldown 후 다시 판단; 즉시 반복 축소 금지 |
| 안전 축소 완료 | 실제 중지 확인과 함께 목표-1 확정; 응답 유실은 action/실제 상태로 재조정 |
| 장애/HA | 기존 목표 유지; 진행 Action을 재조정한 뒤 부족분 복원, 부하 판단은 안정화 뒤 재개 |

이 희망 수/예약/관측 상태를 UI에 각각 표시한다. 목표를 낮췄다는 이유만으로 이미 진행된 원격 삭제를 취소했다고 표시하지 않는다.

## 읽기 라우팅과 신선도

HAProxy는 SQL을 분류하지 않는다. 클라이언트가 **쓰기/최신 읽기 접속점**과 **분산 읽기 접속점**을 선택한다. 읽기 계정에는 쓰기 권한을 주지 않는다. Proxy는 Controller가 편입한 대상에만 연결하며 자체 승격은 하지 않는다.

READY이면서 적용 기준점 검증과 fresh 관측을 통과한 Replica만 신규 읽기 연결을 받는다. 주기적인 Primary 기준 GTID 확인과 적용 대기 시간을 사용해 읽기 후보를 갱신한다. lag=0만으로 적격을 판정하지 않는다. 이 검사는 Replica 읽기의 선형 일관성이나 모든 응답의 엄격한 시각 최신성을 보장하지 않는다. 엄격한 최신 읽기는 Primary를 사용한다.

부적격/STALE/복제 오류 노드는 신규 읽기에서 제외하고 기존 read 연결도 종료해 재접속을 유도한다. 정상 축소의 drain과 오류 노드 격리는 다르게 처리한다. 읽기 후보가 없으면 명시적 오류로 반환하며 Primary로 무제한 fallback하지 않는다. Proxy 재시작 후에는 기본 비활성으로 시작해 Controller의 실제 상태 확인 후 활성화한다.

**제어부 중단 시 제한:** 초기 HAProxy 구성은 살아 있는 TCP backend를 검사하지만 GTID 신선도를 독립적으로 판단하지 않는다. Controller 또는 관측 Agent가 멈추면 마지막 설정의 기존 읽기는 계속될 수 있고 stale 대상의 자동 제외를 보장하지 못한다. UI의 관측 만료는 명시하며 엄격한 최신 읽기는 Primary만 사용한다. 제어부 중단 중에도 읽기 적격성 만료를 자동 차단하는 Proxy 측 watchdog은 후속 범위다. 자동 제어가 계속 동작한다고 보고하지 않는다.

TCP 연결 단위 분산이므로 Replica를 추가해도 기존 연결 풀은 자동 이동하지 않는다. 실험 클라이언트는 읽기 연결의 최대 수명/재연결 정책을 설정하고 새 Replica에 실제 연결과 쿼리가 전달되는지 측정한다. 완료 조건은 단순 컨테이너 수 증가가 아니다.

## 읽기 자동 증설·축소 기본안

CPU만 보고 확장하지 않는다. 실험 클라이언트가 측정한 읽기 p95·offered/completed RPS·오류율과 Replica 자원 사용량을 함께 사용한다. 이 측정 입력이 없으면 autoscale은 판단을 보류한다. 향후 실제 앱 telemetry는 같은 입력 계약에 연결한다.

**실험 기본값 제안:** Primary 1개, 최소 Replica 2개, 최대 4개, 동시 생성 1개. Docker VM 예산에서 CPU/메모리/디스크 여유를 사전 예약하고 부족하면 `CAPACITY_BLOCKED`를 표시한다. 읽기 부하 지표와 다른 Mac 프로그램의 자원 경합을 구분해 결과에 남긴다.

- 증설: 정상 복제/Primary/Proxy 상태에서 읽기 p95가 설정한 목표를 3개 연속 30초 창 동안 초과하고, 실제 읽기 유입과 Replica 처리 자원 포화 근거가 있을 때 1개 추가한다. 지연만으로 장애/lock/복제 병목을 증설로 숨기지 않는다.
- 축소: 10분 동안 읽기 지연 목표 충족·오류율 정상·여유가 지속되고, 1개 제외 후 부하가 보수적 용량 기준 이하일 때 1개 줄인다. 최소 수와 진행 Action을 확인한다.
- 증설 후 READY 및 트래픽 유입 확인 시점부터 5분 cooldown을 적용한다. 생성 중 추가 요청은 누적하지 않는다. 성능 개선이 없으면 최대 수까지 계속 늘리지 않고 원인 점검 상태로 둔다.
- HA/복제 이상·새 Primary 안정화·관측 누락·호스트 여유 부족 시 부하 기반 확장/축소를 멈춘다. 장애로 부족한 최소 Replica 복원이 부하 최적화보다 우선한다.
- p95 목표와 노드당 지속 처리량은 Step 00/01의 정상 부하 측정에서 설정 파일로 고정한다. 임의 수치를 운영 SLA로 선언하지 않는다. 모든 창·최소/최대 수는 구성 가능하게 한다.

## 성공 기준과 사용자가 볼 결과

| 사례 | 실제 확인 | 통과 조건 |
|---|---|---|
| 읽기 증가 | 실제 컨테이너 수·초기화→READY·Replica별 읽기 수·p95 | 정책대로 1개 증설, 동기화 전 트래픽 0, 고정 개수 대조군보다 병목 완화 확인 또는 개선 없음 명시 |
| 읽기 감소 | 신규 라우팅 제외·활성 연결·컨테이너 상태 | drain 완료 후 1개 축소, 최소 수 유지, 진행 읽기 유실 0 |
| Replica 종료 | 장애 사유·새 instanceId/UUID·복제 적용·목표/현재 수 | 실패 노드 대신 새 컨테이너 생성, READY 검증 후 정상 수 복원 |
| 전환 가능 장애 | 관측→F 확정→외부 차단→승격→라우팅→commit 타임라인 | 재시도 전 ACK 유실 0, 중복 업무 효과 0, 구 Primary commit 0 |
| 전환 불가 장애 | 최종 기준점/차단 확인 불가 이유 | 자동 승격 0, Safety와 Availability 별도 판정 |
| 제어부 재시작 | 진행 action 재조회와 실제 자원 대조 | 중복 생성/승격/삭제 0, 불명확 결과는 중단 |
| 재시도 | commit 응답 차단 전후 requestId 대조 | 동일 요청 효과 1회, UNKNOWN 별도 기록 |

판정은 PASS/FAIL/INCONCLUSIVE, 환경 미실행은 BLOCKED다. 각 단계에 한 줄 이유, 실행 명령/실제 UI 동선, 실제 변경 파일·전후 값·이유·효과/비용을 제공한다. 주석은 한글로 쓴다.

ACK 원장은 HA 판단에 쓰는 비밀스러운 정답 도구가 아니라 실험 검증 수단이다. `ACK_before - Survived_before_retry`로 내구성을 판정하고 재시도 이후 업무 결과는 별도 계산한다. 공통 기준점 없이 변경 중인 테이블을 checksum 비교하지 않는다.

## 후속 범위와 알려진 한계

Controller/Agent/Proxy 다중화, 물리 호스트 HA, 쓰기 샤딩, 온라인 범용 checksum, Group Replication 비교, 원격 DR 및 자동 격리 복구는 별도 후속 범위다. PITR의 저수준 실행 경계는 Step 01에서 공통 Runtime으로 추출하고, Step 03에서 Replica 연결과 전체 보존·정리 정책을 완성한다. 기존 복원·재생·검증 기능은 보존한다. 다중 호스트 배치/백업 접근의 구현 검증은 별도 Linux 호스트·VM 수용 환경이 필요하며 Mac 단일 호스트 결과로 대체하지 않는다. 장기적인 DR 목표를 없애는 것이 아니라 현재 자동 HA·읽기 확장의 완료 게이트에서 분리한다.

## 기술 근거

- [Docker Compose 서비스 정의](https://docs.docker.com/reference/compose-file/services/): Compose scale은 서비스 인스턴스 수 관리이며 DB 초기화/복제 적격성은 별도 절차로 설계한다.
- [HAProxy 서버 상태 변경](https://www.haproxy.com/documentation/haproxy-runtime-api/reference/set-server/) 및 [기존 연결 종료](https://www.haproxy.com/documentation/haproxy-runtime-api/reference/shutdown-sessions-server/): 신규 라우팅 차단과 기존 연결 처리를 분리한다. 실제 사용 버전의 기능을 통합 테스트로 확인한다.
- [MySQL read_only/super_read_only](https://dev.mysql.com/doc/refman/8.0/en/server-system-variables.html): 일반 SQL 쓰기 차단과 외부 fencing을 혼동하지 않고 진행 트랜잭션/권한/실패를 검사한다.
- [GTID 함수](https://dev.mysql.com/doc/refman/8.0/en/gtid-functions.html): 초기 집합 비교는 내장 함수를 사용한다.
