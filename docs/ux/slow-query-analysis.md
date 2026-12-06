# Slow Query 분석 UX 개선

2026-12-06. 요청: 데이터 표현의 일관성, SQL 중심의 단일 진입점, DBMS 용어 유지.

## 공식 레퍼런스 비교

| 레퍼런스 | 확인한 방식 | 적용 |
| --- | --- | --- |
| [Datadog Query Samples](https://docs.datadoghq.com/database_monitoring/query_samples/) | 개별 실행 표, 지표 정렬, 샘플 상세 | Duration 내림차순 표에서 SQL 선택 |
| [Percona PMM Query Analytics](https://docs.percona.com/percona-monitoring-and-management/2/get-started/query-analytics.html) | Overview 선택 후 Details, Explain, Tables | 목록과 상세 분리, 선택한 SQL의 분석 탭 |
| [pganalyze Query Performance](https://pganalyze.com/docs/query-performance) | Query Samples와 EXPLAIN Plans 구분 | 개별 실행과 Query Digest 누적 통계 분리 |
| [AWS RDS SQL statistics](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/sql-statistics.html) | SQL 패턴을 묶은 digest와 시간 범위 통계 | 누적값의 집계 범위를 명시하고 기본 접기 |
| [Google Cloud SQL Query Insights](https://docs.cloud.google.com/sql/docs/mysql/using-query-insights) | 선택한 쿼리에서 계획과 연계 Trace 확인 | SQL 문맥을 유지한 계획, 인덱스, Trace 이동 |
| [Azure SQL Query Performance Insight](https://learn.microsoft.com/en-us/azure/azure-sql/database/query-performance-insight-use?view=azuresql) | 실행 시간이 긴 쿼리 확인 후 상세 조회 | 실행 시간순 목록에서 분석 시작 |

## 화면 규칙

- 목록과 상세를 동시에 노출하는 분할 카드 제거. SQL 목록 → SQL 상세 → 원인별 분석.
- 목록: SQL, Duration, Rows Examined, Status, Session ID 고정 열. 15행 페이지 처리.
- 상세: SQL 원문, 개별 실행 통계, 분석 탭의 고정 순서.
- Lock Wait: Waiting Session과 Blocking Session을 같은 행의 항목으로 비교.
- 실행계획, 인덱스, SQL 이력, Trace, 전후 비교에 같은 표 스타일 적용.
- 숫자 우측 정렬, 자릿수 구분, 소요 시간 초 단위, 시각 YYYY-MM-DD HH:mm:ss KST.
- 미수집, 대기 없음, 조회 실패 상태 구분 유지.
- 진단 SQL과 원본 결과는 펼침 영역. 요약 결론에서 실제 근거까지 접근 유지.
- 화면의 실행 통계는 개별 실행. Query Digest 누적값은 별도 펼침 영역.

## 로컬 검증 데이터

기존 등록에 DELETE API 적용(애플리케이션의 비활성화 방식), `coupon-mysql-local` 신규 등록. 실제 연결은 격리 MySQL `127.0.0.1:3319`, 스키마 `coupon_lab`. 새 DB ID는 2. 기존 관측 기록은 이전 등록에 보존하고 새 등록에서 Lock Wait와 실행 통계를 재수집.

## 캡처

- [SQL 목록](../../output/playwright/slow-query-ux/list.png)
- [실행 상세](../../output/playwright/slow-query-ux/detail.png)
- [Lock Wait](../../output/playwright/slow-query-ux/locks.png)
