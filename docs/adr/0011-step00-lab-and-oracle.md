# ADR-0011. 제어부 구현 전 격리 실험과 독립 판정기

**상태:** 채택 · Step 00 실제 MySQL 검증 · **날짜:** 2026-12-11

## 결정과 한 줄 근거

Compose의 고정 3노드 GTID 비동기 복제와 Python 거래 판정기를 먼저 만든다. **자동 제어 성공을 테스트하려면 제어부와 독립적인 실패 판정 기준이 먼저 필요하다.**

Compose는 이 단계의 고정 초기 환경만 소유한다. 동적 Replica 생성은 ADR-0007에 따라 이후 Agent 어댑터가 맡는다. 기존 Spring/Go/Vue 제품 코드에는 실험 전용 로직을 넣지 않는다. 표준 라이브러리와 MySQL 연결용 PyMySQL을 사용하고 실제 DB 수용 테스트는 Python unittest로 실행한다. Java 장애 테스트 source set은 Java 기능을 구현할 때 연결한다. 이후 ADR-0013 재계획에 따라 Step 01의 `platformAcceptanceTest`가 제품 수용 진입점이며 Step 00 Python 도구 테스트는 유지한다.

## 대안과 비용

지금 Topology/Controller/UI까지 구현하면 판정기 오류와 제어 오류를 구분하기 어렵다. 매 쿼리마다 Docker CLI를 실행하면 프로세스 비용이 읽기 측정을 왜곡하므로 지속 DB 연결을 사용한다. Python 실행 환경과 의존성 설치가 추가되는 비용이 있다.

## 데이터 비교 계약

실험 쓰기 발생기를 종료하고 Primary의 `super_read_only`를 실제로 설정한 뒤 GTID를 취득한다. Replica가 해당 집합을 적용한 뒤 일관된 스냅샷을 읽고 Primary의 이전 설정을 복구한다. 이것은 접근 가능한 실험 DB의 오프라인 비교 절차이며 네트워크 분할에 대한 외부 fencing 보장이 아니다. 계정에는 DDL 권한을 주지 않는다.

요청 ID는 binary collation으로 Python 원장과 같은 식별 의미를 유지한다. 재시도 전/후 증거를 따로 저장하고 snapshot별 원장 위치를 고정한다. 저장 결과 JSON까지 비교한다. binlog 미기록 삭제는 GTID가 같아도 데이터 유실을 잡는지 확인하는 대조군이다. 복원 시 물리 PK까지 보존해야 후속 ROW 복제가 깨지지 않는다. 원장 누락·GTID 대기 실패는 PASS가 아니다.

## 성공 기준과 결과

정상 거래 PASS, 의도적 유실 FAIL 유지, 동시 재시도 업무 효과 1회, UNKNOWN 재시도 중복 0, 쓰기 차단/복원 테스트를 실제 MySQL에서 통과했다. [실행 안내](../../scripts/ha/README.md)와 [측정 결과](../plans/replication-ha/00-result.md)를 따른다. 이 결과는 자동 HA/자동 증설 구현이나 무손실 비동기 복제를 뜻하지 않는다.
