# Step 05 · Replica 생성과 읽기 경로 실측

실행일: 2026-12-14. 기준 main `3cad697e`. Mac의 Docker Desktop, MySQL 8.4.13 digest 프로필, HAProxy 3.2 digest 프로필. 동일 전용 네트워크에서 API·Agent·metadata·Primary·Replica·Proxy를 실행했다. 테스트는 자신이 만든 자원만 정리한다.

## 입력과 증거

- API 수용 fixture: `src/failureTest/java/com/dbfleetops/failure/platform/ReplicaLifecycleAcceptanceTest.java`. 관리형 `orders` Primary, 최소 1/최대 4 사본, 서로 다른 읽기·쓰기 계정. 작은 데이터의 기능 검증이며 처리량 벤치마크가 아니다.
- 데이터 대조 fixture: `agent-go/internal/infra/replication/pause_integration_test.go`. `orders`와 `payments` 두 스키마의 행/GTID를 비교하고, seed 뒤 추가 INSERT가 복제되는지 확인한다.
- [생성 응답](replica-create.json): Job·호스트·사본 UUID·원본 UUID·manifest·GTID·쓰기 중지 시간·단계 시각·라우팅 확인.
- [새 연결 분포](replica-read-distribution.json): 20개 새 연결에서 조회한 실제 `@@server_uuid`별 수. 기존 풀 연결의 자동 재분산을 의미하지 않는다.
- [배출 완료 응답](replica-retired.json): `STOPPED`, 읽기 부적격, 기존 볼륨 ID 보존. 실제 Docker container inspect 실패/volume inspect 성공을 테스트에서 함께 assert한다.
- 최종 테스트 집계와 실행 로그는 이 디렉터리의 `verification.json`, `platform-tests.txt`, `native-seed.txt`에 보관한다. 자격 증명은 저장하지 않는다.

## 최종 결과

Java 391개, 기존 플랫폼 수용 17개, Step 05 수용 11개 모두 실패·skip 0. 최종 코드에서 기존 17개 결과를 확보했고, Step 05의 관측 대기 조건만 수정한 뒤 선택 실행 11개를 다시 통과했다. 원본 생성/정상 배출 등 비동기 상태는 모든 관련 사본의 신선한 관측이 확인된 뒤 판정한다.

[격리 응답](replica-quarantined.json)은 Drain 이전 대상 식별 오류로 QUARANTINED가 된 사본이다. 이 상태에서 기존 SELECT 실패와 다른 사본으로만 신규 읽기 도달을 확인했다.

## 판정 기준

부분 seed 거절, 중복 생성 0, 실제 데이터/GTID 대조, 지연 사본 제외, 읽기 계정 분리, drain 취소/성공, Proxy 재시작 차단/복귀, 30초 제한 중단, 방치 세션 만료를 모두 통과해야 PASS다. Docker 미실행·skip·증거 누락은 PASS로 처리하지 않는다.

## 실패를 통해 보완한 동작

- MySQL 복제 비밀번호의 32자 제한으로 연결이 실패한 뒤, 원본 내부 관리 암호 대신 사본별 32자 전용 복제 계정을 사용했다.
- 일반 관리 계정이 볼 수 없는 다른 스키마 Event를 누락하는 실패를 재현했다. 소유 컨테이너 root의 전체 객체 조회로 생성 전 거절한다.
- HAProxy의 정상 `nothing changed` 응답을 실패로 분류하는 테스트를 재현한 뒤 정상 처리했다. 잘못된 명령 응답은 계속 거절한다.
- Agent 정지 후에도 오래된 사본으로 읽기가 들어가는 실패를 재현했다. Proxy가 Controller의 신선도/격리 상태를 직접 확인해 신규·기존 읽기를 차단한다.
- 모든 Replica가 부적격이면 Proxy 재시작 후 정상 Primary INSERT까지 실패하는 상황을 재현했다. Primary 상태 판정과 경로 조정을 분리했다.
- 배출 초기 실패로 격리된 사본의 기존 SELECT가 계속 성공하는 상황을 재현했다. 격리 사본의 health check와 maint 재조정을 유지한다. 정상 drain 취소에서는 진행 중 읽기를 끝까지 유지한다.
- Proxy의 임시 Mac 포트가 재시작 후 바뀌는 실패를 재현했다. 고정 포트 쌍으로 바꾸고 같은 접속점 복귀를 확인한다.

## 해석과 한계

30초는 정상 MySQL 세션 타이머를 전제로 한 최대 쓰기 중지 정책이다. 잠금 작업은 23초 제한이며 컨테이너 준비 시간은 그 전에 발생한다. 서버/VM 자체 정지까지 30초 복구를 보장하지 않는다. 실패 생성물은 격리하고 자동 삭제/재실행하지 않는다.

하나의 Mac에서 수행했으므로 물리 호스트 장애나 무손실 HA를 증명하지 않는다. 자동 확장·Primary 선출은 후속 단계다. [직접 확인 절차와 코드 위치](../../../../plans/replication-ha/05-result.md).
