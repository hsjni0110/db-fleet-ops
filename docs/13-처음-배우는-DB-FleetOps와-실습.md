# 처음 배우는 DB FleetOps와 직접 해보는 실습

DB FleetOps는 **데이터베이스를 만들고, 살펴보고, 백업하고, 문제가 생겼을 때 안전하게 복구하도록 돕는 도구**입니다. 데이터베이스는 주문이나 결제처럼 잊어버리면 안 되는 내용을 저장하는 전자 장부라고 생각하면 됩니다.

이 문서는 먼저 가게의 주문 장부로 구조를 설명합니다. 그다음 저장된 결과를 확인하고, 실제 Docker 실험을 실행하고, 마지막으로 화면에서 작은 DB를 직접 만들어 봅니다. 코드를 모두 이해하지 않아도 순서대로 따라갈 수 있습니다.

## 1. 무엇을 해결하려고 만들었나요? — 육하원칙

가게에서 주문 장부를 컴퓨터 한 대에 보관한다고 생각해 봅시다. 컴퓨터가 느려질 수도 있고, 고장 날 수도 있습니다. 사람이 실수로 주문을 지울 수도 있습니다. 문제마다 해결 방법이 다릅니다.

| 질문 | 쉬운 설명 | 이 프로젝트에서 하는 일 |
|---|---|---|
| 누가 사용하나요? | 가게의 장부를 책임지는 사람입니다. | DB 운영자와 개발자가 사용합니다. 일반 고객은 FleetOps 화면을 거치지 않습니다. |
| 언제 사용하나요? | 장부를 처음 만들 때부터 문제가 생기고 다시 정상화될 때까지입니다. | DB 구축, 상태 확인, 백업, 복구, 장애 전환, 정리에 사용합니다. |
| 어디서 실행하나요? | 관리실과 장부가 놓인 현장에서 나누어 일합니다. | 중앙 FleetOps와 호스트별 Agent가 협력합니다. 현재 실험의 실제 컴퓨터는 Mac 한 대입니다. |
| 무엇을 관리하나요? | 장부뿐 아니라 사본, 보관함, 누가 무슨 일을 했는지도 관리합니다. | MySQL, 복제 사본, 백업·변경 기록, 작업 이력, 자원 예산을 관리합니다. |
| 어떻게 처리하나요? | 요청을 기록하고, 담당자가 실행하고, 결과를 검사합니다. | 콘솔 → API → Job/Task → Agent → 실제 DB 순서로 작업하고 상태를 다시 확인합니다. |
| 왜 이렇게 하나요? | “복구했다고 들었다”와 “주문이 실제로 돌아왔다”는 다르기 때문입니다. | 성공 표시뿐 아니라 실제 데이터, 접속 경로, 다음 백업까지 확인하기 위해서입니다. |

처음에는 “왜 DB가 느린가?”, “어느 시점으로 복구할까?”를 돕는 도구였습니다. 지금은 **DB의 시작부터 전환 이후의 보호까지 연결하는 운영지원 플랫폼**으로 확장했습니다.

## 2. 낯선 이름을 먼저 풀어봅시다

| 이름 | 장부에 빗대면 | 실제 뜻 |
|---|---|---|
| MySQL | 전자 장부를 관리하는 프로그램 | 데이터를 저장하고 조회하는 DB 프로그램 |
| Primary | 새 주문을 적는 원본 장부 | 쓰기를 처리하는 현재 DB |
| Replica | 원본 내용을 따라 적는 사본 | 복제를 통해 변경을 받는 별도 DB. 준비되면 읽기에 사용 |
| 백업 | 특정 시점에 찍어 보관한 장부 사진 | 나중에 복원할 수 있도록 저장한 파일 |
| Binlog | 사진을 찍은 뒤 바뀐 내용의 기록 | MySQL의 변경 기록. 백업 이후 특정 시점까지 복구할 때 사용 |
| PITR | 어제 사진에 오전 변경만 더해 점심 전 장부 만들기 | 원하는 시점까지 데이터를 복구하는 작업 |
| HA | 원본 장부를 쓸 수 없을 때 안전한 사본으로 업무 이어가기 | 장애 후 서비스 접속 대상을 전환하는 기능 |
| Fencing | 이전 담당자가 더는 원본을 고치지 못하게 하기 | 기존 Primary의 쓰기를 차단하는 조치 |
| GTID | 변경 내역마다 붙인 고유 번호 | 어떤 트랜잭션을 실행했는지 비교하는 식별자. 마지막 숫자 하나만 비교하지 않음 |
| SQL | 장부를 읽거나 고치라는 지시문 | `SELECT`는 조회, `INSERT`는 추가, `DELETE`는 삭제 |
| UUID | 장부마다 붙인 겹치지 않는 이름표 | 실제 서버나 자원을 구분하는 고유 식별자 |
| 포트 | 같은 건물의 서로 다른 출입문 번호 | 같은 컴퓨터 안에서 접속할 프로그램을 구분하는 번호 |
| GiB | 저장 공간을 재는 단위 | 약 10억 바이트. 예산은 허용 상한이며 사용량과 다름 |
| 컨테이너 / 볼륨 | 작업 공간 / 장부 보관함 | 프로그램 실행 공간 / 프로그램을 꺼도 남길 데이터 저장소 |

**Replica는 백업을 대신하지 못합니다.** 원본에서 실수로 주문을 지우면 사본에도 삭제가 전달됩니다. 고장 대응용 사본과, 실수 이전으로 돌아갈 백업·변경 기록이 모두 필요합니다.

## 3. 어떤 아키텍처인가요?

아키텍처는 “누가 어떤 일을 맡고, 서로 어떻게 연결되는가”를 뜻합니다.

```mermaid
flowchart TB
    Person["운영자"] --> UI["Vue 콘솔 · 조작 화면"]
    subgraph Control["FleetOps 관리실"]
      UI --> API["Spring Boot API · 요청 접수와 조회"]
      API --> Meta[("Metadata DB · 자산과 작업 장부")]
      Worker["Worker · 대기 작업 진행"] --> Meta
    end
    subgraph Host["DB가 실행되는 호스트 · 현재는 Mac의 Docker 환경"]
      Agent["Go Agent · 현장 관측과 명령 실행"]
      Docker["Docker · 컨테이너와 볼륨 관리"]
      Primary[("Primary · 쓰기 DB")]
      Replica[("Replica · 읽기 사본")]
      Files["백업 파일과 Binlog"]
      Copy[("격리 복구본 · 원본과 별도")]
      Proxy["HAProxy · 쓰기와 읽기 접속점"]
      Agent --> Docker
      Agent -->|"SQL로 실제 상태 확인"| Primary
      Agent --> Replica
      Agent --> Files
      Docker --> Primary
      Docker --> Replica
      Docker --> Copy
      Primary -->|"복제"| Replica
      Files -->|"복원과 변경 기록 재생"| Copy
      Proxy -->|"쓰기"| Primary
      Proxy -->|"읽기"| Replica
    end
    Agent <-->|"작업 수령 · 관측 · 결과 보고"| API
    App["주문 애플리케이션"] --> Proxy
```

화살표는 역할 관계를 보여줍니다. 백업 파일이 스스로 복원하는 것은 아니며, Agent가 실제 명령을 실행합니다.

### 관리하는 길과 주문이 다니는 길을 나눴습니다

운영자는 FleetOps에서 “백업해 주세요”라고 요청합니다. 일반 주문 애플리케이션은 HAProxy를 통해 DB에 접속합니다. 주문 한 건마다 FleetOps API를 통과시키지 않습니다.

다만 **현재 자체 HA 판단에는 FleetOps가 필요합니다.** API가 꺼져도 자동 HA가 계속된다고 보장하지 않습니다. 읽기 경로도 관측이 오래되거나 확인에 실패하면 차단될 수 있습니다. 이 구현을 MySQL Group Replication이나 Kubernetes의 자동 선출과 혼동하면 안 됩니다.

### 중앙 관리실과 현장 Agent를 나눈 이유

관리실은 “누구의 DB인지, 어떤 작업을 해야 하는지”를 기록합니다. 현장 Agent는 Docker와 MySQL에 가까운 곳에서 상태를 읽고 명령을 실행합니다. 백업처럼 오래 걸리는 작업 때문에 관측이나 생존 보고가 멈추지 않도록 실행 흐름을 나눴습니다.

Agent가 살아 있다는 보고만으로 MySQL도 정상이라고 판단하지 않습니다. **현장 직원이 출근했다고 장부 프로그램까지 정상인 것은 아니기 때문입니다.**

### Compose 파일 하나로 시작하고, 관리 DB는 필요할 때 만듭니다

루트 `docker-compose.yml`은 API·Worker·Agent·Metadata·관측 도구를 실행합니다. 운영자가 새 DB를 요청하면 Agent가 Docker를 통해 새 컨테이너와 볼륨을 만듭니다. 사본과 복구본도 같은 관리 구조를 사용합니다. DB가 늘 때마다 Compose 파일을 복사하지 않습니다.

Docker는 컨테이너를 만들고 실행합니다. **어느 DB의 데이터가 최신인지, 지금 승격해도 되는지, 복구본이 맞는지는 FleetOps가 판단해야 합니다.** 이 책임은 Kubernetes를 쓴다고 없어지지 않습니다. 현재는 호스트별 Agent와 Docker를 사용해 이 운영 규칙부터 검증합니다. [선택 근거 ADR](adr/0012-host-agent-docker-platform.md)

Mac 한 대에 MySQL 컨테이너 세 개를 만들어도 실제 컴퓨터 세 대가 되지는 않습니다. 컨테이너 장애는 실험할 수 있지만, Mac 전체가 꺼졌을 때 다른 물리 호스트에서 서비스가 살아남는 것을 증명하지는 못합니다.

## 4. 백업 버튼을 누르면 무슨 일이 생기나요?

1. **API가 요청을 기록합니다.** 예를 들어 “주문 DB 백업”이라는 Job이 생깁니다. Job은 전체 작업표입니다.
2. **Worker가 실행 단계를 진행합니다.** 덤프 생성과 복원 검증 같은 Task를 준비합니다. Task는 작업표 안의 개별 할 일입니다.
3. **Agent가 실제 명령을 실행합니다.** DB에서 백업 파일을 만들고, 별도 DB에 복원해 읽을 수 있는지 검사합니다.
4. **결과와 출처를 기록합니다.** 어느 DB에서 만든 파일인지, 어떤 변경 기록과 이어지는지 남깁니다.
5. **운영자가 확인합니다.** 파일 존재뿐 아니라 검증 결과와 복구 가능한 끝점을 봅니다.

응답이 안 왔다고 같은 명령을 바로 다시 실행하지 않습니다. 실제로는 이미 끝났을 수 있기 때문입니다. Agent의 실행 기록과 실제 자원을 확인한 뒤 판단합니다. “결제 버튼을 두 번 눌러도 돈이 두 번 빠져서는 안 된다”와 비슷한 문제입니다.

또한 “주문 서비스의 DB 번호”와 “지금 데이터를 담은 MySQL 인스턴스”를 구분합니다. 서비스가 다른 Primary로 옮겨가도 같은 DB 번호에서 이전 백업과 작업을 찾을 수 있습니다.

## 5. 장애 전환과 과거 복구는 목표가 다릅니다

| 상황 | 해야 하는 일 | 성공의 뜻 |
|---|---|---|
| DB 접속에 문제가 생김 | 실제 관측으로 장애를 확인하고, 데이터 보존·기존 쓰기 차단을 증명한 뒤 전환 | 성공 응답한 거래가 남아 있고 새 접속점에서 쓰기가 됨 |
| 사람이 주문을 잘못 지움 | 삭제 전 시점의 별도 복구본을 만들고 검증 | 삭제 전 주문이 돌아오고 잘못된 삭제가 다시 적용되지 않음 |
| 기존 Primary 상태를 확인할 수 없음 | 자동 전환을 중단하고 확인 필요 이유 표시 | 위험한 동시 쓰기를 피함. **서비스가 복구됐다는 뜻은 아님** |

현재 정책은 전환 과정에서 쓰기 중지를 최대 30초 허용합니다. 초과하면 전환을 중단하며, 부작용이 불명확하면 실제 상태 점검이 필요합니다. 이 값은 “어떤 고장도 30초 안에 복구한다”는 약속이 아닙니다.

PITR 복구본을 실제 서비스에 연결하려면 운영자가 검증 결과를 보고 명시적으로 승인·요청해야 합니다. 승인 유효시간은 10분이며, 대상·검증 근거·토폴로지 등이 달라지면 다시 확인해야 합니다. 복구 성공만으로 원본을 자동 교체하지 않습니다.

읽기 자동 확장도 실제 애플리케이션의 읽기 요청량과 지연을 관측합니다. 사본을 만들었다고 곧바로 조회를 보내지 않고, 데이터와 접속 경로가 준비된 뒤 투입합니다. 이번 범위는 **읽기 확장**입니다.

## 6. 왜 이 순서로 개발했나요?

| 단계 | 한 줄 이유 | 이후에 가능해진 일 |
|---|---|---|
| 00 · 검증 기준 | 성공·유실·중복을 구분하는 시험지가 먼저 필요합니다. | “빨리 켜졌다”와 “데이터가 맞다”를 구분 |
| 01 · 공통 기반 | 논리 DB와 실제 자원을 구분해야 다른 대상을 건드리지 않습니다. | 구축·복구가 같은 자산 모델 사용 |
| 02 · 실행 제어 | 자원이 부족하거나 실행 결과가 불명확하면 멈출 수 있어야 합니다. | 예산 제한과 중복 실행 방지 |
| 03 · 구축·관측 | 만든 DB가 실제로 사용 가능한지 알아야 합니다. | 생성 후 SQL 접속과 현재 상태 확인 |
| 04 · 보호·복구 | 돌아갈 데이터가 있어야 장애 대응을 시작할 수 있습니다. | 백업·Binlog·격리 복구 연결 |
| 05 · 사본 관리 | 믿을 수 있는 사본이 있어야 읽기와 전환에 사용할 수 있습니다. | 준비 검증 후 읽기 편입 |
| 06 · 전환 | 새 Primary와 기존 Primary의 쓰기가 충돌하지 않아야 합니다. | 관측 기반 HA와 승인 PITR 전환 |
| 07 · 읽기 확장 | 실제 수요를 알아야 필요한 만큼 사본을 늘릴 수 있습니다. | 앱 읽기 계측에 따른 자동 증설 |
| 08 · 전체 연결 | 따로 성공한 기능도 이어 실행하면 문제가 드러납니다. | 전환 이후 쓰기·다음 백업·다음 복구까지 검증 |

실제로 Step 08에서 두 문제를 찾았습니다. 옛 사본의 관측이 새 Primary의 쓰기를 다시 막던 문제와, 비밀번호를 가리는 과정에서 백업 경로·복구 계획까지 바뀌던 문제입니다. 둘 다 후속 작업이 실제로 실패하는 것을 확인하고 수정했습니다. [코드 변경과 실제 결과](plans/replication-ha/08-result.md)

## 7. 실습 A — 아무 DB도 건드리지 않고 결과 읽기

**이유:** 먼저 어떤 결과를 성공으로 판단하는지 이해합니다. Python 3만 있으면 되며 Docker 기동은 필요 없습니다.

Mac의 터미널 앱을 열고 프로젝트 폴더에서 실행합니다. 명령 블록은 위에서부터 순서대로 실행합니다. 이후 모든 명령도 별도 안내가 없으면 이 폴더 기준입니다. 저장소가 다른 위치라면 첫 줄의 경로만 바꿉니다.

```bash
cd /Users/hanseokjin/Desktop/project/db-fleetops
python3 --version

python3 scripts/platform/run_acceptance.py verify docs/experiments/platform/STEP-08/f11db86c-3da9-4500-85fb-d5dca43ab940/ha.json
python3 scripts/platform/run_acceptance.py verify docs/experiments/platform/STEP-08/f11db86c-3da9-4500-85fb-d5dca43ab940/pitr.json
python3 scripts/platform/run_acceptance.py verify docs/experiments/platform/STEP-08/f11db86c-3da9-4500-85fb-d5dca43ab940/blocked.json
```

| 파일 | 예상 결과 | 읽는 방법 |
|---|---|---|
| `ha.json` | `PASS`, `missingOrChanged: 0` | 성공 응답한 거래가 전환 뒤에도 같은 금액으로 남아 있음 |
| `pitr.json` | `PASS`, `unexpectedPitrRows: 0` | 승인 시점의 행이 복원되고 그 이후 행을 잘못 넣지 않음 |
| `blocked.json` | `BLOCKED`, `serviceRestored: false` | 위험한 전환을 막았지만 서비스 복구로 인정하지 않음 |

마지막 명령의 종료 코드 3은 의도한 차단 결과입니다. 프로그램이 고장 났다는 뜻이 아닙니다. 반대로 `INCONCLUSIVE`는 증거가 부족해 판단할 수 없다는 뜻입니다.

**성공 기준:** HA와 PITR가 서로 다른 기준으로 통과하고, BLOCKED가 복구 성공과 구분됩니다. 이것은 **저장된 과거 증거의 재계산**이며, 내 컴퓨터에서 방금 새 HA가 일어났다는 뜻은 아닙니다.

## 8. 실습 B — 실제 DB를 만들고 장애·복구를 자동으로 따라가기

**이유:** 긴 절차를 손으로 틀리게 실행하지 않고, 실제 API·MySQL·Docker로 전체 흐름을 재현합니다. 테스트는 제품 코드를 호출해 일을 시키고, 결과가 맞는지 확인하는 자동 실습 도우미입니다.

준비물은 실행 중인 Docker와 Compose 플러그인, Java 21, Go 1.24 이상, Python 3입니다. Gradle이 Go 테스트 실행 파일도 만들기 때문에 로컬 Go가 필요합니다. 처음에는 이미지를 내려받을 인터넷 연결이 필요합니다. 테스트가 한 번에 여러 DB를 만들므로 Docker에 충분한 자원을 배정해야 합니다. 전체 수명 테스트의 예약 예산은 CPU 8·메모리 8GiB·디스크 128GiB입니다. 실제 사용량이나 하드웨어 최소 사양을 측정한 숫자는 아닙니다. 부족한 환경에서는 실습 A부터 진행합니다.

```bash
docker info
docker compose version
java -version
go version
python3 --version

./gradlew platformAcceptanceTest \
  --tests com.dbfleetops.failure.platform.PlatformLifecycleAcceptanceTest \
  --tests com.dbfleetops.failure.platform.OperationSafetyAcceptanceTest
```

이 실습을 위해 기본 `docker compose up`을 먼저 할 필요는 없습니다. Testcontainers가 별도 네트워크와 테스트 자산을 준비합니다. 기존 운영 DB를 대상으로 장애를 주입하지 않습니다. 최초 다운로드 시간은 환경마다 다르며, 기록된 최종 실행은 약 9분 27초였습니다.

테스트 이름 옆의 `PASSED`를 보면서 다음 일을 확인합니다.

| 자동 실습의 장면 | 실제로 확인하는 것 |
|---|---|
| DB 구축과 관측 | 컨테이너 존재뿐 아니라 실제 SQL 접속 |
| Proxy 장애·Primary 확인 불가 | 불필요하거나 위험한 승격 차단 |
| 관측 기반 HA | 직접 전환 API를 호출하지 않아도 관측에 따라 작업 시작 |
| 승인 PITR | 잘못 지운 데이터 복구, 이후 새 쓰기 성공 |
| 수집기 재시작 | 복구 가능 끝점을 과장하지 않고 그 시점으로 실제 복원 |
| 제어부 복원 | Metadata·Agent 파일·키를 복원하고 기존 자산을 재사용 |
| 외부 DB와 정리 | 외부 소유권 보존, 복구가 참조하는 백업 삭제 거절 |

결과를 엽니다.

```bash
open build/reports/tests/platformAcceptanceTest/index.html
```

**성공 기준:** 전체 수명 16개와 안전성 7개, 총 23개가 통과하고 실패·건너뜀(skip)이 없어야 합니다. `BUILD SUCCESSFUL`만 보지 말고 실행된 테스트 수도 확인합니다. 원시 자료는 `build/reports/platform/step08/` 아래 새 실행 ID 폴더에 있습니다.

읽기 자동 확장도 직접 실행하려면 다음을 별도로 실행합니다. 사본 수만 바꾸는 테스트가 아니라 실제 읽기 계측을 보내고 새 사본에서 조회합니다. 같은 Gradle 테스트를 동시에 두 터미널에서 실행하지 않습니다.

```bash
./gradlew platformAcceptanceTest --tests com.dbfleetops.failure.platform.ReadScalingAcceptanceTest
```

**성공 기준:** 테스트 1개 통과, `build/reports/platform/step07-read-scaling.json`의 `newReplicaServedReads`가 `true`입니다. 보고서의 `ready`가 1에서 2로 바뀌고, 새 사본이 실제 읽기를 처리합니다. 같은 Mac에서 처리량이 빨라진다는 보장은 아닙니다.

자동 실습은 종료 시 자신이 만든 테스트 자원을 정리합니다. 중간에 프로세스를 강제 종료하면 자원이 남을 수 있습니다. 그때는 테스트가 만든 대상을 확인해서 정리하고, 전체 Docker 자원을 일괄 삭제하지 않습니다.

## 9. 실습 C — 화면에서 내 주문 DB를 만들고 복구하기

**이유:** 버튼을 눌렀을 때 작업 기록과 실제 데이터가 어떻게 연결되는지 직접 봅니다. 아래 예시는 새로 만드는 `fleetops_learning` DB의 가짜 주문 두 건만 사용합니다.

### C-1. 관리실 기동

실습 B의 준비물에 Node.js와 npm이 추가로 필요합니다. 콘솔의 현재 lockfile 기준 Node 요구사항은 `^20.19.0 || >=22.12.0`입니다.

처음 설치라면 프로젝트 루트의 `.env`에 암호화 키를 넣어야 합니다. 이 키는 FleetOps가 저장한 DB 비밀번호를 다시 읽는 데 사용합니다. **기존 환경에 키가 있으면 그대로 사용합니다.** 다음 코드는 `.env`가 없는 새 설치에서만 파일을 만들며, 기존 파일을 덮어쓰지 않습니다.

```bash
python3 - <<'PY'
from pathlib import Path
import base64, os

path = Path('.env')
if path.exists():
    print('기존 .env 유지: 기존 암호화 키 설정을 확인하세요.')
else:
    key = base64.b64encode(os.urandom(32)).decode()
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w') as file:
        file.write('DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY=' + key + '\n')
    print('새 설치용 .env 생성 완료. 키를 별도로 안전하게 보관하세요.')
PY
```

기존 `.env`에 키가 없다면 이전 배포의 키부터 찾습니다. 이전 데이터를 쓰면서 새 키로 바꾸면 저장된 비밀번호를 읽을 수 없습니다. 터미널에 같은 이름의 환경변수가 설정돼 있으면 `.env`보다 우선하므로, `.env`를 쓰기로 했다면 `unset DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY`를 실행합니다. 자세한 설명은 [배포 문서](9-DB-FleetOps-배포와-관측성.md#4-docker-compose-실행)에 있습니다.

```bash
./gradlew bootJar
docker compose up --build -d
./scripts/smoke-test-compose.sh
npm --prefix db-fleetops-console ci
npm --prefix db-fleetops-console run dev -- --port 5173 --strictPort
```

마지막 명령은 콘솔 서버이므로 터미널을 열어 둡니다. 다른 명령은 새 터미널에서 실행합니다. 브라우저에서 <http://localhost:5173>을 엽니다.

**성공 기준:** smoke test 성공, 콘솔의 `실행기 목록`에 Agent가 보입니다. 실험용 `target-mysql`은 이번 실습에 필요 없습니다. 설정된 기본 포트는 로컬 실습용이며 외부 공개 서비스로 배포하는 절차가 아닙니다.

### C-2. 빈 장부 만들기

`데이터베이스 목록` → `FleetOps 관리형 DB` → **새 MySQL 구축**을 누릅니다.

| 입력 | 실습 값 또는 행동 |
|---|---|
| 호스트 | 표시된 Agent의 Docker 호스트 선택 |
| CPU / 메모리 / 디스크 예산 | 새 실습 호스트에서 여유가 있을 때 예: 4 / 4GiB / 80GiB → `예산 저장` |
| 검증된 프로필 | `mysql-8.4.13` |
| 업무 스키마 | `fleetops_learning` |
| 서비스 계정 | `learning_app` |
| 서비스 비밀번호 | 직접 정한 12~128자 값. 나중에 접속할 때 필요하므로 보관 |

예산은 “FleetOps가 추가로 만들어도 되는 최대 몫”입니다. API·Metadata 등이 쓰는 자원은 별도로 남겨 둡니다. 기존 자산이 있는 호스트의 예산을 위 예시 값으로 무작정 바꾸지 않습니다. 예산을 저장한다고 실제 메모리나 디스크가 늘어나지도 않습니다.

**DB 구축 요청** 후 `초기 검증 완료`를 기다립니다. 표의 `DB #번호`와 `Job #번호`, Docker 접속점, Mac 접속점을 적어 둡니다. DB 상세에서 현재 SQL 관측도 확인합니다.

**성공 기준:** 구축 Job 성공, 물리 UUID 표시, 현재 DB 관측 정상입니다. `구축 중`이나 Agent 생존만으로 성공이라고 판단하지 않습니다.

### C-3. 가짜 주문 두 건 넣기

서비스 계정은 조회·입력·수정·삭제용이며 테이블 생성 권한은 없습니다. 이번 실습에서는 새 DB 컨테이너 안의 관리 계정으로 **실습 테이블만** 준비합니다. 관리 비밀번호를 터미널에 출력하지 않습니다.

새 터미널에서 프로젝트 폴더로 이동합니다. 아래 변수에는 C-2 화면의 **Docker 접속점에서 `:3306` 앞부분**을 복사합니다. 예시의 `실제값으로교체`를 그대로 실행하지 않습니다.

```bash
export FLEETOPS_LAB_CONTAINER='fleetops-db-실제값으로교체'
docker inspect --format '{{.Name}}' "$FLEETOPS_LAB_CONTAINER"

lab_sql() {
  docker exec -i "$FLEETOPS_LAB_CONTAINER" sh -c \
    'export MYSQL_PWD="$(cat /run/fleetops-root)"; exec mysql -uroot --batch --default-character-set=utf8mb4 fleetops_learning'
}

lab_sql <<'SQL'
CREATE TABLE lesson_orders (
    id INT PRIMARY KEY,
    item VARCHAR(50) NOT NULL,
    amount INT NOT NULL
);
INSERT INTO lesson_orders VALUES (1, '연필', 1000), (2, '공책', 2000);
SELECT * FROM lesson_orders ORDER BY id;
SQL
```

**성공 기준:** 연필 1,000원과 공책 2,000원, 두 행이 보입니다. 같은 실습을 반복해 “테이블이 이미 있음”이 나오면 기존 내용을 확인합니다. 다른 DB를 지워서 해결하지 않습니다.

### C-4. 돌아갈 지점 확보하기

DB 상세의 `정기 백업·Binlog 보호`를 켭니다. 백업 주기는 `3600`초, 보존 기간은 `7`일로 두고 **보호 정책 저장**을 누릅니다.

첫 백업과 별도 복원 검증이 끝날 때까지 기다립니다. `확정 구간 사용 가능`이 표시되면 `끝점` 시각을 복사해 둡니다. 이 시각을 **T**라고 부르겠습니다. 아직 `미확정`이라면 다음 단계로 가지 않습니다.

**성공 기준:** 백업·검증 성공, 사용 가능한 확정 끝점 T가 있습니다. 파일 크기가 보이는 것만으로 충분하지 않습니다.

### C-5. 실수로 공책 주문을 지워보기

T를 기록한 뒤 잠시 기다려 삭제 시각을 분리합니다. C-3에서 사용한 같은 터미널에서 실행합니다.

```bash
sleep 2
lab_sql <<'SQL'
DELETE FROM lesson_orders WHERE id = 2;
SELECT * FROM lesson_orders ORDER BY id;
SQL
```

**성공 기준:** 원본에는 연필 한 행만 남습니다. 이 삭제는 새로 만든 실습용 DB의 공책 주문 한 건만 대상으로 합니다.

### C-6. 삭제 전 장부를 옆에 다시 만들기

1. DB 상세의 **격리 복구와 검증**으로 이동합니다. 직접 주소는 `http://localhost:5173/jobs/recovery/DB번호`입니다. `DB번호`는 C-2의 숫자로 바꿉니다.
2. `복구 시각`에 **T**를 넣습니다. 화면 입력은 표시된 시간대 기준입니다. 복사한 끝점이 `Z`로 끝나면 UTC이므로 한국 시간과 혼동하지 않습니다. 예를 들어 `05:00:00Z`는 같은 날 한국 시간 `14:00:00`입니다. 복구 가능 구간 안인지 확인합니다.
3. **계획 확인**을 누릅니다. `lesson_orders`의 행 수 기대값이 `2`인지 확인합니다. 삭제 이후 시각을 골라 기대값이 `1`이면 실행하지 말고 T를 다시 확인합니다.
4. 계획의 확인 항목을 읽고 체크한 뒤 **복구 실행**을 누릅니다. 원본을 덮어쓰지 않는 별도 인스턴스 복구입니다.
5. 결과에서 행 수 `2`, 검증 `통과`를 확인합니다. 아래 **복구 명세**에서 `복구 인스턴스` ID도 확인합니다.

복구된 실제 행까지 보고 싶다면 그 ID를 넣습니다. 일반 격리 복구본은 외부 네트워크에 노출하지 않으며 아래 명령은 Docker 내부에서 조회합니다.

```bash
export FLEETOPS_RECOVERY_ID='복구명세의-ID로교체'
docker exec "fleetops-recovery-$FLEETOPS_RECOVERY_ID" \
  mysql -uroot --batch fleetops_learning \
  -e 'SELECT * FROM lesson_orders ORDER BY id;'

lab_sql <<'SQL'
SELECT * FROM lesson_orders ORDER BY id;
SQL
```

**성공 기준:** 복구본에는 두 주문이 있고, 원본에는 연필 한 주문만 있습니다. “별도 복구본에 공책 주문을 되살렸으며 원본은 건드리지 않았다”는 뜻입니다. 이번 손 실습은 여기까지이며, 실제 서비스 전환은 하지 않습니다. 승인 PITR 서비스 전환과 이후 보호 재개는 실습 B에서 따로 검증합니다.

### C-7. 보존하면서 마치기

콘솔을 실행한 터미널에서 `Ctrl+C`를 누릅니다. 다음 명령은 관리실 구성요소를 일시 중지합니다.

```bash
docker compose stop
```

**동적으로 만든 관리 DB·복구본은 이 명령으로 함께 꺼지지 않습니다.** 다음 실습을 위해 보존할 수 있습니다. 관리형 원본을 정리하려면 먼저 보호 정책을 끄고 진행 중 작업을 확인한 뒤, 해당 DB의 **볼륨 보존 정리**를 사용합니다. 참조나 역할 때문에 차단되면 이유를 확인합니다. 복구본은 별도 자산이며, 복구 화면의 참조 해제는 컨테이너 삭제와 다릅니다.

`docker compose down -v`나 전체 Docker 정리 명령을 복사해 실행하지 않습니다. 제어부 기록만 지우고 관리 DB를 남기거나 필요한 데이터를 잃을 수 있습니다. 보존·정리와 제어부 복원은 [운영 절차](../scripts/platform/README.md)에 따릅니다. 재개는 `docker compose start`와 콘솔의 `npm ... run dev`입니다.

## 10. 막혔을 때 어디를 볼까요?

| 보이는 현상 | 먼저 확인할 것 |
|---|---|
| `Cannot connect to Docker` | Docker 실행 상태. `docker info`부터 성공해야 함 |
| 콘솔은 열리는데 API 오류 | `docker compose ps`, `curl http://localhost:8080/actuator/health`, 콘솔 주소가 `localhost:5173`인지 확인 |
| 구축이 예산 부족으로 차단 | 선택한 호스트의 예산·이미 예약된 자원. 무작정 재시도하지 않음 |
| 초기 검증 완료인데 현재 상태가 불명 | Agent와 실제 SQL 관측 시각, DB 상세의 이유 확인 |
| 백업 끝점이 미확정 | 백업 Job, 검증 결과, Binlog 수집 상태. 아직 그 시점으로 복구 가능하다고 간주하지 않음 |
| 복구 결과가 `STALE` | 원본·백업·규칙 등이 계획 후 바뀌었는지 확인하고 새 계획 작성 |
| 새 사본이 있어도 읽기가 안 됨 | 적용 상태, 관측 신선도, 라우팅 준비. 컨테이너 존재와 읽기 가능은 다름 |
| 자동 HA가 `BLOCKED` | 최종 데이터·기존 쓰기 차단 근거 확인. 강제 승격으로 우회하지 않음 |

## 11. 코드를 읽고 싶다면 이 순서로 보세요

| 알고 싶은 것 | 시작할 파일 |
|---|---|
| 어떤 프로그램을 함께 켜는가 | [docker-compose.yml](../docker-compose.yml) |
| 새 DB 버튼은 무엇을 요청하는가 | [InstanceProvisionPanel.vue](../db-fleetops-console/src/components/InstanceProvisionPanel.vue) |
| DB와 클러스터는 어떻게 연결되는가 | [ClusterService.java](../src/main/java/com/dbfleetops/replication/application/ClusterService.java) |
| 사본 관측이 읽기·쓰기 경로에 어떻게 반영되는가 | [ReplicationObservationService.java](../src/main/java/com/dbfleetops/replication/application/ReplicationObservationService.java) |
| 응답이 없어도 명령을 반복하지 않는 이유 | [managed_operation_executor.go](../agent-go/internal/application/managed_operation_executor.go) |
| 전체 수명에서 무엇을 검사하는가 | [PlatformLifecycleAcceptanceTest.java](../src/failureTest/java/com/dbfleetops/failure/platform/PlatformLifecycleAcceptanceTest.java), [전환 시나리오](../src/failureTest/java/com/dbfleetops/failure/platform/TransitionAcceptanceTest.java) |
| 성공과 실패를 어떻게 다시 계산하는가 | [run_acceptance.py](../scripts/platform/run_acceptance.py) |

지금까지 검증한 것은 단일 Mac·단일 Controller 범위의 실제 운영 흐름입니다. 물리 호스트 전체 장애, 원격 재해 복구, 제어부 다중화, 일반적인 성능 향상까지 입증한 것은 아닙니다. 어떤 일을 했는지보다 **그 일을 한 뒤에도 주문을 읽고 쓰고 다시 복구할 수 있는지**가 이 플랫폼의 완료 기준입니다.
