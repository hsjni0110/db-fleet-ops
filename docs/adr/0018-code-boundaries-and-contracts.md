# ADR-0018. 코드의 책임과 의존성 방향

**상태:** 채택 · **날짜:** 2026-12-23

## 왜 바꾸는가

DB 구축·복구·전환은 여러 모듈이 함께 처리한다. 한 모듈이 다른 모듈의 내부 구현까지 직접 사용하면, 작은 변경도 여러 곳을 함께 고치게 만든다.

예를 들어 복구 서비스가 HA 서비스 구현을 직접 호출하면 HA 구현을 바꿀 때 복구 코드도 영향을 받는다. 복구 쪽에 필요한 기능을 인터페이스로 정의하고 HA 쪽에서 연결하면, 복구 코드는 그 계약에만 의존할 수 있다.

## 결정

**도메인은 업무 규칙과 값을 소유한다. 서비스는 처리 순서를 조율하고, 어댑터는 저장소와 다른 실행 모듈을 연결한다.**

여기서 ‘계약’은 인터페이스의 메서드, 입력·출력 타입, 실패 시 동작을 뜻한다. 필요한 기능을 사용하는 쪽이 계약을 정의한다.

| 대상 | 바꾼 구조 | 얻는 효과 |
|---|---|---|
| DB 등록·작업 예약 | `DatabaseRegistration`, `OperationKind`, `ResourceRequirements`를 도메인 값으로 정의 | 도메인이 요청 DTO나 서비스 내부 타입을 참조하지 않음 |
| 저장된 DB 자격 증명 | 연결을 준비하는 계층에서 복호화 서비스를 호출 | 인증 정보 엔티티가 서비스 구현을 알 필요가 없음 |
| 복구와 HA 연결 | 복구가 `RecoveryServiceTransitions`를 정의하고 HA 어댑터가 구현 | 복구가 HA 서비스 구현을 직접 참조하지 않음 |
| 토폴로지 저장 | 서비스는 `TopologyStore`를 사용하고 어댑터가 JPA 저장소를 호출 | 업무 처리와 저장 방식의 책임을 구분 |
| 구축·전환 결과 처리 | 결과 해석·검증과 상태 반영을 분리 | Agent 성공 보고와 실제 DB 검증을 구분해서 읽을 수 있음 |
| Vue 화면 | HTTP 요청과 응답 타입을 API 모듈로 이동 | 화면은 입력·확인·표시에 집중하고 요청 경로는 한곳에서 관리 |

### 의존성 방향 예시

아래 화살표는 **실행 순서가 아니라 코드가 참조하는 방향**이다. HA 어댑터가 복구 쪽 계약을 구현한다.

```mermaid
flowchart LR
    Recovery[RecoveryService] --> Contract[RecoveryServiceTransitions]
    Adapter[RecoveryServiceTransitionAdapter] -->|구현| Contract
    Adapter --> HA[PitrTransitionService]
```

코드를 읽을 때는 다음 순서로 확인한다.

1. [복구 계약](../../src/main/java/com/dbfleetops/recovery/application/required/RecoveryServiceTransitions.java): 복구에 필요한 전환 기능과 응답 필드.
2. [HA 연결 어댑터](../../src/main/java/com/dbfleetops/ha/adapter/integration/RecoveryServiceTransitionAdapter.java): 계약을 기존 HA 서비스에 연결하는 부분.
3. [토폴로지 저장 계약](../../src/main/java/com/dbfleetops/topology/application/required/TopologyStore.java): 조회·저장 기능과 즉시 저장소에 반영해야 하는 시점.

## 반드시 보존할 동작

책임을 나누더라도 다음 운영 계약은 유지한다.

- HTTP 요청·응답 필드와 예약 종류의 DB 저장 값.
- PITR 승인 유효시간과 전환 안전 조건.
- 기존 트랜잭션, 잠금 순서, `save`와 `saveAndFlush`의 반영 시점.
- 기존 인증 정보의 암호화·복호화 방식.

특히 결과 검증과 상태 반영 메서드를 나눠도 **중간에 별도 커밋을 추가하지 않는다.** 전환·작업·예약 상태가 함께 반영되어야 하기 때문이다.

## 이름과 주석 작성 기준

| 기준 | 작성 방법 |
|---|---|
| 이름 | `result(task, verified)` 대신 `applyTaskResult(task, taskReportedSuccess)`처럼 대상과 행위를 드러낸다. |
| 메서드 | 한 가지 판단 또는 상태 변경 단계를 맡긴다. 상위 메서드에서는 처리 순서가 보이게 한다. |
| 공개 계약 | REST 엔드포인트, 모듈 경계 인터페이스, 공개 API 함수에 한글 설명을 작성한다. |
| 설명할 내용 | 목적·입출력, 비동기 접수와 완료의 차이, 중복 요청, 실패 시 남는 자원, 단위·제약 중 해당 내용을 적는다. |
| 구현 주석 | 계약을 반복하기보다 추가 제약과 안전상 이유를 적는다. 단순 대입 설명은 생략한다. |

## 선택하지 않은 방법

| 대안 | 선택하지 않은 이유 |
|---|---|
| 잘못된 참조를 아키텍처 검사 예외로 허용 | 같은 위반이 다시 들어오는 것을 막기 어려움 |
| 패키지만 옮기거나 응답을 `Object`로 감추기 | 실제 책임과 입력·출력 계약이 명확해지지 않음 |
| 모든 서비스에 인터페이스 추가 | 필요한 경계가 없는 추상화까지 늘어남 |
| 결과 처리 단계마다 별도 트랜잭션 실행 | 전환·작업·예약 상태 중 일부만 저장될 수 있음 |

## 어떻게 확인하는가

| 확인 대상 | 검사 | 통과가 의미하는 것 |
|---|---|---|
| Java 의존성 | `PlatformArchitectureTest`, `OperationArchitectureTest` | 선언된 도메인·모듈·포트 경계에 금지된 참조가 없음 |
| Go 의존성 | `TestCoreDependenciesPointInward` | domain·port·application이 금지된 실행 구현 패키지를 import하지 않음 |
| 구축 결과 | `InstanceTaskResultTest`, `ProvisioningApiTest` | 잘못된 대상·포트·중지 상태와 취소된 요청을 성공으로 반영하지 않음 |
| PITR 응답 | `RecoveryServiceTransitionAdapterTest`, `RecoveryControllerTest` | 어댑터 도입 뒤에도 응답 필드와 요청 계약이 유지됨 |
| 실제 운영 연결 | `PlatformLifecycleAcceptanceTest` | Docker 구축·백업·HA·PITR·정리가 실제 데이터 검증과 연결됨 |

```bash
./gradlew test compileFailureTestJava
(cd agent-go && go test ./...)
npm --prefix db-fleetops-console run build
./gradlew platformAcceptanceTest --tests '*PlatformLifecycleAcceptanceTest'
```

2026-12-23 검증에서는 Java 테스트 476개와 Docker 수용 테스트 16개가 모두 통과했다. Go 전체 테스트와 콘솔 빌드도 통과했다. Java 보고서는 `build/reports/tests/test/index.html`, Docker 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`에서 확인한다.

Docker 검증 중 PITR 이후 읽기 접속의 시점 차이를 발견했다. 라우팅 명령 적용과 HAProxy의 다음 상태 확인은 별도 단계이므로, 테스트는 최대 30초 안에 실제 조회가 되는지 확인한다. 연결 오류만 재시도하고 인증·SQL 오류와 데이터 불일치는 즉시 실패한다.

### 검사 범위

전체 `domain` 패키지의 상위 계층 참조와 도메인 간 순환 참조를 검사한다. 복구→HA 구현 참조, 토폴로지·복제·HA 애플리케이션의 어댑터 참조와 허용 모듈도 검사한다.

이 검사가 저장소 전체의 모든 패키지에 순환 참조가 없음을 보장하지는 않는다. 기존 통합 어댑터와 저장소 경계를 변경할 때도 같은 기준으로 검사를 확장한다.
