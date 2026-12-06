# 기본 배포의 MySQL 복구 워크플로

2026-12-06에 기본 배포의 관리 DB `target-mysql / orders`에서 확인한 절차다. 콘솔 `http://localhost:5173`, API `http://localhost:8080`, 기존 Worker와 Go Agent를 사용했다. 별도 복구 실험 API·파일 H2·쿠폰 고정 아카이브는 사용하지 않았다. 파일명은 유지하지만 복구 구현은 쿠폰 테이블에 의존하지 않는다.

## 확인 환경과 범위

| 항목 | 실제 대상 |
|---|---|
| 관리 DB | DB #1, `target-mysql:3306 / orders`, MySQL 8.0.41 |
| Agent | Agent #1, `db-fleet-agent`, 기본 Compose 배포 |
| Worker | `compose-worker-1` |
| 백업 | Job #31, 백업 Task #42, 백업 검증 #19 |
| 테이블 | `orders` 2행, `order_items` 2행 |
| 복구 시각 | 2026-12-06 16:48:40.673 KST |
| 최초 복구 | 복구 #1, Job #34 |
| 계획 수정 후 재복구 | 복구 #2, Job #38, 검증 통과 |

이 DB는 기본 배포의 LOCAL 관리 DB다. 고객 서비스 운영 DB나 외부 운영 서버를 대상으로 한 검증은 아니다. 원본에 장애·오류 데이터를 주입하지 않았다. 백업 이후 업무 변경이 없어 **이번 실행의 재생 대상 트랜잭션은 0건**이다. 실제 백업 복원·binlog 수집 및 범위 검사·복구 인스턴스 검증은 수행했으며, 변경 거래의 실제 재생 성능을 측정한 결과로 해석하지 않는다.

## 현재 복구 화면의 목적과 예시

- **오류 이전 데이터 확인**: 별도 DB에 복구. 원본 DB 변경 없음.
- **현재 DB의 오류 수정**: 현재 DB의 잘못된 값 수정. 미지원으로 선택 불가.
- **새 DB로 서비스 재개**: 복구한 DB로 서비스 연결 변경. 연결 변경 미지원으로 선택 불가.

화면의 설명용 예시는 13:50 주문 101 결제 30,000원, 14:00 결제 금액 0원으로 오류 변경, 14:05 주문 102 신규 접수다. 13:59:59까지 복구하면 주문 101은 30,000원이고 주문 102는 없다. 실제 데이터나 실행 결과로 표시하지 않는다. 실제 거래 목록에는 복구 시각 이후 미적용과 직접 제외를 구분한다.

![수정된 복구 목적과 오류 전후 거래 예시](../../output/playwright/recovery-deployment/09-recovery-purpose-example.png)

아래 1~8번 캡처는 실제 복구 실행 당시 기록이다. 현재 버튼명은 **계획 생성**, 목적명은 **오류 이전 데이터 확인**이다.

## 1. 사용할 백업의 검증 결과

좌측 **검증 → 백업 검증**에서 `target-mysql`을 선택한다. 백업 #31의 검증 통과와 테이블별 행 수를 확인한다. 기존 백업 자동 검증 흐름을 그대로 사용하며, 복구 결과를 검증하기 위한 새 백업은 만들지 않는다.

이번에는 기본 배포의 정상 백업 절차로 Job #31을 생성한 뒤 복구를 시작했다. 장애 발생 후 반드시 새 백업을 생성해야 한다는 절차가 아니다. 평소 생성·검증된 백업 중 원본 UUID와 binlog 좌표가 확인되는 백업을 복구 계획에서 선택한다.

![백업 검증 #19. 백업 Job #31, orders와 order_items 각각 2행, 기술 검증 통과.](../../output/playwright/recovery-deployment/01-backup-verification.png)

업무 검증은 `미적용 / 기준 없음`이다. 이 상태를 업무 규칙 통과로 표시하지 않는다.

## 2. 운영 작업에서 복구 시작

좌측 **운영 작업 → 복구**를 선택하고 `target-mysql (#1)`에서 **복구 계획**을 선택한다. 검증 메뉴는 결과 조회 진입점이고, 복구 계획·실행은 운영 작업에서 시작한다.

![운영 작업의 복구 유형과 대상 DB 선택.](../../output/playwright/recovery-deployment/02-operation-entry.png)

## 3. 복구 계획

**오류 이전 데이터 확인**와 복구 시각을 선택한 뒤 **계획 생성**를 누른다. Agent가 실제 백업 파일의 체크섬과 원본 서버 UUID를 확인하고, 백업 좌표 이후 binlog를 수집한다. 운영자가 경로·파일명·바이트 위치·검증 SQL을 입력하지 않는다.

계획에는 백업 #31, 복구 가능 구간, 테이블별 기대값과 재생 대상 거래가 표시된다. 이번 목표 시각의 기대값은 `orders=2`, `order_items=2`이며 재생 대상 거래는 없다. **적용할 변경과 검증 기준 확인** 후 **복구 실행**을 선택한다.

![실제 백업과 binlog에 근거한 복구 계획. 두 테이블의 기대 행 수와 재생 대상 0건 표시.](../../output/playwright/recovery-deployment/03-recovery-plan.png)

거래가 있는 경우 테이블·변경 행 수·COMMIT 시각을 표시한다. 제외 거래를 선택하면 새 계획을 계산하며, 이전 확인은 해제된다. 제외 거래 이후의 업무 의존성을 일반 엔진이 증명할 수 없으면 실행을 차단한다. DDL·STATEMENT·다중 스키마 거래 등 지원 범위를 벗어난 이벤트도 조용히 생략하지 않는다.

## 4. 복구 실행

**복구 실행** 한 번으로 Worker가 `복원 → binlog 재생 → 검증` Task를 순서대로 배정한다. Go Agent가 별도 복구 인스턴스를 생성하며 원본 DB 데이터 볼륨을 덮어쓰지 않는다. 실행 중에는 현재 단계만 확인하면 된다.

![실제 Go Agent 복원 Task 실행 중인 화면.](../../output/playwright/recovery-deployment/04-recovery-execution.png)

복원 성공만으로 검증 통과가 되지 않는다. 재생 단계 이후 `super_read_only=ON`인 동일 인스턴스에서 검증한다. 복원·재생 중 lease가 만료되면 같은 인스턴스에 자동 재적용하지 않고 신규 인스턴스 복구가 필요하다.

## 5. 검증 결과

계획의 기대값과 복구 인스턴스의 실제값을 비교한다. 최초 실행에서 `orders=2`, `order_items=2`, 테이블 무결성 검사가 모두 통과했다. 오류 이전 데이터 확인 목적의 마지막 동작은 **검증 결과 내보내기**다.

![기본 배포의 실제 복구 검증 통과. 각 테이블 기대값과 실제값이 일치한다.](../../output/playwright/recovery-deployment/05-verification-passed.png)

[최초 검증 결과 JSON](../../output/recovery-deployment/recovery-passed.json) · [백업 Job 결과](../../output/recovery-deployment/backup-job.json)

## 6. 행 누락 시 차단과 다음 동작

실패 화면 확인을 위해 **네트워크가 격리된 복구 후보에만** `order_items` 1행 누락을 만들고 재검증했다. 원본 `orders` DB에는 변경하지 않았으며, 원본 두 테이블 데이터의 SHA-256이 검사 전후 동일함을 확인했다. 이 오류 주입은 기능 검증이며 운영자가 복구할 때 수행하는 절차가 아니다.

결과 첫 줄에 `order_items 행 수 불일치 · 기대값 2 / 실제값 1`이 표시된다. 데이터 불일치 상태에서는 승인·서비스 전환·단순 재검증 API가 409를 반환한다. 운영자에게는 **복구 계획 수정**을 제공한다.

![복구 후보의 order_items 행 누락. 기대값·실제값과 복구 계획 수정 동작.](../../output/playwright/recovery-deployment/06-verification-failed.png)

[누락 검사 결과 JSON](../../output/recovery-deployment/recovery-missing-row.json)

권한·연결 문제로 검사를 실행하지 못한 경우는 `검증 실행 오류`로 구분하고 **재검증**을 제공한다. 데이터가 잘못된 경우에 같은 검사만 반복하도록 안내하지 않는다.

## 7. 계획 수정 후 신규 인스턴스 복구

실패 결과의 **복구 계획 수정**으로 이동하면 복구 목적과 시각이 유지된다. **계획 생성**로 기대값을 다시 확인하고 **복구 실행**을 선택한다. 이번 누락은 원래 계획이 아닌 복구 후보에 주입한 오류이므로 목표 시각은 그대로 유지했다.

![실패 결과에서 이동한 복구 계획. 목적과 밀리초 단위 복구 시각 유지.](../../output/playwright/recovery-deployment/07-plan-revision.png)

복구 #2 / Job #38은 신규 인스턴스에 백업을 복원하고 동일 목표 시각으로 검증했다. `orders=2`, `order_items=2`, 테이블 무결성 모두 통과했다. 실패한 복구 #1은 이력에 보존된다.

![신규 인스턴스 재복구 완료. 두 테이블의 기대값과 실제값 일치.](../../output/playwright/recovery-deployment/08-recovery-passed.png)

[최종 복구·Job·백업 근거 JSON](../../output/recovery-deployment/workflow-evidence.json). 이 자료는 읽기 전용 [근거 수집 스크립트](../../scripts/recovery/inspect_workflow.py)로 수집했다. 최종 확인: Java 테스트 330개 통과, Go 전체 테스트 통과, Vue/TypeScript 빌드 통과. 별도 SQL 확인으로 DECIMAL 소수부 차이가 데이터 fingerprint에 반영됨을 확인했다.

## 구현 범위

- MySQL 8.0 논리 백업·ROW binlog 지원. DB명·테이블명·백업 파일 경로를 복구 엔진에 고정하지 않는다.
- 백업 당시 host·port·schema·Agent·server_uuid와 현재 원본을 대조한다. 다른 원본의 백업과 로그를 섞지 않는다.
- 기대 행 수는 검증된 백업과 재생할 트랜잭션에서 계산한다. 테이블 무결성과 행 수만으로 업무 의미의 정합성을 보장하지 않는다.
- 업무 규칙은 기존 검증 프로파일에서 가져오며, 규칙이 없는 DB의 서비스 전환 승인은 차단한다.
- 운영 DB 보정은 업무별 수정 정책이 필요하므로 현재 선택 불가다. 실제 서비스 라우팅은 미연동이다. 이번 검증은 복구 후보 검증까지이며 운영 전환 완료가 아니다.
- 다른 DBMS는 별도 백업·로그 처리 어댑터가 필요하다. 다른 MySQL 스키마·테이블명은 동일 엔진을 사용한다.

[API·배포 설정](../api/recovery-api.md) · [Go Agent 구성](../../agent-go/README.md)

## 정리한 이전 구성

별도 복구 API 18080, 파일 H2, 호스트 실행 Agent, 임시 원본 컨테이너와 이전 복구 후보를 정리했다. 중지된 게임 A·B·PITR 실험 컨테이너를 제거하고 기본 배포의 해당 DB 등록을 비활성화했다. 기존 DB 데이터 볼륨과 기본 배포 메타데이터는 보존했다.

이 문서에서 과거 고정 백업 #16 재생, 복구본을 다른 스키마로 복사한 뒤 재백업·검증하는 절차, 별도 Python 복구 실행, 게임 A·B 실험 구성 및 이전 규모·장애 측정 수치를 제거했다. 아래 Slow Query 화면은 별도의 최신 진단 기록으로 구분한다.

## Slow Query 분석 화면 기록

### Slow Query 분석 워크플로

진입점은 **DB 상세 → Slow Query 분석** 탭 하나입니다. SQL 실행 목록에서 Duration을 비교한 뒤 개별 실행을 선택하고, 해당 실행의 `Lock Wait` 또는 `실행계획`으로 원인을 추적합니다. DB, 스냅샷, SQL 실행 식별자는 다음 화면에 자동 전달되므로 세션 번호나 진단 SQL의 직접 입력은 필요하지 않습니다.

아래는 **2026-12-06 개선된 콘솔에서 직접 조작한 화면 캡처**입니다. 등록명은 `coupon-mysql-local`, 실제 접속 대상은 격리 MySQL `127.0.0.1:3319`의 `coupon_lab` 스키마입니다. 이전 실험용 등록은 삭제 API 정책에 따라 비활성화하고 새로 등록했습니다. 이 진단 캡처는 API 8092의 별도 진단 기록이며, 위 기본 배포 API 8080의 복구 Job·DB 번호와 섞지 않습니다.

| 사례 | 스냅샷 | 선택한 실행 | 확인할 원인 |
|---|---|---|---|
| Lock Wait | #17, 15:51:21 KST | Session 106, `UPDATE … WHERE id=1` | Blocking Session 105의 미완료 트랜잭션 |
| 인덱스 추가 전 | #24, 15:54:58 KST | Session 125, `UPDATE … WHERE owner_id=98000` | 조건 컬럼 인덱스 부재에 따른 전체 인덱스 스캔 |
| 인덱스 추가 후 | #29, 15:55:51 KST | 같은 Session 125의 후속 실행 | `idx_coupon_owner` 선택 및 실제 검사 행 수 감소 |

첨부한 스냅샷 JSON은 해당 재현 연결의 원본 행을 발췌한 자료이며, 전체 서버 실행 이력과 수집 설정은 제외했습니다. 소요 시간은 초 단위, 시각은 KST, 실행 통계는 개별 실행 기준입니다. `Query Digest 누적 통계`는 별도 펼침 영역입니다. 아래 두 사례는 서로 다른 실행이므로 잠금 대기 시간과 스캔 시간을 합쳐 하나의 지연으로 해석하지 않습니다.

[UX 레퍼런스 6개 및 표현 규칙](../ux/slow-query-analysis.md) / [재현 스크립트](../../scripts/diagnosis-flow-experiment.py)

두 사례의 읽기 순서는 다음과 같습니다. 각 캡처에서 확인한 값과 다음 버튼을 바로 이어 설명합니다.

| 출발점 | 분석 경로 | 도달한 결론 |
|---|---|---|
| Session 106의 완료 UPDATE, 24.816초 | 분석 → 차단 세션 분석 → Session 105 SQL 이력 → 차단 세션 Trace | 행 잠금 대기 관측, COMMIT 전 합성 대기 24.773초 |
| Session 125의 UPDATE, 1행 변경 / 100,000행 검사 | 분석 → 실행계획 → PRIMARY 구성 → 개선 후 실행 → 결과 비교 | PRIMARY 전체 스캔, 조건 인덱스 추가 후 검사 행 수 1 |
| 이미 종료된 Session 106 | 당시 Lock Wait → 현재 상태 확인 → 진단 SQL 및 원본 결과 | 당시 차단 관계 보존, 현재 대기 해제 확인 |

#### SQL 목록에서 분석 대상 선택

`조회 시점`을 **이력**으로 선택하고, `2026-12-06 15:00:00 ~ 17:00:00`과 SQL `UPDATE coupon`으로 조회합니다. 기간 내 스냅샷을 통합한 목록에서 **Duration 24.816 s, 완료, Session 106, Lock Wait 관측** 행의 **분석 →**를 선택합니다. 동일 실행의 반복 관측은 한 행으로 표시됩니다. 목록은 수집된 실행을 Duration 내림차순으로 보여주며, 임계값을 넘은 실행만 따로 확정한 목록은 아닙니다.

![기간 통합 SQL 실행 목록. Duration 24.816초, Lock Wait 관측, Session 106의 분석 버튼 선택.](../../output/playwright/slow-query-ux/review-fixed-list.png)

로컬 환경이 실행 중이면 [동일 목록 열기](http://localhost:5179/databases/2/investigate?mode=past&from=2026-12-06T15%3A00&to=2026-12-06T17%3A00&q=UPDATE%20coupon)가 가능합니다. 링크의 DB ID와 스냅샷 번호는 이 재현 환경에 한정됩니다.

#### Lock Wait 감지에서 Blocking Session 확인

선택한 SQL은 완료 기록 기준 **Execution Time 24.816 s**입니다. `분석 요약`에 **Blocking Session 105의 행 잠금 대기 관측**이 표시됩니다. **차단 세션 분석 →**를 선택하면 잠금 관계가 수집된 `15:51:21` 관측으로 자동 이동합니다. 당시 **Elapsed Time 1.041 s**, `Rows Examined 0`, `Rows Affected 0`은 완료 통계와 구분됩니다. 검사 행 수가 적다는 사실만으로 원인을 확정하지 않고, 실제 대기 관계를 확인하는 단계입니다.

![완료 실행 통계와 당시 Blocking Session 105의 Lock Wait 관측. 차단 세션 분석으로 이동.](../../output/playwright/slow-query-ux/review-fixed-summary.png)

`Lock Wait` 화면은 **Waiting Session 106 → Blocking Session 105**, **Blocking Transaction 1897**을 같은 표에서 보여줍니다. 대상은 `coupon_lab.coupon`, 인덱스는 `PRIMARY`, Lock Data는 `1`, 양쪽 Lock Mode는 `X,REC_NOT_GAP`입니다. `Lock Wait 시작`과 `Transaction 시작`은 별도 행이며, 이 사례에서는 둘 다 `15:51:19`에 해당합니다. Waiting Transaction 시작은 수집하지 않은 값이므로 `미수집`으로 표시됩니다.

**Blocking Session SQL 이력**을 펼치면 `Idle Transaction / Lock 보유`와 이미 완료한 UPDATE를 확인할 수 있습니다. 현재 실행 SQL이 없다는 사실은 열린 트랜잭션이 없다는 뜻이 아닙니다.

![Waiting Session 106과 Blocking Session 105, Transaction 1897, PRIMARY의 Lock Data 1, 완료된 차단 세션 SQL 이력.](../../output/playwright/slow-query-ux/review-fixed-locks.png)

**화면에서 확인한 원인: Session 106의 UPDATE가 Session 105의 트랜잭션이 보유한 행 잠금을 기다리는 상태.** 잠금 관계는 [스냅샷 #17 원본](../../output/playwright/slow-query-ux/lock-observation.json)의 `locks`, 트랜잭션과 SQL 이력은 `transactions`, `history`로 대조할 수 있습니다. 이 실행에서 재현한 것은 한 단계 차단 관계입니다.

#### Blocking Session에서 COMMIT 지연 사유 확인

같은 화면의 **차단 세션 105의 Trace →**를 선택합니다. Trace 상단에서 분석 대상 Session 105와 기준 SQL Session 106을 구분합니다. 선택 SQL과 차단 세션의 Trace 전환 버튼으로 조회 대상을 변경할 수 있습니다.

요청 `coupon-blocker-request`에서 SQL 실행 뒤 **외부 호출 대기 (실험) 24.773 s**, 이후 **COMMIT 0.026 s**가 확인됩니다. COMMIT 실행 자체가 24초 걸린 것이 아니라, COMMIT을 호출하기 전에 약 24.773초 대기한 사례입니다.

![Blocking Session Trace. UPDATE 이후 외부 대기 24.773초, 이어서 COMMIT 0.026초 확인.](../../output/playwright/slow-query-ux/review-fixed-trace.png)

**DB 근거는 잠금 보유 트랜잭션, Trace 근거는 COMMIT 전 대기 구간입니다.** Trace는 재현 클라이언트가 해제 신호를 기다린 합성 기록이며 실제 결제 API 호출이 아닙니다. 이 사례의 최종 대기 UPDATE 소요 시간은 원본 완료 기록에서 24.8155초입니다. 스냅샷의 1.0406초와 합산하지 않습니다. [Trace 원본](../../output/playwright/slow-query-ux/request-trace.json) / [해제 후 완료 기록](../../output/playwright/slow-query-ux/released-observation.json).

Trace가 연계되지 않은 환경에서는 화면에 `연계 Trace 없음 / 애플리케이션 Trace 수집 필요`가 표시됩니다. 그 경우 인계 가능한 결론은 차단 트랜잭션 식별까지이며 COMMIT 지연 사유는 미확인입니다.

#### Rows Examined에서 실행계획 원인 확인

SQL 목록으로 돌아가 **Rows Examined 100,000, Session 125, 실행 시작 15:54:57** 행의 **분석 →**를 선택합니다. 선택된 관측은 `15:54:58`이며 SQL은 `UPDATE coupon SET note=note+1 WHERE owner_id=98000`입니다. 개별 실행 통계는 **Rows Affected 1 / Rows Examined 100,000 / Execution Time 0.021 s**입니다. 원본 시간은 `0.0212초`이며 화면에서는 소수점 셋째 자리로 표시됩니다.

**실행계획**을 선택하면 인덱스 추가 전에 저장한 예상 계획이 열립니다. 요약의 **인덱스 전체 스캔 / coupon**과 실제 검사 행 수를 대조합니다. 이 사례를 다시 따라갈 때는 **예상 계획 조회 (EXPLAIN)**을 누르지 않습니다. 해당 버튼은 현재 인덱스 조건으로 새 계획을 조회하는 동작입니다.

![인덱스 추가 전. 실제 100,000행 검사, 1행 변경. 저장된 예상 계획은 Access Type index, PRIMARY, Estimated Rows 90,183. 인덱스 전체 스캔 요약과 구성 보기 버튼 확인.](../../output/playwright/slow-query-ux/review-fixed-plan.png)

| 화면 항목 | 관측값 | 해석 |
|---|---|---|
| Rows Examined / Rows Affected | 100,000 / 1 | 한 행 변경을 위해 넓은 범위 검사 |
| Access Type | `index` | 인덱스 전체 스캔. 선택적인 인덱스 검색을 의미하지 않음 |
| Index | `PRIMARY` | `owner_id` 조건용 인덱스가 아닌 기본 키 인덱스 선택 |
| Estimated Rows | 90,183 | 옵티마이저 예상치. 실제 검사한 100,000행과 별도 값 |

이는 **짧은 로컬 실행에서도 검사량의 비효율을 확인하는 예시**입니다. 21.2ms를 모든 운영 환경의 Slow Query 기준이라고 주장하지 않습니다. 완료 후 조회한 계획은 화면 문구 그대로 `저장된 예상 실행계획 / 조회 당시 조건`이며, 실행 당시 저장된 런타임 계획으로 취급하지 않습니다. 캡처의 실행계획 근거는 인덱스 추가 전 조회 결과입니다.

[인덱스 추가 전 스냅샷](../../output/playwright/slow-query-plan/lock-observation.json) / [EXPLAIN 원본](../../output/playwright/slow-query-plan/before-plans.json)

#### 실행계획에서 인덱스 구성 확인

계획의 **PRIMARY / 구성 보기 →**를 선택하면 같은 실행에 저장된 인덱스 관측이 열립니다. 인덱스 구성에는 `PRIMARY`, `Sequence 1`, `Column id`만 있습니다. SQL의 `WHERE owner_id=98000`과 비교하면 검색 조건의 `owner_id`를 선두 컬럼으로 가진 인덱스가 없음을 확인할 수 있습니다.

![실행계획에서 연계한 인덱스 구성. PRIMARY(id)만 존재하고 owner_id 인덱스는 없음.](../../output/playwright/slow-query-ux/review-fixed-indexes-before.png)

**확인한 원인: 조건 컬럼에 맞는 인덱스 부재와 PRIMARY 전체 스캔에 따른 과도한 검사 행 수.** 인덱스 유무만으로 결론을 내린 것이 아니라, 개별 실행 통계와 EXPLAIN을 함께 확인한 결과입니다. [인덱스 조회 원본](../../output/playwright/slow-query-plan/before-indexes.json).

#### 인덱스 추가 후 동일 SQL 비교

격리된 재현 스크립트에서 `CREATE INDEX idx_coupon_owner ON coupon(owner_id)`를 수행한 뒤 동일 SQL을 다시 실행했습니다. 인덱스 생성과 UPDATE 실행은 기본 진단 버튼에 포함된 동작이 아닙니다.

SQL 목록에서 같은 Session 125의 **실행 시작 15:55:51, Rows Examined 1** 행을 분석하면 **Rows Examined 1 / Rows Affected 1 / Execution Time 0.005 s**입니다. 원본 시간은 `0.0047초`입니다. 새 EXPLAIN은 **Access Type `range`, Index `idx_coupon_owner`, Estimated Rows `1`**을 보여줍니다.

![인덱스 추가 후. 실제 검사 행 수 1, range 접근, idx_coupon_owner 선택, 예상 검사 행 수 1.](../../output/playwright/slow-query-ux/review-fixed-plan-after.png)

`idx_coupon_owner / 구성 보기 →`를 누르면 `Column owner_id`, `Sequence 1`을 확인할 수 있습니다. [개선 후 계획 원본](../../output/playwright/slow-query-plan/after-plans.json) / [개선 후 인덱스 원본](../../output/playwright/slow-query-plan/after-indexes.json).

이전 실행의 `분석 요약 → 개선 전후 비교`에서 **비교 기준 저장 → 결과 비교**를 선택하면 동일 SQL의 후속 완료 실행을 비교합니다. 비교 기간에 두 실행이 포함되어야 합니다.

![동일 SQL 전후 비교. Execution Time 0.021초에서 0.005초, Rows Examined 100,000에서 1로 감소.](../../output/playwright/slow-query-ux/review-fixed-comparison.png)

**이 사례의 핵심 검증값은 검사 행 수 100,000 → 1과 실행계획의 접근 경로 변경입니다.** 단일 실행의 시간 차이를 일반적인 성능 향상률로 확대하지 않습니다. [개선 후 실행 통계 원본](../../output/playwright/slow-query-plan/improved-observation.json).

#### 이미 종료된 Lock Wait와 당시 근거 재확인

조회 시점을 **이력**으로 두고 Session 106의 **분석 → 차단 세션 분석 →**를 선택합니다. `Lock Wait → 현재 상태 확인`을 누르면 **Blocking Session 105의 Lock Wait 해제 확인 / 스냅샷 보존**이 표시됩니다. 현재 대기가 없더라도 당시의 `106 → 105` 관계는 그대로 남습니다. 이는 차단 관계 해제 확인이며, 연결 자체의 종료를 단정하는 문구가 아닙니다.

![현재는 대기가 없지만 스냅샷의 Session 106과 105 차단 관계는 보존된 화면.](../../output/playwright/slow-query-ux/review-fixed-released.png)

`진단 SQL 및 원본 결과 → Lock Wait`를 펼치면 그 관측에서 실행한 SQL, 조회 시각, 조건, 원본 결과를 확인할 수 있습니다. 같은 DB·스냅샷·실행 정보를 이어 사용하므로 세션 번호를 복사할 필요가 없습니다.

![선택한 차단 관계의 근거 영역 캡처. 실행한 진단 SQL, 관측 시각, Waiting Session 106과 Blocking Session 105 결과 확인.](../../output/playwright/slow-query-ux/review-fixed-evidence.png)

이 사례의 인계 내용은 **“15:51:21 스냅샷에서 Session 106이 Transaction 1897의 행 잠금을 대기함. Blocking Session 105의 합성 Trace에서 COMMIT 전 24.773초 대기 확인. 현재 해당 대기 관계 해제.”**입니다. Trace가 없다면 마지막 원인 설명은 미확인으로 남겨야 합니다.

`스냅샷 내 대기 없음`, `당시 수집하지 않음`, `조회 권한 부족`, `수집 비활성`, `실행 종료`, `조회 실패`는 서로 다른 상태입니다. 관측 자체가 없는 시각을 대기가 없었던 시각으로 해석하지 않습니다.

#### 수집·연동 조건과 확인 범위

- 수동 관측과 선택적으로 켠 주기 수집을 메타데이터 DB에 저장합니다. `DB_FLEETOPS_INVESTIGATION_DATABASE_IDS=1,2`와 `DB_FLEETOPS_INVESTIGATION_INTERVAL_MS=30000`으로 수집 대상과 간격을 지정합니다. 기본값은 자동 수집 없음입니다. API·Worker 중 한 인스턴스에만 설정하세요. 과거 조회를 유지하려면 메타데이터 DB도 영속 저장소여야 합니다. 기본 메모리 H2는 재시작하면 사라집니다.
- Performance Schema 수집이 활성화되고 조회 계정에 필요한 시스템 테이블 권한이 있어야 합니다. 수집 설정을 진단 버튼이 임의로 변경하지 않습니다. 각 실행 수집원은 최대 500행, 과거 조회는 최대 7일·최근 200개 관측입니다. 요청 로그는 관측한 서버·스레드 범위로 검색하고 연결 사용 시간까지 대조합니다. 표본 사이의 실행은 놓칠 수 있으며, 보존 기간·저장 용량 운영 정책은 별도로 관리해야 합니다.
- 요청 로그는 `POST /api/v1/database-instances/{db}/investigations/request-traces`에 `requestId`, `traceId`, `serverUuid`, `threadId`, `sessionId`, `connectionAcquiredAt`, `connectionReleasedAt`, `spans`를 전달해 연동합니다. [실험 로그 JSON](diagnosis-20261206/request-trace.json)이 입력 형식 예제입니다. 실제 앱·APM 로그를 자동으로 가져오는 커넥터는 포함하지 않았습니다. 연결 풀은 연결 사용 구간을 요청별로 기록해야 합니다.
- 실행 시각은 같은 관측에서 얻은 MySQL 타이머와 UTC 시각을 대조해 환산한 **추정 시각**입니다. 잠금·트랜잭션의 시작 시각은 MySQL이 제공한 값입니다. 현재 캡처 환경의 날짜 입력은 KST이며 화면 시각과 진단 근거 시각은 KST로 통일했습니다. 저장된 원본 JSON 시각은 UTC입니다. 각 진단 SQL은 순차 조회이므로 전체 스냅샷이 하나의 원자적 DB 시점을 뜻하지 않습니다.
- 현재 계획은 실행 식별자를 전후 확인한 `EXPLAIN FOR CONNECTION`입니다. Prepared statement 등 지원하지 않는 조건이나 이미 종료된 실행은 확인 불가로 남깁니다. 완료 SQL은 저장된 계획 또는 새 예상 계획으로 구분합니다. 잘림·바인딩 누락·함수 호출·괄호가 있는 복잡한 SQL·다중 문장은 자동 예상 계획에서 보수적으로 제외합니다. `EXPLAIN ANALYZE`와 원래 DML 실행은 제공하지 않습니다. SELECT 예상 계획에는 읽기 전용 트랜잭션을 추가 적용합니다. MySQL은 `EXPLAIN UPDATE`도 읽기 전용 트랜잭션에서 거부하므로 UPDATE에는 위의 SQL 제한을 적용한 `EXPLAIN`만 보냅니다.
- 별칭·명시적 스키마를 해석할 수 있는 계획은 실제 테이블 인덱스로 연결합니다. 파생 테이블이나 확정할 수 없는 이름은 정보 부족으로 표시합니다. 비교의 `LOCK_TIME`은 InnoDB 행 잠금 대기 전체 시간이 아니므로 이를 행 잠금 개선 수치로 해석하지 않습니다.

이번 UX 검증: Vue/TypeScript 빌드 통과, 실제 MySQL의 Lock Wait 추적과 인덱스 추가 전후 EXPLAIN 확인, 개선된 데스크톱 화면 캡처.

MySQL 기준: [statement 실행·타이머](https://dev.mysql.com/doc/refman/8.0/en/performance-schema-events-statements-current-table.html), [현재 연결의 계획과 제약](https://dev.mysql.com/doc/refman/8.0/en/explain-for-connection.html), [EXPLAIN 중 저장 함수 평가 가능성](https://dev.mysql.com/doc/refman/8.0/en/derived-tables.html).
