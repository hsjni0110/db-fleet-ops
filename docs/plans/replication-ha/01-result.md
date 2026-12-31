# Step 01. 공통 실행 기반 결과

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

## 변경 내용

| 무엇을 바꿨는가 | 왜 필요한가 | 어디서·어떻게 구현했는가 | 확인 결과 |
|---|---|---|---|
| 호스트·물리 인스턴스·볼륨 식별 | 논리 DB 주소만으로 실제 자원의 소유권과 수명을 구분할 수 없다. | `topology`의 식별 모델과 Agent 인증 API, `ManagedDatabase.instanceId` 추가. 기존 ID는 유지 | 같은 Agent의 hostId 유지, 동일 daemon의 다른 Agent 등록 거부, 최초 연결 동시 요청은 하나만 성공 |
| 외부 DB와 관측 호스트 구분 | Agent를 배정했다고 원격 DB의 소유권이나 실제 위치를 얻는 것은 아니다. | 외부 DB는 EXTERNAL, 실제 hostId는 미확인으로 두고 observerHostId를 별도 기록 | 관측 전후 외부 소유권 불변, 접속 변경 후 이전 관측 거부 |
| PITR 자원 실행 경계 | 복구·Replica가 Docker 생성 규칙을 따로 가지면 소유권과 보존 규칙이 달라진다. | Go `port/instance_runtime.go`와 `infra/runtime/docker.go`로 생성·조회·중지·제거 추출. SQL 복원·재생·검증은 기존 recovery에 유지 | 동일 백업·아카이브·목표 시점의 기존 생성 경로와 Runtime 경로 결과 비교 |
| 명시적 복구 볼륨과 실패 자원 기록 | 컨테이너 제거와 데이터 삭제를 분리하고 실패 후 남은 자원을 숨기지 않는다. | 후보 ID에 연결된 named volume, host/instance/command label. 결과의 resource를 Task·복구 자산에 연결 | 컨테이너 제거 후 볼륨 보존, 생성 실패 시 REQUIRES_INSPECTION과 자원 ID 보존 |
| 독립 SQL 관측 | 백업이 Task worker를 점유해도 DB 상태를 확인해야 한다. | Agent의 별도 goroutine/context, 관측용 연결 1개·2초 SQL timeout, 5초 주기. API는 15초 지난 관측을 UNKNOWN 처리 | 실제 mysqldump를 20초 지연한 동안 SQL 관측 지속, 중단 후 UNKNOWN |
| 백업 범위 명시 | 기존 단일 스키마 덤프를 전체 인스턴스 seed로 오인하지 않는다. | 백업 결과에 `scope=SCHEMA` 추가, 기존 Java 결과 파싱 호환 유지 | Handler JSON 및 실제 덤프 범위 확인 |
| DB 상세 표시 | 운영자가 식별과 관측 결과를 직접 대조할 수 있어야 한다. | `DatabaseDetailPage.vue`의 물리 인스턴스·독립 관측 영역, 5초 조회 | TypeScript/Vite 빌드 통과, 화면의 API에 실제 UP/UNKNOWN 응답 검증 |

## 검증 결과

- Java 전체 테스트: 347개 통과, 실패·skip 0.
- Docker 수용 테스트: 5개 통과, 실패·skip 0.
- Go 전체 회귀 테스트와 콘솔 빌드 통과. 콘솔의 기존 큰 번들 경고, Gradle/Mockito의 호환성 경고는 남아 있다.
- 동일 백업·목표 시점에서 기존 방식/새 Runtime 모두 2행·수량 합계 30, 원본 0행 유지. 업무 규칙 위반 0.
- 20초 지연한 실제 mysqldump 중 관측 21회(테스트 주기 1초). 제품 기본 관측 주기는 5초다. 관측 종료 16초 뒤 UNKNOWN 확인.
- 컨테이너 제거 후 볼륨 보존 확인. 생성 실패와 복원 실패의 자원 식별·확인 필요 상태도 별도 테스트로 검증했다.
- 실제 API 응답과 실행 로그: `docs/experiments/platform/STEP-01/2026-12-11/` (로컬 증거), 재생성 가능한 테스트는 저장소에 포함한다.

## 테스트로 확인

저장소 루트에서 실행한다. 기존 서비스 컨테이너를 종료하거나 DB를 덮어쓰지 않고 테스트 소유 자원만 생성·정리한다.

```bash
./gradlew test
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests "com.dbfleetops.failure.platform.FoundationAcceptanceTest"
```

Agent와 콘솔은 각 디렉터리에서 실행한다.

```bash
cd agent-go
go test -count=1 ./...
```

```bash
cd db-fleetops-console
npm run build
```

- Java 보고서: `build/reports/tests/test/index.html`
- 실제 Docker 수용 보고서: `build/reports/tests/platformAcceptanceTest/index.html`
- 복구·관측 원본 결과: `build/reports/platform/`
- 테스트는 기존 MySQL 8.0 복구 프로필에 맞춰 amd64 Agent 이미지를 빌드한다. Apple Silicon에서는 에뮬레이션 비용이 있다.
- Docker 연결 불가와 선택된 테스트 0개는 각각 실패로 확인했다. 이 실패는 예상한 부정 대조군이며 정상 수용 결과로 집계하지 않는다.

## UI에서 확인

1. 기존 Compose의 API·worker·Agent를 변경 코드로 빌드한다: `docker compose up -d --build db-fleetops-api db-fleetops-worker db-fleet-agent`.
2. DB에 Agent를 배정하고 접속 자격 증명을 등록한 뒤 DB 상세의 **물리 인스턴스 · 독립 관측** 영역을 연다.
3. 인스턴스 ID·서버 UUID·관측 호스트 ID·SQL 응답 상태를 확인한다. 외부 DB의 실제 hostId를 임의로 추정하지 않는 것이 정상이다.
4. 테스트용 Agent를 잠시 중지하면 마지막 관측으로부터 15초 경과 후 다음 화면 갱신에서 **관측 만료 또는 미수신**으로 바뀐다. 다시 시작하면 같은 hostId를 사용한다.
5. PITR 작업 상세의 결과와 실패 설명에서 candidateId 및 resource의 hostId/instanceId/volumeId/runtimeId를 확인한다. 복구본 생성은 서비스 전환을 뜻하지 않는다.

실제 브라우저 수동 조작은 수행하지 않았다. 화면 빌드와 화면이 사용하는 API 응답은 검증한다.

## 스키마 적용과 범위

[추가형 SQL](../../migrations/001-platform-foundation.sql)은 기존 테이블의 ID를 바꾸지 않는다. 현재 프로젝트는 `ddl-auto=update`를 사용하므로 이 방식으로 이미 반영된 환경에 SQL을 중복 실행하지 않는다. 수동 배포에서는 기존 스키마를 백업하고 적용 여부를 확인한 뒤 한 번 적용한다. 테스트에서는 이전 형식의 자산·연결 이력 fixture에 SQL을 적용해 ID와 참조가 유지되는지 확인한다. 실제 운영 metadata의 복제본을 검사한 것은 아니다.

Runtime은 기존 `mysql:8.0-debian`, network-none PITR 프로필만 지원한다. Docker 식별이 불가능한 상태로 Agent를 시작하면 관측·일반 작업은 계속하지만 PITR 생성은 차단한다. Docker 복구 후 Agent를 재시작해 식별을 다시 확인한다. 기존 볼륨 자동 업그레이드나 새로운 DB 구축·Replica·HA 기능은 추가하지 않았다.

Step 02의 실행 journal·예약·충돌 조정, Step 03의 구축 프로필, Step 04의 볼륨 삭제 정책은 별도 단계다. 새 Java 코드 일부의 압축된 조건문·wildcard import 정리는 남아 있다.
