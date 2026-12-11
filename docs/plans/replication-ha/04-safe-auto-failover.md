# Step 04. 관측 기반 안전한 자동 전환

**상태:** 구현 미착수 · **선행:** 03

**이유 한 줄:** FleetOps의 관측과 판단이 실제 서비스 전환으로 이어지고 안전하지 않을 때는 중단되는 것을 증명해야 한다.

**목표:** 최종 거래 기준과 외부 차단을 확인할 수 있을 때 자동 전환한다.

[전체 계획](../../11-Replication-HA-DR-확장-계획.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

Java `ha/application/FailoverCoordinator.java`, `ha/domain/FailoverPolicy.java`; Go fencing·MySQL 승격·routing 실행. 콘솔 결정 근거/차단 증거/서비스 재개 timeline.

정확한 절차는 design.md의 최종 GTID F 계약을 따른다. 초기 범위는 최종 F 확보 가능한 장애의 자동 전환이다. 강제 종료/hang 등 F 미확인은 자동 승격 없이 BLOCKED. 데이터 경로와 관리 경로를 분리해 성공/중단을 각각 실험한다. 실제 Docker 중지와 재시작 방지, 직접 write probe로 fencing을 검증한다.

자동 전환은 FleetOps 관리형 클러스터로 한정한다. 호스트/Agent 도달 불가를 DB 정지 증거로 사용하지 않는다. 해당 호스트와 독립된 차단 증거가 없으면 자동 승격을 중단한다. 로컬 Docker 컨테이너 장애 결과와 물리 호스트 장애 결과를 구분한다.

## 구현 체크리스트

- [ ] 호스트/Agent 관측 단절·Docker 제어 불가 시 Primary가 살아 있을 가능성을 유지하고 차단 미확인 승격을 거부한다.

- [ ] fresh 관측·복수 probe·최종 기준점·후보 적격성·외부 차단 각각 실패하는 정책 테스트를 작성한다.
- [ ] 쓰기 차단/진행 transaction 정리 후 F를 확보하고 구 Primary 중지와 재시작 정책 해제를 확인한다.
- [ ] 후보의 F 포함·적용 완료·이상 GTID 부재를 확인해 승격하고 Proxy를 변경한다. 단순 lag 최소값으로 선택하지 않는다.
- [ ] 신규 commit과 구 Primary 쓰기 거부를 확인하고 workload retry 전 생존 ID를 저장한다.
- [ ] 후보 없음·최종 F 없음·Docker 차단 확인 실패·기존 실행 불명확 시 승격을 중단한다.
- [ ] Proxy/명령 응답 유실·Controller 재시작 중 단계별 실제 상태로 복구하는지 검증한다.
- [ ] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

아래 명령/테스트/UI는 **이 단계에서 만들어 제공할 수용 확인 수단**이며 현재 구현 완료를 뜻하지 않는다. 신규 `haFailureTest`는 해당 테스트가 실제로 실행되도록 등록한다. 테스트 0개/필수 Docker 미실행/skip만 있는 결과를 PASS로 처리하지 않는다.

```bash
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.SafeFailoverAcceptanceTest"
```

관리 경로가 살아 있는 Primary 데이터 경로 장애를 주입해 자동 전환과 신규 쓰기를 확인한다. 별도 실행에서는 Primary를 강제 종료해 F 미확인으로 자동 승격이 중단되고 구체적 이유가 표시되는지 확인한다.

Agent 통신만 끊고 Primary 직접 쓰기 가능 여부와 자동 승격 BLOCKED 사유를 함께 확인한다.

최종 결과 README에는 정확한 격리 환경 시작·credential 주입·실행·예상 결과·원복 명령 및 테스트 HTML 위치를 적는다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- Agent 도달 불가만으로 자동 승격한 사례 0

- 전환 허용 시 재시도 전 ACK 유실·중복 업무 효과·구 Primary 신규 commit 각각 0
- 최종 F 또는 fencing 증거 미확인 시 승격 0
- 자동 전환 근거가 관측/후보/차단/commit 증거와 연결
- Safety와 Availability를 따로 보고; 30초 RTO는 허용 사례의 초기 목표로 측정

## 무엇을 바꿨고 어떤 효과가 있었는가

상태 표시만 가능 → 관측 기반 전환 및 안전 중단 → 실제 서비스 재개 시간·유실/중복·중단 근거 확인. 현재는 **미측정**이다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-04/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
