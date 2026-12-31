# HA 아키텍처

DB FleetOps의 HA는 **Controller가 장애와 전환 정책을 판단하고, Go Agent가 실제 MySQL·Docker 상태를 검사한 뒤 Fencing과 승격을 실행하는 구조**다. 관측 결과만으로 승격을 허용하지 않고, 변경 직전의 대상 신원과 데이터 상태를 다시 확인한다.

HA는 장애 뒤 서비스 재개를 목표로 한다. 그러나 비동기 복제에서는 Primary의 커밋이 Replica에 도달하기 전에 장애가 발생할 수 있다. 따라서 서비스 재개 여부와 데이터 보존 여부는 별개의 결과로 기록해야 한다. 이 차이가 무손실 우선과 가용성 우선 전략을 나눈 이유다.

## 책임 분리

| 구성요소 | 책임 | 코드 |
|---|---|---|
| API | 클러스터·정책·관측·운영 요청 저장 | [HAController](../../src/main/java/com/dbfleetops/ha/adapter/HAController.java) |
| Worker의 HA Controller | 경로별 장애 판정, 사건 중복 방지, 전환 작업 조정 | [FailoverPolicy](../../src/main/java/com/dbfleetops/ha/domain/FailoverPolicy.java), [FailoverCoordinator](../../src/main/java/com/dbfleetops/ha/application/FailoverCoordinator.java) |
| Go Agent | Docker·MySQL 관측, 할당된 작업 실행, 결과 영속화·보고 | [AgentService](../../agent-go/internal/application/agent_service.go) |
| HAProxy | 쓰기·읽기 엔드포인트의 TCP 연결 전달 | [라우팅 구현](../../agent-go/internal/infra/routing) |
| Metadata MySQL | 정책·관측·Job·Task·토폴로지 저장 | [HAObservationStore](../../src/main/java/com/dbfleetops/ha/application/HAObservationStore.java) |

논리 DB와 물리 인스턴스를 구분한다. `ManagedDatabase`는 서비스 DB와 운영 이력을 연결하고, `DatabaseInstance`는 MySQL 프로세스의 식별과 수명주기를 나타낸다. 승격과 Fencing은 물리 인스턴스에 작용한다. 같은 MySQL의 여러 스키마를 각각 독립된 HA 노드로 취급해서는 안 된다. 호스트별 Agent 구조는 존재하지만 현재 전환 Handler는 원본과 후보가 같은 관리 호스트에 있어야 실행한다.

## Agent 실행 구조

관측을 일반 Task 처리와 분리한 이유는 백업이 오래 걸려도 DB 상태 수집이 멈추지 않게 하기 위해서다. Heartbeat는 Agent의 생존 신호일 뿐 MySQL 정상 여부를 의미하지 않는다.

```mermaid
flowchart TB
    Main[Go Agent main / context] --> HB[Heartbeat goroutine]
    Main --> IM[InstanceMonitor: SQL·서버 신원]
    Main --> HM[HAMonitor: 관리 경로 probe]
    Main --> RM[ReplicationMonitor: GTID·Applier·readiness]
    Main --> TM[TelemetryMonitor: CPU·메모리·I/O]
    Main --> Task[Task polling: 순차 실행]
    Task --> Lease[Task별 Lease 갱신 goroutine]
    Task --> Executor[ManagedOperationExecutor]
    Executor --> Journal[(로컬 실행 기록)]
    Executor --> Handler[TransitionHandler / Replica / Backup]
    HM --> Report[API 보고 → Metadata 저장]
    RM --> Report
    TM --> Report
    Handler --> Runtime[Docker·MySQL 명령]
```

[main.go](../../agent-go/cmd/db-fleet-agent/main.go)에서 의존성을 조립한다. `AgentService.Run`은 Heartbeat·인스턴스·HA·복제·보호 루프를 별도 goroutine으로 실행한다. Telemetry는 main에서 별도로 시작한다. 각 관측은 timeout과 context를 사용한다. goroutine 분리는 실행 대기를 분리하지만 호스트 CPU·메모리·디스크까지 격리하지는 않는다. [HAMonitor](../../agent-go/internal/application/ha_monitor.go)는 대상 조회와 보고에 각각 시간 제한을 두고, 한 호스트에서 동시에 최대 네 개의 probe를 실행한다.

**분리된 것은 관측이며 모든 관리 명령의 실행 대기까지 분리된 것은 아니다.** `PollAndHandleTask`는 Task 하나를 동기적으로 실행한다. Fencing도 `MYSQL_TRANSITION` Task의 Handler 내부에서 수행된다. 따라서 현재 구현에 백업을 선점하는 별도 HA 전용 실행 큐가 있다고 설명할 수 없다. 고부하·장시간 작업에서의 전환 대기 시간은 추가 검증 항목이다.

[ManagedOperationExecutor](../../agent-go/internal/application/managed_operation_executor.go)는 실행 시도와 결과를 로컬에 기록한다. 완료 보고 응답을 잃었을 때 저장된 결과를 다시 보내는 것과 실제 변경 명령을 다시 실행하는 것을 구분한다. Lease 만료나 context 취소는 이미 전달된 SQL·Docker 명령의 취소를 보장하지 않는다. 그래서 결과가 불명확하면 실제 상태와 기록을 대조한다.

## 장애 판정

한 경로의 실패를 DB 장애로 오인하지 않도록 세 경로를 관측한다.

| 경로 | 확인 대상 | 구분하려는 장애 |
|---|---|---|
| SERVICE | HAProxy를 거친 Primary SQL 접속 | 애플리케이션 접속 경로 장애 |
| DIRECT | Proxy를 우회한 Primary SQL 접속 | Proxy 장애와 DB 데이터 경로 장애의 차이 |
| MANAGEMENT | Agent의 관리 경로에서 MySQL 확인 | 데이터 네트워크와 관리 경로의 차이 |

`FailoverPolicy`는 먼저 누락·만료·대상 불일치를 확인한다. 하나라도 현재 상태를 판단할 수 없으면 `UNKNOWN`으로 자동 전환을 금지한다. 서비스 경로만 연속 실패하고 직접·관리 경로는 성공하면 라우팅 장애로 분류한다. 서비스와 직접 경로가 모두 연속 실패하면 장애를 확정하고, 자동 Failover가 활성화되어 있을 때 전환 Job을 요청한다. 관리 경로의 관측 자체는 유효해야 하지만 반드시 성공이어야 하는 것은 아니다.

API와 Worker는 별도 프로세스이므로 메모리만으로 관측을 공유할 수 없다. `HAObservationStore`는 Primary ID·서버 UUID·컨테이너 ID·토폴로지와 정책 버전·유효시간을 함께 저장한다. Worker는 현재 대상과 일치하는 관측만 읽는다. 이 검증 없이 마지막 `HEALTHY` 문자열만 재사용하면 교체된 Primary를 과거 결과로 정상 판정할 수 있다.

## Primary 선정

여기서 선출은 분산 노드의 투표가 아니라 **단일 Controller의 승격 후보 선정**을 의미한다. Replica가 과반수 투표로 Primary를 정하거나 etcd에서 리더를 선출하지 않는다. 클러스터 잠금과 장애 사건의 유일성 제약은 중복 작업을 막지만 분산 합의나 물리적 쓰기 차단을 대체하지 않는다.

| 전략 | Controller의 후보 선정 | Agent의 최종 검사 |
|---|---|---|
| 무손실 우선 (`LOSSLESS`) | `READY`·`CATCHING_UP` 후보 중 instance ID 오름차순 첫 후보 | 원본 쓰기 차단 후 최종 GTID, 후보 적용 완료, 스키마·데이터 일치, Fencing |
| 가용성 우선 (`BEST_EFFORT`) | 현재 후보 모두의 신원·관측을 확인하고, 각 후보의 executed·received GTID 합집합을 모두 포함하는 후보 선택. 동률이면 ID 순 | 원본이 실제 종료되었다면 Fencing, seed 출처, Relay Log 적용, 후보 간 GTID 관계 재검증. 원본이 실행 중이면 기존 무손실 경로 수행 |

GTID는 UUID와 트랜잭션 번호 구간의 집합이다. 마지막 번호가 큰 후보가 항상 더 최신인 것은 아니다. 예를 들어 A의 집합에만 있는 트랜잭션과 B의 집합에만 있는 트랜잭션이 있으면 한 후보가 다른 후보를 완전히 포함하지 못한다. 가용성 우선에서는 이런 분기를 자동 병합하지 않고 중단한다. 확인되지 않은 후보를 조용히 제외해 전체 후보를 비교한 것처럼 처리하지도 않는다.

무손실 우선은 최신성 순위를 매기는 알고리즘이 아니다. 선택된 후보가 제한 시간에 따라잡지 못하면 전환을 중단할 수 있다. 이 동작을 ‘가장 최신 Replica 자동 선택’이라고 표현하지 않는다. 구현은 [TransitionService](../../src/main/java/com/dbfleetops/ha/application/TransitionService.java)와 [FailoverCandidateSelector](../../src/main/java/com/dbfleetops/ha/application/FailoverCandidateSelector.java)에 있다.

## Fencing과 승격

Fencing은 기존 Primary가 더 이상 쓰기를 처리하지 못하도록 차단하는 절차다. Proxy에서 기존 노드를 제거하는 것만으로는 직접 접속과 기존 연결을 차단하지 못하므로 충분하지 않다.

```mermaid
sequenceDiagram
    participant C as Controller
    participant A as Go Agent
    participant P as 기존 Primary
    participant R as 후보 Replica
    participant D as Docker
    participant H as HAProxy
    C->>A: 대상·정책을 고정한 전환 Task
    A->>P: 진행 쓰기 종료 대기·super_read_only 설정
    A->>P: 최종 GTID·스키마·데이터 조회
    A->>R: 최종 GTID 적용 대기·데이터 비교
    A->>D: 기존 Primary restart=no·stop
    A->>D: exited·restart=no 재확인
    A->>P: SQL 실행 불가 확인
    A->>R: 복제 분리·쓰기 활성화
    A->>H: 서비스 라우팅 변경
    A->>H: 서비스 접속점에서 실제 commit 확인
    A->>C: 단계별 시각·검사 결과 보고
```

이 그림은 원본에 관리 접속이 가능한 무손실 경로다. [transition.go](../../agent-go/internal/infra/replication/transition.go)의 `fence`는 소유권을 확인한 컨테이너의 재시작 정책을 해제하고 중지한 뒤, 실제 종료 상태와 SQL 실행 불가를 확인한다. Docker에 접근하지 못하면 차단 성공을 추정하지 않는다. 이 방식은 같은 Docker 호스트의 컨테이너 Fencing이며, 장애 난 물리 서버의 전원을 외부에서 끊는 STONITH 검증과는 다르다.

원본이 종료된 가용성 우선 경로는 [transition_best_effort.go](../../agent-go/internal/infra/replication/transition_best_effort.go)에서 처리한다. 최종 GTID를 조회할 수 없으므로 ‘무손실’을 기록하지 않는다. 수신한 Relay Log를 적용하고 후보를 비교해도, 어느 Replica에도 전달되지 않은 커밋까지 복구할 수는 없다.

기존 쓰기 트랜잭션 종료 대기는 최대 30초다. 이후 첫 쓰기 차단부터 서비스 commit 검증까지 별도의 총 30초 실행 예산을 적용한다. 이는 장애 감지부터 시작하는 전체 RTO가 아니다. 기한 초과 후 이미 전달된 명령의 결과가 불명확하면 자동 원복 대신 점검이 필요하다.

## 완료 판정

후보 승격, 서비스 재개, 후속 데이터 보호를 별도로 판정한다. 서비스 엔드포인트에서 커밋을 확인한 뒤에야 서비스 재개로 처리한다. 새 Primary의 백업과 필요한 Replica 보충은 그 이후의 작업이다. 이전 백업 미완료가 모든 읽기 증감 작업을 영구 차단하지 않도록 현재 자동 확장에서는 해당 조건을 분리했다.

[transition_reconcile.go](../../agent-go/internal/infra/replication/transition_reconcile.go)는 응답 유실 뒤 기존 Primary 차단, 후보 상태, 라우팅과 기존 검증 커밋을 읽어서 대조한다. 성공을 확인하기 위한 새 INSERT나 승격을 무조건 재실행하지 않는다. 이 방식의 목적은 실패를 숨기는 것이 아니라 ‘실패’, ‘완료’, ‘확인 불가’를 구분하는 것이다.

설계 선택의 근거는 [호스트별 Agent와 Docker](../adr/0012-host-agent-docker-platform.md), [전환 전략](../adr/0020-configurable-failover-strategy.md), [영속 실행 결과](../adr/0014-operation-admission-and-durable-results.md)에 기록되어 있다.
