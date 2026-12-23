# 플랫폼 기동과 운영 인수

처음 시작한다면 [실제 화면과 코드로 따라가는 주문 DB 실습](../../docs/13-처음-배우는-DB-FleetOps와-실습.md)을 먼저 읽는다. 이 문서는 운영 명령과 제어부 백업·복원을 위한 참고서다.

루트 `docker-compose.yml`은 API·Worker·Agent·Metadata·관측 도구를 기동한다. 관리 DB와 Replica, 복구본은 제품 API가 Agent를 통해 생성한다. DB별 Compose 파일을 추가하지 않는다. 쿠폰 실험 DB만 필요하면 같은 명령에 `--profile fixture`를 넣는다.

```bash
./gradlew bootJar
docker compose up --build -d
./scripts/smoke-test-compose.sh
```

## 같은 자산의 수명 확인

콘솔에서 DB를 구축하고 다음 순서로 이동한다. 실제 주소·소유권·서버 UUID와 작업 결과를 확인하고, `UNKNOWN`을 정상으로 해석하지 않는다.

| 화면 | 무엇을 확인하는가 | 이유 |
|---|---|---|
| 데이터베이스 상세 | 물리 인스턴스 관측, 진단, 백업 출처, 확정 복구 끝점 | Agent 생존만으로 DB 정상이나 복구 가능을 판정할 수 없다. |
| 상세 → 클러스터 | 사본 준비, HA 차단 이유, 전환 전후 UUID, 후속 보호 | Primary 선출과 실제 쓰기 재개·백업 재연결은 다르다. |
| 상세 → 격리 복구 | 승인 시점 행, 업무 규칙, 전환 승인 | 오갱신 이전 복구본에는 이후의 잘못된 쓰기를 재적용하면 안 된다. |
| 클러스터 → 작업 → DB 상세 | 같은 논리 DB ID, 변경된 물리 출처, 기존 백업 이력 | 물리 Primary가 바뀌어도 운영 이력이 끊어지면 안 된다. |
| 백업 정리 | 복구 참조 해제 후 운영자가 삭제 요청 | 보존 기간 경과만으로 필요한 복구 파일을 지우면 안 된다. |

전체 수용 시나리오는 **별도 Testcontainers 환경**에서 위 제품 API와 실제 MySQL을 사용한다. 기존 운영 DB에는 장애를 주입하지 않는다. 테스트 데이터는 소량이며 처리량·물리 호스트 HA 보증이 아니다.

```bash
./gradlew platformAcceptanceTest --tests com.dbfleetops.failure.platform.PlatformLifecycleAcceptanceTest
python3 -m unittest discover -s scripts/platform -v
```

보고서: `build/reports/tests/platformAcceptanceTest/index.html`. 원시 증거: `build/reports/platform/step08/<runId>/`. 동일 DB에서 구축→관측→백업→실제 관측 HA→후속 보호→승인 PITR→수집기 재시작→확정 끝점 복구→읽기 사본 추가→제어부 복원→참조 보호·정리를 검사한다. 외부 MySQL 8.4.13은 별도 자산으로 등록해 원본 불변을 검사한다. 신규 연속 보호의 지원 범위는 [ADR-0016](../../docs/adr/0016-data-protection-and-retention.md)대로 8.4.13이며, 기존 8.0 수동 백업·복구 경로와 구분한다. 자동 읽기 증설의 실제 애플리케이션 계측은 `ReadScalingAcceptanceTest`에서 별도로 검증한다.

원시 증거의 `ha.json`, `pitr.json`, `blocked.json`은 아래 명령으로 다시 계산한다. HA는 장애 전 성공 응답 거래의 보존, PITR는 승인 시점의 정확한 행 집합을 비교한다. 이 판정기는 실험용 `(요청 ID, 금액)` 자료형을 다루며 일반 SQL 업무 규칙을 대신하지 않는다. Step00의 재고·UNKNOWN 재시도 검증은 기존 `scripts/ha/verify_consistency.py`를 사용한다.

```bash
python3 scripts/platform/run_acceptance.py verify build/reports/platform/step08/<runId>/ha.json
python3 scripts/platform/run_acceptance.py verify build/reports/platform/step08/<runId>/pitr.json
python3 scripts/platform/run_acceptance.py verify build/reports/platform/step08/<runId>/blocked.json
```

종료 코드: PASS `0`, FAIL `1`, INCONCLUSIVE `2`, BLOCKED `3`. 안전 차단은 서비스 복구 성공이 아니다. 행 판정 PASS도 전체 플랫폼 수용 통과를 뜻하지 않는다. 누락된 snapshot/cutoff는 INCONCLUSIVE다. 실패 실행의 폴더를 성공 실행으로 덮어쓰지 않는다.

운영 환경의 관련 이력만 수집하려면 다음 읽기 전용 명령을 쓴다. 비밀번호·Agent 토큰·작업 payload·복구 승인 토큰은 수집하지 않는다. 조회 결과는 순차 관측 이력이며 일관된 SQL snapshot을 대체하지 않는다.

```bash
python3 scripts/platform/run_acceptance.py collect --base-url http://localhost:8080 \
  --database-id <논리DB_ID> --cluster-id <클러스터_UUID> --output /tmp/fleetops-lineage.json
```

## 보존 종료와 명시적 정리

일시 중지는 `docker compose stop`, 재개는 `docker compose start`다. 이 명령은 동적으로 만든 관리 DB·Replica·Proxy를 중지하지 않는다. Agent 관측이 만료되면 분산 읽기는 차단될 수 있다. 쓰기 접속점의 동작은 실제 서비스 연결로 확인한다.

DB를 폐기하려면 제품 화면/API에서 클러스터 역할·복구 참조를 먼저 확인하고 명시적으로 퇴역 요청한다. 퇴역 후 볼륨은 보존한다. 현재 제품은 보존 볼륨을 일괄 삭제하는 기능을 제공하지 않는다. 별도 운영자가 소유권·참조·백업을 확인한 뒤 해당 볼륨만 명시적으로 처리한다.

`docker compose down -v`는 DB 폐기 절차가 아니다. Metadata와 Agent 파일을 없애면서 별도로 만든 관리 DB를 남길 수 있다. 관리 자산이 존재하는 동안 초기화 용도로 사용하지 않는다. `docker system prune`도 운영 절차에 포함하지 않는다.

## 제어부 백업과 복원

보호 대상은 **Metadata SQL, Agent 데이터 디렉터리 전체, 기존 암호화 키와 배포 설정**이다. Agent 디렉터리에는 등록 신원뿐 아니라 명령 결과 journal, 라우팅 상태, 백업·Binlog·수집 checkpoint가 들어 있다. `agent-state.json` 하나만 복사하면 복원할 수 없다.

다음은 같은 Docker daemon·네트워크·기존 관리 DB가 남아 있는 환경의 복원 절차다. 물리 호스트/디스크 전체 상실이나 원격 DR은 검증 범위가 아니다. 서로 다른 시점의 Metadata와 Agent 파일을 섞지 않도록 작업을 멈추고 한 묶음으로 보관한다. 키는 별도의 접근 제한 저장소에도 보관한다. 백업 파일을 Git이나 수용 증거에 넣지 않는다.

1. 새 운영 요청을 중단한다. 작업 화면에서 진행 중 작업, 미확정 실행, 예약을 확인한다. 실행 결과가 불명확하면 실제 Docker·journal 상태부터 대조하며 재실행하지 않는다.
2. Worker와 API, Agent를 순서대로 중지한다. DB 데이터 경로는 그대로 둔다.
3. 아래 백업을 만든다. `FLEETOPS_CONTROL_BACKUP`은 운영자가 지정한 저장소 경로다. `.env`에는 기존 암호화 키와 배포 자격 증명이 있어야 한다. 외부 비밀 저장소를 쓰면 그 참조와 복구 방법을 따로 보관한다.

```bash
export FLEETOPS_CONTROL_BACKUP=/안전한/저장소/fleetops-control
umask 077
mkdir -p "$FLEETOPS_CONTROL_BACKUP"
docker compose stop db-fleetops-worker db-fleetops-api db-fleet-agent
docker compose exec -T metadata-mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --set-gtid-purged=OFF --databases "$MYSQL_DATABASE"' \
  > "$FLEETOPS_CONTROL_BACKUP/metadata.sql"
docker compose run --rm --no-deps -T --entrypoint tar db-fleet-agent \
  -C /var/lib/db-fleet-agent -cpf - . > "$FLEETOPS_CONTROL_BACKUP/agent.tar"
install -m 600 .env "$FLEETOPS_CONTROL_BACKUP/platform.env"
```

각 명령의 종료 코드와 파일 크기를 확인한다. 중간에 실패한 묶음으로 복원하지 않는다. 파일 목록·생성 시각·해시를 함께 보관하고, 같은 버전의 격리 수용 테스트로 복원 가능성을 확인한다. 백업 후 원래 운영을 계속하려면 `docker compose start db-fleetops-api db-fleetops-worker db-fleet-agent`를 실행한다.

4. 복원 시 기존 Controller와 Agent가 모두 중지된 상태인지 확인한다. **비어 있는 Metadata와 Agent 볼륨**을 준비한다. 기존 자원을 지우는 명령을 자동 실행하지 않는다. Agent 이미지가 만든 빈 `backups/` 디렉터리는 허용하지만 기존 파일이 있으면 복원을 중단한다. 기존 `.env`는 별도 보관하고 백업 설정/키를 복원한다. Metadata의 healthy를 확인한 뒤 SQL을 복원한다.

```bash
install -m 600 "$FLEETOPS_CONTROL_BACKUP/platform.env" .env
docker compose up -d metadata-mysql
docker compose exec -T metadata-mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot' < "$FLEETOPS_CONTROL_BACKUP/metadata.sql"
docker compose run --rm --no-deps -T --entrypoint sh db-fleet-agent -c \
  'test -z "$(find /var/lib/db-fleet-agent -mindepth 1 ! -type d -print -quit)" && tar -xpf - -C /var/lib/db-fleet-agent' \
  < "$FLEETOPS_CONTROL_BACKUP/agent.tar"
docker compose up -d db-fleetops-api db-fleetops-worker db-fleet-agent
```

5. host/instance/server UUID, 논리 DB ID, 전환 이력, 작업 수를 백업 전 목록과 대조한다. 새 Agent로 재등록되거나 같은 명령의 자원이 추가로 생기면 중단한다. 새 관측이 도착한 뒤 기존 백업 끝점으로 격리 복구하고 실제 행을 확인한다. 그 후 자동 정책을 재개한다. 단순 health 응답으로 복구 완료를 판단하지 않는다.
