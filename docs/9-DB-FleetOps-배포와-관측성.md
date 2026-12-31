# DB FleetOps 배포와 관측성

## 1. 이 문서의 범위

현재 HA 실험의 기본 배포는 Docker Compose와 호스트별 Go Agent이다. 이 문서는 기동 설정과 기존 관측 실험을 설명한다. Kubernetes 부분은 제어부 배포 예제이며 관리 MySQL의 HA Operator나 검증된 대안 구성이 아니다. 현재 HA 구조는 [HA 아키텍처](ha/architecture.md)를 따른다.

중앙 관제 서버, Worker와 Agent를 나눈 이유는 [4번 문서](4-중앙-관제-서버와-Go-Agent-분리-구조.md)를 참고합니다. 이 문서에서는 그 구조를 어떻게 실행하고 관찰하는지만 다룹니다.

## 2. 실행 구성

Docker Compose는 다음 구성요소를 실행합니다.

```text
Metadata MySQL   Job, Task와 운영 장부 저장
Target MySQL     fixture 프로필로 선택 기동하는 로컬 기능 확인 대상
API              HTTP 요청과 Agent API 처리
Worker           대기 Job 확인과 실행
Go Agent         Target MySQL 현장 작업 실행
Prometheus       API와 Worker 지표 수집
Grafana          수집한 지표 표시
```

API와 Worker는 같은 Spring Boot Image를 사용하지만 활성 Profile이 다릅니다.

```text
docker,api     Worker 스케줄러 비활성화
docker,worker  Worker 스케줄러 활성화
```

API를 여러 개 실행해도 각 API가 Job을 직접 선점하지 않고, Worker 수를 별도로 조절할 수 있습니다.

## 3. Container Image

루트 `Dockerfile`은 Java 21 JRE Image에 Spring Boot JAR와 상태 확인용 `curl`을 넣습니다. API와 Worker가 같은 Image를 사용하므로 빌드 결과가 달라지는 문제를 줄입니다.

`agent-go/Dockerfile`은 Go Agent와 MySQL Client 도구를 포함합니다. Agent는 중앙 관제 서버로 연결하고 Host Port를 공개하지 않습니다.

## 4. Docker Compose 실행

API와 Worker는 DB 접속 비밀번호를 암호화하고 읽는 데 같은 키를 사용합니다. 키는 32바이트를 Base64로 인코딩한 값입니다. 기존 환경을 다시 띄울 때는 기존 비밀번호를 암호화한 키를 프로젝트 루트의 `.env`에 `DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY`로 설정합니다. 키를 바꾸면 저장된 비밀번호를 기존 방식으로 읽을 수 없습니다. 처음 설치하는 경우에만 `openssl rand -base64 32`로 키를 새로 생성합니다.

터미널에 같은 이름의 환경 변수가 이미 설정돼 있으면 Compose는 그 값을 `.env`보다 우선합니다. `.env`의 값을 사용하려면 먼저 `unset DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY`를 실행합니다. 키가 비어 있거나 디코딩한 길이가 32바이트가 아니면 API와 Worker는 시작 단계에서 종료됩니다.

Dockerfile은 `build/libs`에 있는 JAR를 이미지로 복사합니다. 코드를 바꾼 뒤에는 이미지를 만들기 전에 JAR를 다시 빌드합니다.

```bash
./gradlew bootJar && docker compose up --build -d
```

기본 접속 위치는 다음과 같습니다.

```text
API         http://localhost:8080
Worker      http://localhost:8081
Prometheus  http://localhost:9090
Grafana     http://localhost:3000
```

데이터를 보존하는 일시 중지는 다음 명령을 사용합니다. 동적으로 만든 관리 DB는 별도로 유지됩니다.

```bash
docker compose stop
```

재개는 `docker compose start`입니다. 관리 자산이 남아 있을 때 `down -v`로 Metadata와 Agent 파일을 지우지 않습니다. [자산 정리·제어부 백업과 복원 절차](../scripts/platform/README.md)를 따릅니다. 실험용 DB는 `docker compose --profile fixture up -d target-mysql`로 선택 기동합니다.

## 5. 상태 확인

Spring Actuator는 다음 Endpoint를 제공합니다.

```text
/actuator/health
/actuator/health/liveness
/actuator/health/readiness
/actuator/prometheus
```

Liveness는 Process가 동작하는지 확인합니다. Readiness는 요청을 처리할 준비가 됐는지 확인하며 DB 상태도 포함합니다.

Docker와 Kubernetes는 이 Endpoint를 상태 확인에 사용합니다. Kubernetes는 Readiness 실패 시 Service 대상에서 Pod를 빼고, Liveness가 반복 실패하면 Container를 다시 시작합니다.

## 6. 수집하는 운영 지표

`FleetOpsMetricsBinder`는 현재 장부의 상태별 개수를 Gauge로 제공합니다.

```text
dbfleetops_operation_jobs{status="..."}
dbfleetops_operation_tasks{status="..."}
dbfleetops_agents{status="..."}
dbfleetops_restore_verifications{status="..."}
```

Prometheus는 API와 Worker의 `/actuator/prometheus`를 15초마다 수집합니다. Grafana의 `DB FleetOps Overview` Dashboard는 Process 상태와 Operation 관련 지표를 보여줍니다.

Gauge는 현재 개수만 보여 줍니다. 처리량, 실행 시간과 오류 증가량을 분석하려면 Counter와 Timer가 추가로 필요합니다.

## 7. Worker 종료 처리

Worker가 종료 신호를 받으면 새 Job 선점를 중단하고 Spring의 graceful shutdown을 기다립니다.

```text
종료 신호
  → WorkerState를 종료 중으로 변경
  → 새 Job 선점 중단
  → 진행 중 요청 종료 대기
  → 제한 시간이 지나면 Process 종료
```

Compose의 Worker 종료 유예 시간은 70초입니다. Kubernetes도 `terminationGracePeriodSeconds=70`과 `preStop` 대기 시간을 사용합니다.

Job 실행권이 만료되면 별도 만료 처리기가 Job과 연결 Task를 확인하므로, Worker가 종료됐다는 이유만으로 같은 현장 Task를 즉시 다시 만들지 않습니다.

## 8. Docker Compose Smoke Test

다음 스크립트는 실행 중인 환경의 기본 연결 상태를 확인합니다.

```bash
./scripts/smoke-test-compose.sh
```

확인 항목은 다음과 같습니다.

- API와 Worker Health 응답
- API와 Worker Prometheus Endpoint
- Prometheus Health와 수집 Query
- Grafana Health
- Grafana Prometheus Data Source
- `DB FleetOps Overview` Dashboard 등록

이 검사는 구성요소가 연결됐는지 확인하는 Smoke Test입니다. 실제 백업, 설정 변경과 장애 복구가 성공한다는 의미는 아닙니다.

## 9. Kubernetes 예제 구성

`deploy/k8s/base`에는 Namespace, ConfigMap, Secret, Metadata MySQL, API와 Worker 예제가 있습니다. `deploy/k8s/observability`에는 Prometheus와 Grafana 예제가 있습니다.

Manifest 렌더링은 다음처럼 확인할 수 있습니다.

```bash
kubectl kustomize deploy/k8s/base
kubectl kustomize deploy/k8s/observability
```

적용 예시는 다음과 같습니다.

```bash
kubectl apply -k deploy/k8s/base
kubectl apply -k deploy/k8s/observability
kubectl get pods -n db-fleetops
```

현재 Kubernetes 파일은 로컬 학습과 구조 확인용 예제입니다. 그대로 운영에 적용할 수 있는 완성된 배포 구성이 아닙니다.

## 10. 주요 파일 책임

| 파일 또는 코드 | 책임 |
|---|---|
| `Dockerfile` | API와 Worker Java Image 생성 |
| `agent-go/Dockerfile` | Go Agent와 MySQL 도구 Image 생성 |
| `docker-compose.yml` | 로컬 전체 구성 실행 |
| `application-api.yml` | API에서 Worker 기능 비활성화 |
| `application-worker.yml` | Worker 실행과 graceful shutdown 설정 |
| `FleetOpsMetricsBinder` | Job·Task·Agent·복원 검증 Gauge 등록 |
| `infra/prometheus/prometheus.yml` | API와 Worker 지표 수집 대상 설정 |
| `infra/grafana` | Data Source와 Dashboard 자동 등록 |
| `deploy/k8s` | Kubernetes 실행 예제 |
| `scripts/smoke-test-compose.sh` | 실행 환경 기본 연결 확인 |

## 11. 운영 적용 전에 보완할 부분

- Kubernetes Secret에는 예제 비밀번호가 들어 있으므로 외부 Secret 관리 방식으로 바꿔야 합니다.
- 현재 Kubernetes Deployment에는 `DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY` 연결이 없어 그대로 실행하면 Credential 설정이 완전하지 않습니다.
- Kubernetes에는 Go Agent 배포 Manifest가 없습니다.
- Metadata MySQL은 단일 StatefulSet이며 고가용성, Backup과 복구 절차가 없습니다.
- `ddl-auto=update` 대신 검토 가능한 Schema Migration 절차가 필요합니다.
- Actuator의 상세 Health와 Metrics Endpoint에 대한 인증·네트워크 제한이 필요합니다.
- TLS, Ingress, 인증서, NetworkPolicy와 PodDisruptionBudget이 없습니다.
- Prometheus와 Grafana의 장기 보관, Alert 규칙과 고가용성은 구성하지 않았습니다.
- API·Worker의 실제 부하, 수평 확장과 종료 중 장기 Job 동작은 별도 환경에서 검증해야 합니다.

## 12. MySQL 행 잠금 장애 진단

MySQL 8.0.41에서 같은 행을 갱신하는 요청의 p95를 778.48ms에서 220.86ms로 줄였다. 실험에서 같은 180ms 지연을 잠금 획득 앞으로 옮기자 대기가 관측된 비율도 낮아졌다. 세 조건에서 갱신 48건이 모두 커밋됐다.

### 상황과 목표

예를 들어 결제 상태를 갱신한 트랜잭션이 후속 작업을 기다리며 커밋하지 않으면, 같은 행을 갱신하는 요청도 기다린다. 응답 시간만 보면 느려졌다는 사실은 알 수 있다. 어떤 세션이 잠금을 잡고 있는지 확인하고, 잠금 보유 시간만 줄였을 때 지연이 개선되는지 비교했다.

### 판단과 구현

1. [MySqlDiagnosticAdapter.getLockWaits()](../src/main/java/com/dbfleetops/health/infra/MySqlDiagnosticAdapter.java)는 MySQL 8.0에서 제거된 잠금 테이블 대신 `performance_schema.data_lock_waits`를 읽는다. 이 테이블에서 대기·보유 트랜잭션과 내부 스레드 ID를 가져오고, 양쪽을 `performance_schema.threads`와 연결해 `CONNECTION_ID()`와 비교할 수 있는 `PROCESSLIST_ID`로 바꾼다. 잠금을 쥔 세션이 유휴 상태면 현재 쿼리가 비어 있을 수 있어 세션 ID를 함께 보여 준다.
2. [기존 진단 API](../src/main/java/com/dbfleetops/health/api/DatabaseDiagnosticController.java)는 같은 응답 형식으로 두 세션을 반환한다. [데이터베이스 상세 화면](../db-fleetops-console/src/pages/DatabaseDetailPage.vue)은 대기 세션과 잠금 보유 세션을 나란히 표시한다.
3. [통합 테스트](../src/test/java/com/dbfleetops/health/infra/MySqlLockWaitIntegrationTest.java)는 한 세션이 행을 갱신한 뒤 커밋을 미루고 두 번째 세션이 같은 행을 갱신하게 한다. 조회 결과와 두 세션의 `CONNECTION_ID()`가 일치하는지 확인한다. 보유자가 롤백한 뒤 대기 세션이 갱신을 완료하고 차단 관계가 사라지는 것도 검사한다.

### 실행 결과 1. 차단 세션 식별

브라우저 검증에서는 대기 세션 `2267`과 이 요청을 막은 세션 `2266`을 `잠금 대기` 탭에서 확인했다. 이 상태라면 보유 세션의 트랜잭션 범위를 먼저 살필 수 있다. 아래 부하 측정과는 별도의 재현이다.

![실제 MySQL 차단을 재현한 전체 화면. 대기 세션과 잠금 보유 세션](images/9-mysql-lock-wait.jpg)

### 실행 결과 2. 잠금 범위 변경

세션 4개가 각각 12회씩 같은 행을 갱신했다. 두 실험군에는 같은 180ms 지연을 넣었다. p95는 성공 요청의 시작부터 커밋까지 걸린 시간이다. 잠금 대기는 약 50ms 간격으로 조회했고 실험 세션끼리 차단한 경우만 집계했다.

| 조건 | 성공 / 시도 | 타임아웃 | 쓰기 p95 | 대기 관측 / 조회 | 최종 갱신값 |
|---|---:|---:|---:|---:|---:|
| 기준 상태 | 48 / 48 | 0 | 18.01ms | 2 / 3 | 48 |
| 잠금을 잡은 뒤 180ms 지연 | 48 / 48 | 0 | 778.48ms | 122 / 126 | 48 |
| 잠금을 잡기 전 180ms 지연 | 48 / 48 | 0 | 220.86ms | 2 / 35 | 48 |

![JUnit 실행 출력 전체 화면. 기준, 잠금 중 지연, 잠금 전 지연과 최종 행 값](images/9-mysql-lock-measurements.jpg)

같은 행의 갱신이 줄을 서고 있었고, 잠금을 잡은 시간을 줄였을 때 성공 건수는 유지하면서 p95가 약 72% 감소했다. 각 세션은 한 요청이 끝난 뒤 다음 요청을 보냈으며, 빠르게 끝난 기준 상태의 관측 표본은 3개였다. 운영 트래픽이나 고정 요청률에서의 성능은 측정하지 않았다.

### 실행 결과 3. 잠금 해제

보유 세션이 롤백하고 대기 세션의 갱신이 끝난 뒤 같은 API는 빈 배열을 반환했다. 콘솔에서도 새로고침 후 대기 항목이 사라졌다.

![잠금 해제 후 같은 콘솔 전체 화면의 잠금 대기 없음](images/9-mysql-lock-released.jpg)

### 재실행

실행 중인 로컬 Compose API와 화면이 같은 경합을 조회하는지 확인하려면 프로젝트 루트에서 실행한다. 첫 두 명령은 최신 진단 SQL을 담은 API 컨테이너를 반영한다.

```bash
./gradlew bootJar && docker compose up -d --build --no-deps db-fleetops-api
python3 scripts/verify-lock-waits.py --database-id 1
```

스크립트는 등록된 대상이 `target-mysql:3306`인지 확인한다. 비밀번호 저장 형식 때문에 연결 점검이 실패한 경우 기존 등록의 계정으로 접속을 검증하고 같은 ID에 비밀번호를 다시 저장한다. 이후 고유한 실험 테이블에서 두 세션이 같은 행을 잠그게 하고, HTTP 응답의 대기·보유 세션 번호가 각 연결의 `CONNECTION_ID()`와 일치하는지 검사한다. 롤백 후에는 같은 세션 쌍이 사라졌는지 확인하고 실험 테이블을 제거한다.

로컬 MySQL 8.0의 실험용 DB 정보를 `LOCK_LAB_PORT`, `LOCK_LAB_DATABASE`, `LOCK_LAB_USER`, `LOCK_LAB_PASSWORD`로 설정한다. 계정은 실험 테이블을 생성·갱신·삭제하고 위 두 Performance Schema 테이블을 읽을 수 있어야 한다. 테스트는 실행마다 고유한 이름으로 테이블을 만들고 종료 시 삭제한다.

```bash
./gradlew integrationTest --tests 'com.dbfleetops.health.infra.MySqlLockWaitIntegrationTest' --info
```

[MySQL 8.0 잠금 대기 조회](https://dev.mysql.com/doc/refman/8.0/en/performance-schema-data-lock-waits-table.html)
