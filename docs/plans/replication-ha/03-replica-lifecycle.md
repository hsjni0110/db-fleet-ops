# Step 03. 공통 인스턴스·PITR 자원 관리와 Replica 생성

**상태:** 구현 미착수 · **선행:** 01의 PITR 공통 Runtime + 02의 안전 실행·자원 예약

**이유 한 줄:** PITR과 Replica의 자원 수명을 통일하고 목적별 데이터 준비·검증 후 사용해야 한다.

**목표:** PITR·Replica를 공통 자원 관리로 생성·보존·정리하고 Replica는 동기화 후 읽기에 편입한다.

[전체 계획](../../11-Replication-HA-DR-확장-계획.md) · [공통 설계](design.md) · [ADR](../../adr/README.md)

## 대상과 계약

Go `internal/infra/replication/`의 seed/admin, `internal/infra/runtime/`의 Docker adapter, `internal/infra/routing/`의 HAProxy adapter. Java Instance lifecycle/Action 단계. 기존 recovery의 저수준 기능 중 맞는 계약만 재사용한다.

CREATING→SEEDING→CATCHING_UP→READY, DRAINING→STOPPED, 실패는 FAILED/QUARANTINED. Replica별 고유 볼륨/UUID와 소유 label. Seed 결과는 출처 UUID·GTID·schema 근거를 포함한다. 최초 API 수동 추가/제거 요청도 자동화와 같은 Action 경로를 사용한다.

PITR과 Replica의 인스턴스·볼륨 생성/조회/중지/정리를 공통 InstanceRuntime으로 통합한다. Step 01에서 추출·회귀 검증한 Runtime을 재사용하고 Replica 경로를 추가한다. 기존 Recovery의 restore/replay/verify는 유지한다. 초기 클러스터 생성도 플랫폼 API의 같은 자원 경로를 사용한다. 복구본은 격리 복원→검증→보존/제공→정리하며 서비스 편입은 별도 절차다. 컨테이너 제거와 볼륨 삭제를 분리하고 원본·복구 이력은 보존한다.

## 구현 체크리스트

- [ ] Step 01의 공통 Runtime에 Replica 생성 경로를 연결하고 기존 PITR 회귀를 다시 확인한다. Runtime 추출 자체를 이 단계로 미루거나 두 번째 Docker 실행 경로를 만들지 않는다.
- [ ] PITR 복구본과 Replica에 hostId/instanceId/volumeId/actionId를 기록한다. 생성 응답 유실·Agent 재시작 후 실제 자원을 대조해 중복 생성을 막는다.
- [ ] 대상 호스트의 백업/Binlog 접근 가능성과 저장 범위를 검사한다. 예약 부족·접근 불가면 생성/복원 전에 BLOCKED로 기록한다.
- [ ] 복구본 보존 만료/명시적 정리와 컨테이너/볼륨 수명 분리를 테스트한다. 보존 정책에 없는 자동 볼륨 삭제를 금지한다.
- [ ] 플랫폼 API로 초기 클러스터·복구본·Replica를 생성하는 수용 테스트를 제공한다. Compose fixture를 제품 소유 자원으로 자동 인수하지 않는다.

- [ ] 전체 업무 스키마와 GTID 기준의 초기화 범위를 고정한다. 일부 데이터만 복원하고 전체 GTID를 적용한 사본·필터/skip/우회 쓰기 이력을 의도적으로 만들어 편입 거부를 검증한다.
- [ ] 실제 동시 쓰기 중 일관된 덤프의 GTID 기준과 복원 결과를 검증한다. 불가능한 조합은 지원하지 않는다.
- [ ] Docker CLI를 인자 배열로 호출하고 자원/볼륨/계정/네트워크를 소유 label과 함께 생성한다.
- [ ] 명령 응답 유실 시 자원 ID/label을 조회해 같은 컨테이너를 재사용한다. 다른 소유 자원은 건드리지 않는다.
- [ ] 복원·복제 연결·기준점 적용·read-only·업무 표본 확인 후 READY로 전환한다.
- [ ] HAProxy의 쓰기/읽기 접속점을 분리하고 기존 연결 풀의 재접속으로 신규 Replica에 실제 읽기가 도달하는지 확인한다.
- [ ] 정상 축소는 신규 읽기 제외 후 drain한다. timeout이면 축소 취소, 오류 노드 격리는 기존 연결 종료로 별도 처리한다.
- [ ] 실패·중지 볼륨을 보존하고 명시적 정리 작업과 자원 예산으로 관리한다.
- [ ] 정상/실패 테스트와 실제 결과를 저장하고 아래 성공 기준 및 사용자 확인을 완료한다. 주석은 한글로 작성한다.

## 직접 확인

아래 명령/테스트/UI는 **이 단계에서 만들어 제공할 수용 확인 수단**이며 현재 구현 완료를 뜻하지 않는다. 신규 `haFailureTest`는 해당 테스트가 실제로 실행되도록 등록한다. 테스트 0개/필수 Docker 미실행/skip만 있는 결과를 PASS로 처리하지 않는다.

```bash
./gradlew haFailureTest --tests "com.dbfleetops.failure.ha.ReplicaLifecycleAcceptanceTest"
```

UI에서 Replica 추가를 요청한다. Docker에서 새 컨테이너/볼륨을 보고 초기화 중 읽기 0건, READY 후 읽기 증가를 확인한다. 긴 조회 중 제거를 요청해 완료 전 컨테이너가 삭제되지 않는지 확인한다.

같은 플랫폼에서 PITR 복구와 Replica 추가를 요청해 각 호스트/볼륨/진행 상태를 확인한다. 복구본 컨테이너를 정리한 뒤 보존 볼륨과 복구 이력이 남는지 확인한다. 이 단계에서 구현할 ReplicaLifecycleAcceptanceTest와 Step 01의 RecoveryRuntimeAcceptanceTest를 확장하여 응답 유실·격리·자원 예약·PITR 회귀를 검사한다.

최종 결과 README에는 정확한 격리 환경 시작·credential 주입·실행·예상 결과·원복 명령 및 테스트 HTML 위치를 적는다. 데이터/안전성은 화면의 색상만으로 판정하지 않고 실제 DB/원장의 assertion과 연결한다.

## 성공 기준

- 기존 PITR 회귀 통과, PITR/Replica 공통 Runtime 사용
- 복구본 격리·검증·보존·정리 이력을 API/UI에서 확인
- PITR/Replica 간 자원 오삭제 0, 예약 초과 및 접근 불가 백업 실행 거부

- 새 instanceId/UUID/볼륨의 실제 생성과 중복 생성 0
- 초기화·미동기화·오류 Replica의 읽기 편입 0
- 대조 데이터/GTID·최소 업무 불변식 검증 통과
- 축소 후 최소 구성 준수, 정상 drain 중 읽기 강제 종료 0
- 자동 볼륨 삭제 0, 소유하지 않은 자원 변경 0

## 무엇을 바꿨고 어떤 효과가 있었는가

고정 노드만 존재 → 생성/초기화/편입 lifecycle → 실제 동적 Replica와 트래픽 유입, 생성 소요시간/비용 확인. 현재는 **미측정**이다.

[완료 보고 형식](completion-report-template.md)을 사용해 변경 파일·방식·한 줄 근거·변경 전후 실측·비용·한계를 기록한다. 결과는 `docs/experiments/ha/STEP-03/<runId>/`에 보존하고 입력 manifest·원장·API/SQL·화면·종료 코드를 연결한다.

## 실패·복구 처리

환경 부족은 BLOCKED, 증거 부족은 INCONCLUSIVE, 안전 조건 위반은 FAIL이다. 제어 명령 결과 불명확 시 실제 상태를 먼저 조회하고 반대 명령이나 재실행을 시작하지 않는다. 실패 자원/원장을 보존하고 실험 장애만 원복한다. 기존 사용자 DB/볼륨을 실험 정리 대상으로 삼지 않는다.
