# DB FleetOps 운영지원 플랫폼 전체 계획

**상태:** 사용자 확정 아키텍처 기반 재계획 · Step 00의 도구 검증만 완료 · 제품 통합 구현 전
**기준:** `861ad8a`의 코드와 계획 검토 · 기존 문서 경로는 링크 호환을 위해 유지

## 플랫폼의 목적과 완료 의미

기존 DB의 성능·상태를 진단하고 백업/복구를 지원하며, FleetOps가 소유한 DB에는 구축·복제·안전한 HA·읽기 확장·폐기까지 제공한다. 운영자는 기능별 Compose를 고르지 않고 자산 화면과 작업 이력에서 전체 수명을 관리한다. 작업을 실행했다는 사실과 데이터/서비스가 사용 가능한 상태임을 구분한다.

**기존 DB 등록 또는 새 DB 구축 → 관측·진단 → 백업·복구 가능 범위 확인 → 격리 복구·업무 검증 → Replica 구성 또는 별도 서비스 전환 → 정책 재연결 → 보존·정리**가 실제 API/UI로 연결되어야 완료다.

## 수정 전 시니어 검토 결과

코드 조회에 근거한 설계 검토이며 새로운 기능의 실행 검증 결과는 아니다.

| 발견 | 실제 근거 | 판단과 계획 반영 |
|---|---|---|
| HA 중심 계획에 최초 DB 구축 완료 기준이 없음 | `database/domain/ManagedDatabase.java`는 접속 자산, 신규 구축 수명 계획 부재 | Step 03에 멱등 구축·초기 설정·자격 증명·접속·정리 수용 기준 추가 |
| 백업과 Replica seed를 같은 산출물로 취급할 위험 | `agent-go/internal/infra/backup/mysql_dump_runner.go`는 단일 DatabaseName 덤프, `--set-gtid-purged=OFF` | Step 04에서 범위/출처/호환성 계약, Step 05에서 전체 복제 범위 seed 별도 검증 |
| 백업 선택이 현재 주소·Agent에 결합 | `recovery/RecoveryBackupSource.java`가 현재 host/port/databaseName 및 agentId와 비교 | 안정적인 출처 ID와 저장소 접근성으로 선택하되 불충분한 과거 자료는 자동 승격/seed에 사용 금지 |
| 복구 완료와 실제 서비스 전환 사이 공백 | `recovery/RecoveryService.java#switchService`는 라우팅 미연동으로 거부 | Step 06에 검증/승인과 실제 전환 분리, 이후 백업·관측·Replica 정책 재연결 추가 |
| 모든 복원 작업이 컨테이너를 생성하는 것은 아님 | `infra/restore/mysql_restore_runner.go`는 지정 서버의 임시 스키마, `infra/recovery/execution.go`는 컨테이너 생성 | 공통 Runtime은 필요한 경로만 사용. Step 01 회귀 보존 후 Step 04에서 신규 검증의 격리 대상 관리 |
| 작업별 중복 방지가 전체 충돌 방지는 아님 | Job/Task와 Recovery 상태는 존재하지만 구축/삭제/승격을 포괄하는 조정 계약 없음 | Step 02에 작업별 충돌표·자원 예약·취소/재조회, 관측과 긴 작업 실행 분리 |
| PITR 때문에 범용 엔진을 만들 위험 | 기존 `operation/workflow/{backup,recovery}`와 업무 상태 존재 | 공통화는 식별·결과·권한·실행 경계로 제한. 업무 절차 유지 |
| 정기 백업·연속 Binlog·보존이 완료 조건에서 빠짐 | 조회한 구현은 백업 Job 및 요청 시 recovery 수집 중심 | Step 04에 중복 없는 정책 실행·연속성·참조 보호·복구 훈련 추가 |
| 테스트 fixture 통과를 플랫폼 HA 완료로 오해할 위험 | Step 00은 고정 Compose/Python 도구 20개 테스트 | 증거 보존, 제품 수용과 분류 분리. Step 08은 제품 API를 통해서만 생성 |

결론: Runtime 추출만으로 전체 운영을 통합할 수 없다. **공통 계약을 먼저 정하고 기존 경로로 검증한 후, 구축 → 데이터 보호 → 복제 → 전환 → 읽기 확장 순으로 사용 가능한 기능을 추가한다.**

## 확정 아키텍처와 범위

[설계 계약](plans/replication-ha/design.md)과 [ADR-0012](adr/0012-host-agent-docker-platform.md)를 따른다. Spring 제어부 1개, 호스트별 Go Agent, Docker Runtime, HAProxy를 사용한다. Kubernetes/범용 스케줄러/새 workflow 엔진은 도입하지 않는다.

외부 등록 DB는 기존 관측·진단·백업·허용 작업을 지원하고, FleetOps 생성 자원만 자동 생성·복원·축소·삭제의 대상으로 삼는다. 물리/VM MySQL을 관측하는 것과 해당 OS의 MySQL 설치를 자동 관리하는 것은 구분한다. 초기 자동 구축은 Docker MySQL이다.

현재 Mac은 실제 호스트 하나다. 여러 컨테이너/VM 결과를 물리 호스트 HA로 표현하지 않는다. 호스트별 ID·권한·배치 계약은 설계하되 다중 호스트 실행은 별도 환경에서 검증한다. Controller/Metadata/Agent/Proxy 자체 HA는 후속이며 이번에는 중단 중 안전 동작과 재시작 후 복구를 확인한다.

## 단계와 완료 기준

| 단계 | 왜 필요한가 — 한 줄 | 사용자가 확인하는 결과 |
|---|---|---|
| [00. 실험 도구 기반](plans/replication-ha/00-lab-and-oracle.md) | 제품 결과를 판정할 독립 원장과 검증기를 먼저 확인한다. | 완료된 20개 도구 테스트, HA 구현 완료와 구분 |
| [01. 공통 계약·기존 실행 기반](plans/replication-ha/01-platform-foundation.md) | 기존 기능을 보존한 공통 식별·실행 경계가 신규 기능의 재작업을 막는다. | 구축/백업/복구/HA 연결 계약, 기존 PITR·백업·검증 회귀, 최소 관측 |
| [02. 작업 조정·안전 실행](plans/replication-ha/02-reconciler-and-execution.md) | 개별 성공도 충돌하는 작업이 동시에 실행되면 데이터 손상을 만들 수 있다. | 권한·충돌·예약 초과 거부, 재시작/응답 유실 중 중복 변경 0 |
| [03. DB 구축·등록·관측](plans/replication-ha/03-provision-and-observe.md) | 사용 가능한 DB가 생기고 운영 대상으로 연결되어야 플랫폼의 시작점이 완성된다. | API로 실제 DB 생성, 직접 연결·쓰기·관측·진단, 실패 자원 추적 |
| [04. 백업·복구·보존](plans/replication-ha/04-backup-and-recovery.md) | 백업 파일 생성만으로 복구 가능성을 보장할 수 없다. | 정기 백업·Binlog 범위·격리 복구·업무 검증·참조 보호 |
| [05. Replica·읽기 경로](plans/replication-ha/05-replica-lifecycle.md) | 새 사본은 데이터·복제 범위를 검증한 뒤에만 읽기에 사용할 수 있다. | 실제 새 UUID/볼륨, 동기화 전 읽기 0, 안전 drain |
| [06. 전환·HA·구성 복원](plans/replication-ha/06-transition-and-ha.md) | 승격뿐 아니라 접속·보호 정책·사본 수까지 복구되어야 운영이 정상화된다. | 허용 전환·안전 중단·후속 백업·Replica 복원, PITR 전환 별도 판정 |
| [07. 읽기 자동 확장](plans/replication-ha/07-read-autoscaling.md) | 정상 운영 기반 위에서 읽기 수요와 자원 예산에 따라 용량을 조정한다. | 실제 증설/축소, 연결 재분산, PITR 예약과 충돌 방지 |
| [08. 전체 수명 수용](plans/replication-ha/08-platform-acceptance.md) | 기능별 통과가 전체 운영 흐름의 연결 성공을 뜻하지 않는다. | 구축→백업→복구→복제→전환→다음 백업→정리의 재현 가능한 시연 |

순서: **00 → 01 → 02 → 03 → 04 → 05 → 06 → 07 → 08**. Step 01 내부는 기존 전체 회귀 기준 → 최소 공통 계약 → PITR Runtime 전환 → 최소 관측 순서다. 최초 이전 순서의 장점은 유지하되 관측/HA 중심에서 플랫폼 전체로 범위를 확장한다.

기존 번호 대응: 이전 01/02는 새 01/02, 이전 03의 Runtime 추출은 새 01, 복구 수명은 새 04, Replica는 새 05다. 이전 04/05는 새 06, 이전 06은 새 07, 이전 07은 새 08로 대체한다. 완료된 Step 00 결과는 소급 변경하지 않는다.

## 전체 성공 게이트

1. 등록 DB의 기존 ID·성능 진단·설정 관리·백업·복구 이력이 유지된다.
2. 새 관리 DB가 실제 접속·쓰기를 통과하고 관측/자원/정책에 연결된다.
3. 백업의 출처·범위·버전·저장 위치와 복구 가능 구간을 표시하며 파일 유무와 복원 검증을 구분한다.
4. 목표 시점 복구와 업무 검증이 실제 DB에서 통과하고 원본 데이터는 덮어쓰지 않는다.
5. 검증된 전체 seed로만 Replica를 만들고 읽기 편입·배출을 확인한다.
6. HA 허용 전환은 재시도 전 ACK 유실·중복·구 Primary 신규 commit 각각 0, 최종 GTID/차단 미확인은 BLOCKED다.
7. 전환 후 새 실제 출처로 백업/관측/복제를 재연결하며 과거 증거를 수정하지 않는다. PITR의 의도적 과거 시점 복원을 무손실 HA로 판정하지 않는다.
8. 재시작·중복 요청·취소·호스트 접근 실패에도 상충 변경·무단 삭제·숨은 실패가 없다.
9. 읽기 부하에 따른 실제 증감과 효과/한계를 측정하고 증설로 같은 Mac 포화를 해결했다고 가정하지 않는다.
10. 참조 중인 백업/볼륨·원본·기존 자원은 정리로 지우지 않으며 삭제 완료와 보존 중을 구분한다.

## 검증·증거와 범위 밖

[완료 보고 형식](plans/replication-ha/completion-report-template.md)에 무엇을/어떻게/왜/전후 효과·비용을 남긴다. 신규 수용 테스트는 Step 01에서 등록할 `platformAcceptanceTest`로 실행하고 Docker 없음·0개·skip을 성공으로 세지 않는다. Step 00은 기존 Python 테스트로 유지한다. 각 단계의 테스트 이름은 예정이며 아직 구현된 것으로 표시하지 않는다.

원본 증거는 `docs/experiments/platform/STEP-XX/<runId>/`에 저장한다. 기존 Step 00의 `docs/experiments/ha/STEP-00/`는 유지한다. PASS/FAIL/INCONCLUSIVE와 환경/정책 BLOCKED를 구분한다. 목표값은 실측과 별도 표기한다.

원격 DR/failback, 물리 호스트 HA, 제어부 다중화, 쓰기 확장, 무중단 버전 업그레이드, 모든 스토리지 제공자 지원은 이번 범위 밖이다. 운영 플랫폼의 재해 복구를 위한 Metadata·Agent 상태·암호화 키 복원 절차는 Step 08에 문서화·검증하되 자동 HA와 혼동하지 않는다.

## 진행 현황

- [x] 00 — 도구 기반 ([실측 보고](plans/replication-ha/00-result.md))
- [ ] 01 — 공통 계약·기존 실행 기반
- [ ] 02 — 작업 조정·안전 실행
- [ ] 03 — DB 구축·등록·관측
- [ ] 04 — 백업·복구·보존
- [ ] 05 — Replica·읽기 경로
- [ ] 06 — 전환·HA·구성 복원
- [ ] 07 — 읽기 자동 확장
- [ ] 08 — 전체 수명 수용

[ADR 목록](adr/README.md) · [기존 복구 기록](10-MySQL-복구와-SQL-검증.md)
