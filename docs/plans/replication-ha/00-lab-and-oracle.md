# Step 00. 실험 환경과 거래 검증기

> 개발 당시의 설계·실행 기록이다. 현재 전략과 계측 방식의 변경 사항은 [기록 안내](README.md)와 [현재 실험 설명](../../ha/experiments.md)을 따른다.

**상태:** 구현·실험 완료 (Step 00 범위) · **선행:** 없음

**이유 한 줄:** 자동 제어를 만들기 전에 실제 복제 상태와 유실·중복을 판정할 독립 기준이 필요하다.

**목표:** 고정된 초기 Primary/Replica, 업무 요청 원장, 정상 읽기 부하 기준선을 확보한다.

[실험 목적과 결과](../../ha/experiments.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

신규 `infra/mysql/ha/compose.yml`, `scripts/ha/{workload,verify_consistency}.py`, `scripts/ha/schema.sql`, `scripts/ha/tests/`. 기존 테스트를 실행하되 전체 스키마 migration 도입은 실험의 선행 조건으로 두지 않는다.

초기 workload는 request_id·payload_hash·결과와 재고 변경 하나를 같은 트랜잭션으로 기록한다. 외부 원장에는 전송/응답/UNKNOWN을 기록한다. 읽기/쓰기/최신 읽기 연결을 구분하고 읽기 latency·RPS·오류율을 수집한다. MySQL 버전/digest·GTID·durability·계정·복제 필터 부재·DDL 제한을 manifest로 고정한다.

## 구현 체크리스트

- [x] 기존 Java/Go/콘솔 검증을 실행하고 전후 비교용 baseline을 기록한다.
- [x] 격리된 초기 3노드 GTID 복제와 정상 workload를 구성한다.
- [x] 정상·누락·중복·값 변경·UNKNOWN fixture의 검증기 assertion을 작성하고 실제 DB와 대조한다.
- [x] 재시도 전 생존 집합과 재시도 후 최종 집합을 별도로 저장한다. 원장 손실은 INCONCLUSIVE로 판정한다.
- [x] 가벼운 부하와 병목 부하를 측정해 읽기 p95 목표·노드당 처리량·Docker 자원 예산을 설정한다. 전후 동일 조건을 고정한다.
- [x] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

[실행 안내](../../../scripts/ha/README.md)에 환경 생성·설치·전체 테스트·부하 측정·원복 명령을 제공한다. 실제 MySQL 통합 테스트를 Python unittest로 실행한다. Java 제품 수용은 Step 01에서 `platformAcceptanceTest`로 등록한다([ADR-0011](../../adr/0011-step00-lab-and-oracle.md)). 테스트 0개/필수 Docker 미실행/skip을 PASS로 처리하지 않는다.

```bash
.venv-ha/bin/python -m unittest discover -s scripts/ha/tests -v
```

정상 거래를 실행한 뒤 격리된 사본의 거래 1개를 삭제한다. 검증 결과에서 누락 requestId를 확인하고 같은 거래를 다시 만들어도 재시도 전 유실 결과가 지워지지 않는지 확인한다.

실행 안내에는 격리 환경 시작·실험 계정·실행·예상 결과·원복 명령과 JSON/원장 위치를 적었다. Python 테스트는 터미널 출력으로, 기존 Java 테스트는 `build/reports/tests/test/index.html`에서 확인한다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- 정상 fixture PASS, 의도적 유실/중복/값 오류 FAIL, 증거 부족 INCONCLUSIVE
- 동일 requestId 업무 효과 1회, 다른 payload 재사용 거부
- 성공 거래 유실을 재시도 후 데이터로 숨기지 않음
- 읽기 성능 기준과 환경/버전/자원 상한 기록

## 무엇을 바꿨고 어떤 효과가 있었는가

기존에는 HA 업무 판정 기준이 없음 → 외부 원장·최소 업무 불변식 추가 → 정상과 의도적 오류를 구별하는지 측정. 실제 측정과 한계는 [완료 보고서](00-result.md)에 기록했다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-00/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
