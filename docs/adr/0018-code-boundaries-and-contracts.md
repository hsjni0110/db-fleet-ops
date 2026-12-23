# ADR-0018. 운영 동작을 유지하면서 모듈의 책임과 의존성 분리하기

**상태:** 채택 · **날짜:** 2026-12-23

## 문제: 기능이 연결되면서 구현 의존성도 늘어났다

DB FleetOps는 MySQL 구축, 백업, PITR, HA 전환을 하나의 작업 흐름으로 연결한다. 예를 들어 PITR로 만든 복구본을 서비스에 연결하려면 복구 모듈이 HA 전환 기능을 호출해야 한다. 기능 사이의 연결은 필요하지만, 복구 서비스가 HA 서비스 구현을 직접 참조할 필요까지 있는지는 별개의 문제다.

기존 코드에서는 `RecoveryService`가 `PitrTransitionService`에 직접 의존했다. HA 쪽에서도 복구 상태를 사용하므로 두 모듈의 구현이 서로 연결되어 있었다. 토폴로지 서비스는 저장소 어댑터의 JPA Repository를 직접 참조했고, 일부 도메인 타입은 애플리케이션 계층의 타입을 사용했다.

이 구조에서는 코드만 읽고 변경 범위를 판단하기 어렵다. 어떤 타입이 업무 규칙을 표현하는지, 어떤 메서드가 결과를 검증하는지, 어디에서 저장 상태가 바뀌는지 여러 구현을 함께 열어야 확인할 수 있었다.

이번 결정은 외부 동작을 유지하면서 이 의존성과 책임을 분리하는 것이다. 처리량이나 장애 전환 시간을 개선하기 위한 변경은 아니다.

## 복구가 필요한 기능을 인터페이스로 정의한다

복구 모듈에는 전환 승인 근거를 저장하고, 승인된 복구본으로 전환을 요청하는 기능이 필요하다. 이를 [RecoveryServiceTransitions](../../src/main/java/com/dbfleetops/recovery/application/required/RecoveryServiceTransitions.java)에 정의했다.

다음은 인터페이스의 메서드 선언만 발췌한 것이다. `Acceptance`와 `Transition`의 상세 정의는 원본 파일에 있다.

```java
public interface RecoveryServiceTransitions {
    void captureApproval(RecoveryRun recovery);

    Transition request(RecoveryRun recovery, Acceptance acceptance);
}
```

`RecoveryService`는 이 인터페이스를 사용한다. 실제 호출은 HA 모듈의 [RecoveryServiceTransitionAdapter](../../src/main/java/com/dbfleetops/ha/adapter/integration/RecoveryServiceTransitionAdapter.java)가 기존 `PitrTransitionService`에 전달한다. 이 클래스는 복구 쪽 입력을 HA 서비스 입력으로 변환하고, 실행 결과를 복구 쪽 응답 타입으로 변환한다.

아래는 실행 순서가 아니라 **소스 코드의 참조 방향**이다.

```mermaid
flowchart LR
    Recovery[RecoveryService] --> Contract[RecoveryServiceTransitions]
    Adapter[RecoveryServiceTransitionAdapter] -->|구현| Contract
    Adapter --> HA[PitrTransitionService]
```

실행 시에는 복구 서비스의 호출이 어댑터를 거쳐 HA 서비스에 도달한다. 반면 컴파일에 필요한 의존성에서 복구 모듈은 HA 구현을 참조하지 않는다. 인터페이스가 유지되는 범위의 HA 내부 변경은 복구 서비스에 전달되지 않는다.

응답을 `Object`로 바꾸면 의존성은 숨길 수 있어도 호출자가 사용하는 필드가 불명확해진다. 따라서 전환 응답은 명시적인 타입으로 정의하고, 기존 엔티티 응답과 JSON 필드가 같은지 테스트한다. 이 분리는 API 응답을 변경하기 위한 것이 아니다.

## 도메인 값과 저장소 구현을 구분한다

DB 등록 정보는 `DatabaseRegistration`, 작업 종류는 `OperationKind`, 예약 자원은 `ResourceRequirements`로 표현한다. 이 값은 도메인에서 사용하므로 도메인 패키지에 둔다. 엔티티가 HTTP 요청 DTO나 서비스의 내부 타입을 참조하지 않게 하기 위해서다.

`DatabaseCredential`도 같은 기준을 적용했다. 엔티티는 저장된 인증 정보를 보유하고, 복호화 서비스는 DB 연결을 준비하는 계층에서 호출한다. 호출 위치만 바꾸었으며 암호화 형식과 복호화 방식은 유지했다.

저장소 의존성은 [TopologyStore](../../src/main/java/com/dbfleetops/topology/application/required/TopologyStore.java)로 분리했다. `TopologyService`는 필요한 조회·저장 연산을 호출하고, `RepositoryTopologyStore`가 기존 JPA Repository에 연결한다. 모든 서비스에 인터페이스를 추가한 것이 아니라 실제로 구현 의존성이 발생한 경계에 적용했다.

이때 `save`와 `saveAndFlush`를 하나로 합치지 않았다. 즉시 flush하던 연산을 나중으로 미루면 제약 위반이 발생하는 시점이 달라질 수 있기 때문이다. 저장소를 분리하더라도 기존 잠금 순서와 트랜잭션 안에서 동일한 연산을 수행한다.

## 성공 보고의 검증과 상태 반영을 분리한다

HA 전환 결과에는 서로 다른 의미의 성공이 존재한다. Agent가 작업을 성공으로 보고한 것과, FleetOps가 서비스 복원을 인정할 수 있는 것은 같지 않다. 전환 대상, 최종 GTID 포함 여부, 기존 Primary 차단 근거, 승인과 토폴로지 버전 등을 함께 확인해야 한다.

기존 `result(task, verified)`라는 이름은 이 차이를 드러내지 못했다. [TransitionService](../../src/main/java/com/dbfleetops/ha/application/TransitionService.java)에서는 진입점을 `applyTaskResult(task, taskReportedSuccess)`로 바꾸고, 결과 평가와 상태 반영을 나눴다. 잠금과 결과 파싱 이후의 핵심 분기는 다음과 같다.

```java
var assessment = assessTaskResult(task, job, run, cluster, result, taskReportedSuccess);
if (assessment.serviceRestored()) {
    applyRestoredResult(task, job, run, cluster, result);
} else {
    applyStoppedResult(task, job, run, result, assessment);
}
```

`assessTaskResult()`는 조건을 판단하고 평가 결과를 반환한다. `applyRestoredResult()`와 `applyStoppedResult()`는 그 결과에 따라 전환·작업·예약 상태를 반영한다. 상위 메서드에서는 처리 순서를 읽을 수 있고, 검증 조건을 변경할 때 상태 반영 코드와 구분해서 검토할 수 있다.

메서드를 나누면서 트랜잭션까지 나누지는 않았다. 전환은 완료됐는데 작업은 진행 중으로 남거나 예약만 해제되는 부분 반영을 피해야 하기 때문이다. 기존 잠금 순서와 단일 트랜잭션을 유지하고, 이미 복원된 전환에 대한 중복 결과는 다시 적용하지 않는다.

구축 결과도 같은 방식으로 정리했다. `InstanceTaskResult`가 결과 JSON을 해석하고 대상·포트·중지 상태 등을 검증한다. `InstanceProvisioningService`는 검증 결과를 바탕으로 저장 상태를 변경한다. 검증을 통과하지 못한 자원을 성공 상태로 처리하지 않으며, 기존 격리 및 예약 유지 동작을 보존한다.

## 화면은 사용자 동작을 처리하고 API 모듈은 통신을 담당한다

`InstanceProvisionPanel.vue`와 `DataProtectionPanel.vue`는 입력값, 사용자 확인, 진행 상태, 오류 표시를 담당한다. 요청 URL, HTTP 호출, 요청·응답 타입은 `instanceApi.ts`와 `protectionApi.ts`에 둔다.

이렇게 나누면 API 경로가 바뀔 때 템플릿과 화면 상태 처리 사이에서 요청 코드를 찾을 필요가 없다. 화면에서는 `createInstance()`나 `savePolicy()`를 따라가며 사용자의 동작 순서를 읽을 수 있다. 기존 확인 취소 처리, 폴링 주기, 구축 재시도 시 요청 ID 재사용은 유지했다.

공개 인터페이스의 주석은 한글로 작성한다. 메서드 이름을 반복하는 대신 비동기 접수와 완료의 차이, 중복 요청의 처리, 실패 후 남는 자원, 단위와 제약을 설명한다. 호출자가 해당 메서드를 안전하게 사용하기 위해 필요한 정보가 주석의 기준이다.

## 구조 검사와 실제 운영 테스트로 확인한다

의존성 검사는 구현이 의도한 방향으로 연결되어 있는지 확인한다. `PlatformArchitectureTest`는 도메인의 상위 계층 참조, 도메인 간 순환 참조, 복구의 HA 구현 참조, 토폴로지·복제·HA 애플리케이션의 어댑터 및 허용 모듈 참조를 검사한다. 기존 `OperationArchitectureTest`는 작업 실행 모듈의 경계를 검사한다. Go에서는 `TestCoreDependenciesPointInward`가 domain·port·application의 금지된 import를 확인한다.

이 검사만으로 운영 동작이 유지됐다고 판단할 수는 없다. 구축 결과 테스트는 잘못된 대상과 취소된 요청을 성공으로 반영하지 않는지 확인한다. PITR 어댑터 테스트는 응답 JSON을 대조한다. `PlatformLifecycleAcceptanceTest`는 Docker 환경에서 구축·백업·HA·PITR·정리를 실행하고 실제 데이터를 확인한다.

```bash
./gradlew test compileFailureTestJava
(cd agent-go && go test ./...)
npm --prefix db-fleetops-console run build
./gradlew platformAcceptanceTest --tests '*PlatformLifecycleAcceptanceTest'
```

2026-12-23 검증 결과는 Java 테스트 476개와 Docker 수용 테스트 16개 통과다. Go 전체 테스트와 콘솔 빌드도 통과했다. Java 보고서는 `build/reports/tests/test/index.html`, Docker 보고서는 `build/reports/tests/platformAcceptanceTest/index.html`에서 확인할 수 있다.

Docker 검증에서는 PITR 전환 이후 읽기 접속에 한 차례 실패했다. 전환과 데이터 검증은 통과했지만 마지막 JDBC 연결에서 EOF가 발생했다. 코드 확인 결과, 라우팅 명령 적용 보고와 HAProxy의 주기적 상태 확인은 별도 단계였다. 따라서 명령 적용 직후 반드시 읽기 연결까지 준비됐다고 가정할 수 없었다.

테스트는 최대 30초 안에 실제 조회가 가능한지 확인하도록 수정했다. 연결 오류만 재시도하고 인증·SQL 오류와 데이터 불일치는 즉시 실패한다. 이후 전체 수용 테스트를 다시 실행해 통과했다. 이는 테스트의 준비 조건을 보완한 것이며, 제품의 승격 조건이나 쓰기 중지 제한을 변경한 것은 아니다.

## 적용 범위와 남는 제약

이번 변경으로 복구의 HA 구현 직접 참조와 도메인의 상위 계층 참조를 제거했다. 결과 검증과 상태 반영도 코드에서 구분할 수 있게 됐다. HTTP 요청·응답 필드, 예약 종류의 DB 저장 값, PITR 승인 유효시간과 전환 안전 조건은 유지했다.

전체 저장소의 모든 패키지가 무순환 구조가 된 것은 아니다. 기존 통합 어댑터와 저장소 경계를 변경할 때도 동일한 기준으로 검사 범위를 확장해야 한다. 의존성을 검사 예외로 숨기거나 모든 클래스에 인터페이스를 추가하는 방식은 사용하지 않는다.
