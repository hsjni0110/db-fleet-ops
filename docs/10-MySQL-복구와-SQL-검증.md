# MySQL 복구 및 SQL 검증

> 보존 문서: `742d477`의 `docs/experiments/coupon-recovery.md`를 이 위치로 옮겼다. 아래 실행 결과는 2026-12-06 당시 기록이며 이번 작업에서 재실행하지 않았다. 정리 커밋 `e161b1e`에서 삭제된 화면·실험 증거·스크립트는 이전 커밋 링크로 제공한다.

기본 배포의 `target-mysql / orders`에서 실행한 기록이다. 콘솔은 `localhost:5173`, API는 `localhost:8080`이며 기존 Worker와 Go Agent를 사용한다. 2026-12-06에 1440px 데스크톱 화면과 320px 결과 화면을 다시 캡처했다. 원본 DB 대신 별도 복구 인스턴스에서 검증한다.

## 운영 절차

### 1. 백업 검증 확인

**검증 → 백업 검증**에서 백업 Job #31의 결과를 확인한다. 백업 검증 #19는 `orders` 2행, `order_items` 2행을 복원했으며 기술 검증이 통과했다. 이 백업에는 업무 규칙이 적용되지 않았다.

[백업 검증 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/01-backup-verification.png)

백업 검증은 백업 파일의 복원 가능 여부를 확인하는 절차다. 아래 복구 검증은 백업과 binlog를 적용한 복구 DB를 검사하는 별도 절차다. 검증을 위해 복구 DB를 다시 백업하지 않는다.

### 2. 복구 시작

**운영 작업 → 복구 → target-mysql → 복구 계획**으로 진입한다.

[운영 작업의 복구 진입점](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/02-operation-entry.png)

**오류 이전 데이터 확인**으로 지정 시각까지 별도 DB에 복구한다. 미지원 목적 선택지는 표시하지 않는다.

### 3. 검증 규칙 등록

복구 계획의 **검증 규칙 → 규칙 추가**에서 이름과 SQL을 입력하고 **규칙 저장**을 누른다. 이 DB의 다음 복구부터 자동 적용된다. 기본 행 수 검사와 테이블 무결성 검사는 별도 등록 없이 실행한다.

이번 규칙은 **음수 주문 금액**이다.

```sql
SELECT COUNT(*) FROM orders WHERE amount < 0
```

위반 건수 **0이면 통과**, **1 이상이면 데이터 불일치**다. SQL 실행 실패는 위반 0건으로 처리하지 않는다.

[검증 규칙 등록](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/03-rule-registration.png)

규칙은 복구 계획에 저장된다. 이후 등록 규칙을 변경하면 이전 계획과 검증 결과를 재사용할 수 없으며 계획을 다시 생성해야 한다. 기존 백업 검증 프로파일은 변경되지 않는다.

### 4. 계획 확인

복구 시각을 **2026-12-06 16:48:40.673 KST**로 지정하고 **계획 확인**을 누른다. 백업 #31을 기준으로 `orders=2`, `order_items=2`, 음수 주문 금액 위반 `0`을 기대한다. **적용할 변경과 검증 기준 확인 → 복구 실행**을 선택한다.

[검증 규칙을 포함한 복구 계획](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/04-recovery-plan.png)

화면의 14:00 오류와 14:05 신규 주문은 **설명용 예시**다. 실제 DB 기록이 아니다. 이번 실제 복구 구간에는 백업 이후 업무 변경이 없어 적용할 트랜잭션이 **0건**이다. 실제 변경 거래의 binlog 재생을 검증한 사례로 해석하지 않는다.

### 5. 복구 실행

Worker가 **백업 복원 → binlog 재생 → 데이터 검증** Task를 순서대로 배정하고 Go Agent가 수행한다. 복원 완료만으로 검증 통과가 되지 않는다.

[실제 복구 실행 중 화면](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/05-recovery-execution.png)

### 6. 검증 결과

화면에서 검사 방법, 기대값, 실제값, 결과를 확인한다. **검증 SQL 및 판정 기준**을 펼치면 이번 실행에 저장된 SQL을 확인할 수 있다.

[SQL 검사와 기술 검사 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/06-verification-passed.png)

최신 실행 화면: 복구 #6 / Job #75. UX 개선 후 같은 계획으로 신규 인스턴스 복구와 네 검사 통과를 다시 확인했다. [최신 실행 근거](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/ux-workflow-evidence.json).

아래 오류 주입 비교에 사용한 이전 실행은 복구 #3, 최초 Job #53, 재검증 Job #54다. 최초 통과 결과는 재검증 전에 JSON으로 보존했다.

[최초 통과 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/recovery-passed.json) / [Job 및 백업 검증 근거](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/workflow-evidence.json)

## 검사와 판정 근거

| 검사 | 기대값의 출처 | 실제 실행 | 통과 조건 |
|---|---|---|---|
| orders 행 수 | 검증된 백업 2행 + 적용 INSERT 0행 − DELETE 0행 | `SELECT COUNT(*) FROM orders` | 2행 |
| order_items 행 수 | 검증된 백업 2행 + 적용 INSERT 0행 − DELETE 0행 | `SELECT COUNT(*) FROM order_items` | 2행 |
| 테이블 무결성 | 필수 기술 검사 | 각 테이블의 `CHECK TABLE` | 두 테이블 모두 `status=OK` |
| 음수 주문 금액 | 등록 SQL의 위반 건수 기준 | `SELECT COUNT(*) FROM orders WHERE amount < 0` | 0건 |

검사는 **방금 복구한 인스턴스의 orders 스키마**에서 수행한다. 등록 SQL은 해당 스키마의 SELECT 권한만 가진 계정으로 읽기 전용 트랜잭션에서 실행한다. 규칙별 기본 실행 제한은 5초다. SQL은 0 이상 정수 한 개를 반환해야 한다.

검증 전 `super_read_only=ON`을 확인한다. 데이터와 스키마의 해시는 검증 이후 변경 감지에 사용한다. **해시는 원본 데이터와의 일치 판정이나 금액의 정답 판정이 아니다.** 행 수가 같아도 값은 틀릴 수 있으므로 필요한 업무 조건을 SQL로 등록해야 한다.

## 실패 시 확인

행 수가 그대로인 상태에서 업무 규칙이 오류를 잡는지 확인하기 위해, **격리된 복구 인스턴스에만** 주문 1건의 금액을 `-1`로 변경한 뒤 재검증했다. 원본 DB에는 오류를 주입하지 않았으며 전후 데이터 SHA-256 일치를 확인했다.

[행 수는 일치하지만 등록 규칙을 위반한 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/07-verification-failed.png)

실제 결과는 `orders=2`, `order_items=2`, `CHECK TABLE=OK`가 유지되지만 **음수 주문 금액 실제값 1건, DATA_FAILED**다. 이런 데이터 오류는 같은 검사만 반복하지 않고 **복구 계획 수정**으로 이동한다. SQL 구문이나 컬럼 오류는 **검증 실행 오류**로 구분하며 해당 규칙의 오류 메시지를 표시한다.

### 수집한 실제 근거

- [SQL 실행 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/sql-validation.json): 검사 SQL, 실행 계정 권한, 반환값, 종료 코드. 두 테이블의 `CHECK TABLE`은 `status=OK`, 규칙은 0건. 변경 없는 UPDATE 시도도 서버 읽기 전용 상태로 거부됨.
- [규칙 실패 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/recovery-rule-failed.json): 동일 후보의 기술 검사 통과와 규칙 위반 1건.
- [API 거부 및 원본 데이터 해시](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/rejection-evidence.json): 재검증 409(데이터 불일치), 전환 409(미승인). 승인 409는 이 실행의 목적이 데이터 확인이기 때문이며 업무 규칙 실패만의 승인 차단 증거로 해석하지 않음.
- [저장된 규칙](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/registered-rules.json): 브라우저에서 등록 후 API로 재조회한 이름과 SQL.

## 신규 인스턴스 재복구

실패 결과의 **복구 계획 수정**에서 같은 복구 시각으로 계획을 생성했다. 저장된 규칙은 다시 입력하지 않았다. 새 복구 #4 / Job #57은 새 인스턴스에서 네 검사를 모두 통과했다. 오류 주입한 복구 #3은 실패 이력으로 보존했다.

[등록 규칙을 재사용한 신규 인스턴스 복구 결과](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/playwright/recovery-deployment/08-recovery-passed.png)

[최종 복구 근거](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/output/recovery-deployment/recovery-final.json)

확인 완료: Java 테스트 334개, Go 전체 테스트, Vue/TypeScript 빌드 통과. 실제 브라우저 규칙 저장, 계획 반영, 위반 0건 통과, 위반 1건 실패, 신규 인스턴스 재복구 확인.

## 확인 범위

- 대상은 기본 배포의 LOCAL 관리 DB다. 외부 고객 운영 DB의 검증은 아니다.
- MySQL 8.0 논리 백업과 ROW binlog를 지원한다. DB명이나 테이블명은 복구 엔진에 고정하지 않는다.
- 이번 실행은 백업 복원과 SQL 검증을 확인한다. 재생 거래 0건, 업무 규칙 1개이며 모든 업무 정합성을 보장하지 않는다.
- 실제 서비스 연결 변경과 현재 DB 수정은 미지원이다.

[API 및 규칙 등록 명세](api/recovery-api.md) / [근거 수집 스크립트](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/scripts/recovery/inspect_workflow.py) / [별도 Slow Query 분석 기록](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/docs/experiments/slow-query-workflow.md)

## UX 개선 근거

[5개 디자인 레퍼런스와 문구 점검](https://github.com/hsjni0110/db-fleet-ops/blob/742d477/docs/ux/recovery-workflow-review.md). 미지원 목적, 반복 상태, 계획 화면의 이력 제거. 복구 시각에 실제 시간대 표시. 검증 표에 행/건 단위 표시. SQL과 판정 근거는 펼치기 유지.

## 문서 보존 성공 기준

- 기존 절차·판정·측정 한계를 유지하고 과거 실행과 신규 HA 계획을 구분한다.
- 삭제된 증거는 존재했던 커밋에 연결하며 현재 실행 결과로 표시하지 않는다.
- 후속 확장은 [Replication · HA/DR 전체 계획](11-Replication-HA-DR-확장-계획.md)에서 관리한다.
