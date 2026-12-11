# Step 07. 복합 장애와 사용자 최종 확인

**상태:** 구현 미착수 · **선행:** 00~06

**이유 한 줄:** 각 기능의 개별 성공이 장애와 증설이 겹칠 때도 안전한 결과를 보장하지는 않는다.

**목표:** 사용자가 직접 장애·부하를 조작하며 자동화 효과와 안전 중단을 확인한다.

[전체 계획](../../11-Replication-HA-DR-확장-계획.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

신규 `scripts/ha/run_experiment.py`, 실제 failure test, `docs/experiments/ha/`, 콘솔 timeline/읽기 지표/Action 결과. 기존 completion-report-template.md 재사용.

클라이언트 UTC와 monotonic 경과 시간, experimentId/actionId/clusterId/serverUuid/requestId를 연결한다. 허용 장애의 RTO는 신규 commit·읽기/쓰기 성공률·지연·offered 대비 completed 처리량·미처리 요청 증가를 함께 확인한다. 무효/실패/중단 실행을 제외한 통계만 보여 주지 않는다.

## 구현 체크리스트

- [ ] 읽기 증가 중 Replica 생성→Primary 데이터 경로 장애→안전 전환→Replica 복원→읽기 재분산을 실행한다.
- [ ] Primary 강제 종료·Docker 제어 실패·metadata/Agent 중단의 안전 중단 대조군을 실행한다.
- [ ] 줄이는 중 부하 재증가, seed 중 Primary 변경, 처리 완료 응답 유실, 재시작과 작업 재조정을 실행한다.
- [ ] 단일 장애를 먼저 통과하고 대표 복합 조건을 반복한다. 초기 10회는 탐색 결과로 표시하고 p95 정밀 추정으로 포장하지 않는다.
- [ ] 변경 파일/diff→이유→전후 실측→테스트/실제 UI 연결을 종합 보고하고 남은 제한을 공개한다.
- [ ] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

아래 명령/테스트/UI는 **이 단계에서 만들어 제공할 수용 확인 수단**이며 현재 구현 완료를 뜻하지 않는다. 신규 `haFailureTest`는 해당 테스트가 실제로 실행되도록 등록한다. 테스트 0개/필수 Docker 미실행/skip만 있는 결과를 PASS로 처리하지 않는다.

```bash
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.FleetAutomationAcceptanceTest"
```

클러스터 상세에서 부하와 장애 시나리오를 순서대로 실행한다. 실제 컨테이너 수·신규 UUID·Replica별 읽기·전환 근거·유실/중복 결과를 확인하고 동일 명령으로 재현한다.

최종 결과 README에는 정확한 격리 환경 시작·credential 주입·실행·예상 결과·원복 명령 및 테스트 HTML 위치를 적는다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- 사용자가 테스트 또는 실제 UI 동선을 따라 정상 자동화와 의도한 중단을 구분
- 모든 성공 주장에 실제 증거, 재시도 전 유실 검증과 사후 업무 결과 분리
- 관측→판단→실행→검증 전체 연계와 중복/상충 변경 0
- 공통 호스트 한계·제어부 단일 장애점·지원하지 않는 전환 사례 공개

## 무엇을 바꿨고 어떤 효과가 있었는가

개별 기능 확인 → 대표 복합 실험 연결 → 전체 자동화 효과·안전 중단·비용을 직접 재현. 현재는 **미측정**이다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-07/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
