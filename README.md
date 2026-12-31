# DB FleetOps

DB FleetOps는 MySQL의 장애 감지, Failover, 읽기 Replica 자동 확장, 백업과 시점 복구를 연결하는 DB 운영지원 플랫폼이다. **장애를 관측한 뒤 실제 서비스가 재개되는지, 읽기 부하가 새 Replica로 전달되는지, 잘못된 데이터 변경에서 복구할 수 있는지**를 Docker 환경에서 검증하기 위해 개발했다.

컨테이너가 실행 중이거나 작업이 성공으로 표시되는 것만으로는 운영 상태를 판단할 수 없다. 새 Primary에 실제로 커밋할 수 있어야 Failover가 완료되고, 동기화된 Replica가 실제 조회를 처리해야 읽기 확장이 완료된다. 모의 테스트와 SQL Editor는 이 결과를 확인하기 위한 부하 생성·데이터 조회 수단이다.

## 검증한 문제

| 상황 | 확인하려는 것 | 확인한 결과와 한계 |
|---|---|---|
| Primary의 데이터 접속 경로 장애 | 관측만으로 전환이 시작되고 기존 Primary가 차단되는가 | 자동 전환 후 같은 서비스 엔드포인트에서 새 쓰기를 확인했다. 동일 Docker 호스트 실험이다. |
| Primary 컨테이너 종료 | 데이터 보존과 가용성 정책이 다르게 작동하는가 | 무손실 우선은 중단했고, 가용성 우선은 Fencing·후보 검증 후 서비스를 재개했다. 후자의 유실량은 확인하지 못했다. |
| Replica의 지속적인 읽기 부하 | 외부 계측 연동 없이 증설·동기화·라우팅이 이어지는가 | Agent 관측으로 읽기 가능 Replica가 1대에서 2대로 늘고 새 노드의 조회 응답을 확인했다. 일반적인 처리량 개선을 입증한 것은 아니다. |
| 잘못된 DELETE | 복제에도 전파된 손상을 과거 시점으로 복구할 수 있는가 | 별도 복구본을 검증하고 승인 후 전환했다. 삭제 전 데이터와 전환 후 신규 쓰기를 확인했다. |
| 명령 완료 후 응답 유실 | 같은 변경을 중복 실행하지 않는가 | 실행 기록과 실제 상태를 대조했다. 근거가 없으면 성공 처리나 무조건 재실행을 하지 않는다. |

실험의 목적, 절차, 결과, 실패 원인과 해석은 **[HA/DR 실험 기록](docs/ha/experiments.md)**에 정리했다. 현재 코드의 책임과 실행 순서는 [HA 아키텍처](docs/ha/architecture.md), 확장 조건과 관측 해석은 [읽기 확장](docs/ha/read-scaling.md)에서 설명한다.

## 아키텍처

```mermaid
flowchart LR
    UI[Vue 운영 콘솔] --> API[Spring Boot API]
    API --> Meta[(Metadata MySQL)]
    Worker[Worker / HA Controller] --> Meta
    Agent[호스트별 Go Agent] -->|관측·Task 수신·결과 보고| API
    Agent -->|생성·Fencing·복제 설정| Docker[Docker / MySQL]
    App[애플리케이션·모의 부하] --> Proxy[HAProxy]
    Proxy -->|쓰기| Primary[(Primary)]
    Proxy -->|읽기| Replica[(Replica)]
    Primary -->|GTID 비동기 복제| Replica
```

API는 정책과 요청을 저장하고 Worker는 관측에 따른 판단과 작업 조정을 수행한다. Go Agent는 호스트의 Docker와 MySQL을 관측하고 명령을 실행한다. Compose는 플랫폼을 기동하며, 관리 MySQL·Replica·복구본은 FleetOps가 Docker API/CLI로 생성한다. DB마다 Compose 파일을 복제하는 구조가 아니다.

현재 HA는 **단일 FleetOps Controller의 후보 선정과 Docker Fencing**으로 구성된다. MySQL Group Replication, Raft/etcd 기반 합의, Kubernetes Operator를 구현한 것으로 설명하지 않는다. 검증 환경은 Mac 한 대의 Docker이며, 물리 호스트 전체 장애·원격지 DR·제어부 다중화는 검증하지 않았다. 제어부 중단 시 읽기 readiness 확인도 영향을 받으므로 데이터 경로가 API를 경유하지 않는다는 사실을 제어부 장애 내성으로 해석해서는 안 된다.

## 실제 관측

![읽기 부하가 Replica에서 관측된 실제 토폴로지](docs/images/ha/replica-load.png)

사용자가 제공한 실제 실험 화면이다. Replica CPU는 25.4%, Primary는 0.7%로 표시된다. 이 장면은 Replica에서 부하가 관측된다는 근거이며, 증설 성공이나 처리량 개선의 증거는 아니다. Disk Read가 0이어도 메모리에 있는 데이터를 읽고 연산할 수 있다. CPU 표시와 자동 확장 임계값의 단위 차이는 [읽기 확장](docs/ha/read-scaling.md#관측-해석)에서 설명한다.

## 문서

| 읽으려는 내용 | 문서 |
|---|---|
| 왜 만들었고 무엇을 검증했는가 | [HA/DR 실험 기록](docs/ha/experiments.md) |
| Agent와 Controller가 HA를 어떻게 수행하는가 | [HA 아키텍처](docs/ha/architecture.md) |
| 부하를 어떻게 판단하고 Replica를 증감하는가 | [읽기 확장](docs/ha/read-scaling.md) |
| 기록된 결과의 출처와 검증 범위 | [실험 증거](docs/evidence/ha/README.md) |
| 설계 대안과 선택 이유 | [ADR](docs/adr/README.md) |
| 기동·중지·제어부 복원 절차 | [운영 절차](scripts/platform/README.md) |
| 백업·PITR API | [복구 API](docs/api/recovery-api.md) |
| 초기 성능 진단과 작업 실행 실험 | [문서 목록](docs/README.md) |

## 로컬 실행

기존 환경은 기존 암호화 키를 유지한다. 최초 환경의 키 설정과 배포 조건은 [배포 문서](docs/9-DB-FleetOps-배포와-관측성.md), 자원 예산과 관리 DB 생성 절차는 [운영 절차](scripts/platform/README.md)를 따른다.

```sh
./gradlew bootJar
docker compose up --build -d
npm --prefix db-fleetops-console ci
npm --prefix db-fleetops-console run dev
```

운영 콘솔은 `http://localhost:5173`, API는 `http://localhost:8080`, Worker는 `http://localhost:8081`이다. 데이터 보존 중지는 `docker compose stop`으로 수행한다. 동적으로 생성된 관리 DB는 별도 자원이므로 Compose 종료와 전체 자원 삭제를 같은 동작으로 취급하지 않는다.

## 검증 코드

```sh
./gradlew test
go -C agent-go test ./...
npm --prefix db-fleetops-console run build
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*TransitionAcceptanceTest'
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*ReadScalingAcceptanceTest'
```

마지막 두 명령은 실제 Docker·MySQL을 기동하는 수용 테스트다. 단위 테스트 통과와 실제 장애 실험을 구분한다. [실험 기록](docs/ha/experiments.md#검증-범위)에는 실제 실행으로 확인한 항목과 아직 확인하지 않은 항목을 명시했다.
