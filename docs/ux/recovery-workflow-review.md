# 복구 워크플로 UX 점검

2026-12-06. 범위: 운영 작업의 복구 계획, 복구 실행, 복구 검증 결과와 SQL 규칙 편집. Vue 3와 Element Plus의 기존 컴포넌트 및 색상 토큰 유지. 저장소 내 AGENTS.md와 별도 디자인 규약은 발견되지 않았다. 외부 제품은 공식 문서의 콘솔 절차와 공개 화면을 참고했으며 유료 콘솔에 직접 접속한 평가는 아니다.

## 디자인 레퍼런스 5개

| 레퍼런스 | 확인한 흐름 | 적용 |
|---|---|---|
| [AWS RDS PITR](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PIT.html) | DB 선택 후 최신 시각 또는 지정 시각 입력. 지역 시간대 표시. 별도 인스턴스 생성 | 복구 가능 구간과 실제 브라우저 시간대 표시. 파일 위치 대신 시각 입력 |
| [Azure SQL 복구](https://learn.microsoft.com/en-us/azure/azure-sql/database/recovery-using-backups?view=azuresql-db&tabs=azure-portal) | DB 개요의 Restore에서 시작. 복구 원본과 시각 지정. 새 DB 생성 | DB 문맥 유지. 원본 변경 여부를 계획 화면에 명시 |
| [Google Cloud SQL PITR](https://docs.cloud.google.com/sql/docs/mysql/backup-recovery/pitr) | 인스턴스에서 Create clone 진입, 이전 시각 지정 후 생성. 시각 기반 복구 권장 | 사용 가능한 복구 방식 하나만 노출. binlog 위치는 상세로 분리 |
| [Supabase 백업 복구](https://supabase.com/docs/guides/platform/backups) | 백업 선택 후 확인, 실행 완료 알림. 복구에 따른 중단 안내 | 실행 전 계획 확인과 실행 후 결과 구분. 복원 종료와 데이터 검증 통과 구분 유지 |
| [Neon Instant restore](https://neon.com/docs/postgres/backup-restore/branch-restore) | 시각 선택 → Next → 확인 → Restore. Time Travel Assist로 복구 시점 확인 | 계획 확인 후 실행. 예상 결과와 실제 결과 비교, SQL 근거 접근 유지 |

외부 제품의 인프라 설정이나 원본 덮어쓰기는 복제하지 않았다. 이 제품의 격리 인스턴스 복구와 Job → Worker → Go Agent 구조를 유지한다. 외부 UI의 복구 완료가 업무 검증 통과를 의미한다고 해석하지 않는다.

## 발견 사항과 수정

| 중요도 | 영역 | 위치 | 이전 | 수정 | 이유 |
|---|---|---|---|---|---|
| HIGH (수정 완료) | 레이아웃 | `db-fleetops-console/src/pages/RecoveryPage.vue:156` | 320px에서 결과 표 오른쪽 값 가림 | 좁은 화면에서 항목별 세로 배치 | 기대값/실제값 접근 보장 |
| MEDIUM | 구조/문구 | `db-fleetops-console/src/pages/RecoveryPage.vue:104` | 하나만 선택 가능한 목적 카드 3개 | 지원 목적 하나와 복구 범위 표시 | 불필요한 선택 판단 제거 |
| MEDIUM | 구조 | `db-fleetops-console/src/pages/RecoveryPage.vue:106` | 큰 예시 표와 전체 복구 이력 | 2줄 예시, 이력은 검증 메뉴 사용 | 시각 입력과 계획 확인을 우선 노출 |
| MEDIUM | 문구 | `db-fleetops-console/src/pages/RecoveryPage.vue:152` | 상태/목적 반복, INSPECT에도 전환 차단 표시 | 결과 요약 한 번, 해당 목적에만 전환 정보 | 실제 가능한 다음 작업과 일치 |
| MEDIUM | 문구 | `db-fleetops-console/src/pages/RecoveryPage.vue:156` | 행 수와 위반 수 모두 단위 없는 숫자 | 행/건 표시, 기대값/실제값 비교 | 판정 근거를 즉시 해석 |
| MEDIUM | 접근성 | `db-fleetops-console/src/components/RecoveryRuleEditor.vue:26` | 보이는 라벨과 접근성 이름의 단어 순서 불일치 | 규칙 이름 N / 검증 SQL N | 음성 조작에서 보이는 라벨 유지 |
| LOW | 문구 | `db-fleetops-console/src/pages/RecoveryPage.vue:119` | 현재 시간대 | Asia/Seoul 등 실제 IANA 시간대 | 시각 해석의 모호함 제거 |
| LOW | 구조 | `db-fleetops-console/src/pages/RecoveryPage.vue:152` | 기대 행 수 공식 상시 노출 | 검증 SQL 및 판정 기준 내부 | 기본 화면에는 결과 판단 정보 집중 |

## 텍스트 유지 기준

- 상시 표시: 원본 변경 여부, 복구 시각/가능 구간, 실제 기대값/실제값, 오류와 다음 동작.
- 접기: SQL 원문과 판정 근거, binlog 위치, 인스턴스 식별자와 데이터 해시.
- 삭제: 미지원 목적 카드, 반복 상태 제목, 계획 화면의 이력 복제, 결과와 관계없는 전환 안내, 단계명을 반복하는 설명.
- 예시는 실제 기록과 구분되는 `예시` 표기 유지. 복구 시각 이후 정상 거래도 미포함이라는 핵심만 유지.

## 점검 범위

| 영역 | 근거 | 범위 |
|---|---|---|
| 접근성 | Vue 라벨/네이티브 details와 input, 브라우저 접근성 트리, Enter로 패널 토글 | 스크린리더 음성 및 전체 키보드 경로 미검증 |
| 레이아웃 | 실제 복구 계획/규칙/성공/실패 화면 | 아래 실행 기록 참조 |
| 문구 | RecoveryPage.vue, RecoveryRuleEditor.vue와 실제 API 결과 | 복구 주 흐름 점검. 모든 서버 예외 문구는 미검증 |
| 타이포그래피 | 기존 폰트 유지, SQL 줄바꿈, 결과 표 단위 | OS별 폰트 및 확대 조합 미검증 |
| 색상 | 기존 의미 토큰과 상태 텍스트 유지 | 전체 색상 대비 수치 측정 미검증 |
| UI | 기존 카드/표/버튼 유지, 신규 애니메이션 없음 | 별도 모션 변경 없음 |

검증 근거와 최신 화면: [실제 복구 절차](../experiments/coupon-recovery.md).

## 실행 결과

- `npm run build --prefix db-fleetops-console`: Vue/TypeScript 및 Vite 빌드 통과. 기존 대형 번들 경고 존재.
- `git diff --check`: 통과.
- 실제 브라우저: 규칙 details의 Enter 토글, 계획 확인, 실행 전 체크, 복구 실행 확인. 복구 #6 / Job #75 네 검사 통과.
- 복구 #3: 기대 0건/실제 1건 표시, `복구 계획 수정`으로 시각 입력 화면 이동 확인.
- 1200px 결과 화면과 320px 결과 화면 직접 확인. 320px 단계명 과도한 줄바꿈 및 표 값 가림 수정 후 재캡처.
- [320px 결과 화면](../../output/playwright/recovery-deployment/ux-narrow.png). 데스크톱/규칙/실행/성공/실패 캡처는 운영 절차 문서에 반영.
- 미검증: 200% 브라우저 확대, 스크린리더 음성, 색상 대비 전수 측정, 비어 있지 않은 binlog 거래 목록의 좁은 화면. 이번 실제 재생 거래는 0건.

판정: **Approve — 확인한 복구 주 흐름과 문구 범위**. 발견한 화면 가림 수정 완료. 위 미검증 범위의 접근성 적합성을 보증하는 판정은 아님.
