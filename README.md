# DB FleetOps

**DB FleetOps는 MySQL의 장애와 읽기 부하를 관측하고, Failover·Replica 자동 확장·시점 복구를 실제 서비스 확인까지 연결하는 DB 운영지원 플랫폼이다.** 여러 DB를 관리하면서 Primary 접속 장애, 읽기 요청 증가, 잘못된 데이터 변경에 어떻게 대응할 수 있는지 검증하기 위해 개발했다.

Primary를 교체했어도 기존 Primary가 쓰기를 계속 받으면 데이터가 분기된다. Replica를 추가했어도 연결이 전달되지 않으면 부하는 줄지 않는다. 백업을 복원했어도 필요한 시점의 데이터가 아니면 서비스를 재개할 수 없다. 이 때문에 자원 생성이나 명령 성공에서 끝내지 않고 데이터와 실제 요청 결과를 확인한다.

## 목적과 실험

**[MySQL 장애 대응과 읽기 확장 실험](docs/ha-dr.md)**에서 전체 설명을 이어 읽을 수 있다. 어떤 상황을 만들었고, 왜 그 구조가 필요했으며, 실험 중 무엇이 실패했고 어떻게 바꾸었는지를 실제 화면·다이어그램·코드와 함께 설명한다.

![FleetOps의 제어부, Go Agent, 애플리케이션 접속 경로](docs/images/ha/control-and-data.png)

Spring Boot의 API와 Worker가 정책·관측·작업을 관리하고, 호스트별 Go Agent가 MySQL과 Docker를 관측하고 명령을 실행한다. 애플리케이션은 HAProxy의 쓰기·읽기 엔드포인트를 사용한다. Compose는 플랫폼을 기동하며 관리 DB·Replica·복구본은 FleetOps가 동적으로 생성한다.

실제 Docker 실험에서 관측 기반 전환 후 서비스 커밋, Replica 1→2 증설 후 신규 노드의 조회 응답, 삭제 이전 시점으로 복구·승인한 뒤 신규 쓰기를 확인했다. **검증 환경은 Mac 한 대의 Docker다.** 물리 호스트 장애나 원격 사이트 DR, 일반적인 처리량 개선을 입증한 결과는 아니다.

## 실행

최초 실행은 `.env.example`을 바탕으로 환경변수와 자격 증명 암호화 키를 설정한다. 기존 환경은 기존 키를 유지한다. 키와 Metadata·Agent 상태의 보존 절차는 [운영 절차](scripts/platform/README.md)를 따른다.

```sh
./gradlew bootJar
docker compose up --build -d
npm --prefix db-fleetops-console ci
npm --prefix db-fleetops-console run dev
```

콘솔은 `http://localhost:5173`, API는 `http://localhost:8080`이다. 데이터 보존 중지는 `docker compose stop`을 사용한다. 동적으로 생성한 관리 DB와 데이터 볼륨은 Compose 종료와 별도로 관리한다.

## 참고

- [ADR](docs/adr/README.md): 아키텍처 결정
- [운영 절차](scripts/platform/README.md): 기동·백업·제어부 복원
- [문서 안내](docs/README.md): API 계약·마이그레이션·실험 증거

실제 Docker 수용 테스트는 다음과 같이 실행한다.

```sh
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*TransitionAcceptanceTest'
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*ReadScalingAcceptanceTest'
```
