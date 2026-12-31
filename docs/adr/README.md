# 아키텍처 결정 목록

현재 실행 구조와 실제 검증 범위는 [HA 아키텍처](../ha/architecture.md)와 [실험 기록](../ha/experiments.md)에 정리했다. 세부 계약은 [플랫폼 설계](../plans/replication-ha/design.md)다. 결정 채택과 구현 검증 상태를 구분한다.

| ADR | 현재 상태 | 주제 |
|---|---|---|
| [0002](0002-observation-separated-from-task-execution.md) | 유지 | 관측과 Task 실행 분리 |
| [0004](0004-consistency-evidence-and-unknown-commit.md) | 유지·보강 | 독립 원장, 재시도 전후 분리 |
| [0006](0006-fleetops-single-controller.md) | 채택·동일 호스트 구현 | FleetOps 단일 Controller와 호스트별 실행기 |
| [0007](0007-compose-runtime-and-replica-lifecycle.md) | 채택·동일 호스트 구현 | 플랫폼 기동과 PITR·Replica 공통 자원 관리 |
| [0008](0008-strict-failover-proof.md) | 채택·동일 호스트 구현 | LOSSLESS의 최종 GTID·Fencing; BEST_EFFORT는 0020 |
| [0009](0009-read-only-autoscaling.md) | 채택·동일 호스트 구현 | Agent 상시 관측 기반 증설·축소와 연결 배출 |
| [0010](0010-logical-service-and-physical-copies.md) | 채택·동일 호스트 구현 | 논리 서비스 접속점과 물리 사본의 식별 |
| [0011](0011-step00-lab-and-oracle.md) | 채택·실험 검증 | 격리 3노드와 독립 거래 판정기 |
| [0012](0012-host-agent-docker-platform.md) | 채택·동일 호스트 구현 | FleetOps + 호스트별 Agent + Docker, 대안 및 선택 근거 |
| [0013](0013-platform-operation-contracts.md) | 채택·동일 호스트 구현 | 전체 운영 공통 계약·업무 경계·PITR 명시적 전환 |
| [0014](0014-operation-admission-and-durable-results.md) | 채택·검증 완료 | 작업 충돌·원자 예약·영속 결과 재전송 |
| [0015](0015-managed-mysql-provisioning.md) | 채택·검증 완료 | 관리형 MySQL 구축·계정·접속점·AVAILABLE 판정 |
| [0016](0016-data-protection-and-retention.md) | 채택·검증 완료 | 백업·확정 Binlog·PITR 참조·명시적 보존 정리 |
| [0017](0017-replica-seed-and-read-routing.md) | 채택·검증 완료 | 전체 seed·30초 쓰기 제한·읽기 편입·배출 |
| [0018](0018-code-boundaries-and-contracts.md) | 채택·검증 완료 | 코드의 책임·의존성 방향·한글 계약 |
| [0019](0019-ha-observation-visualization.md) | 채택·구현 | 현재 노드 연결과 전환 이력 분리, 관측 만료 및 근거 표시 |
| [0020](0020-configurable-failover-strategy.md) | 채택·구현 | 클러스터별 Failover 전략·명시적 유실 동의·정책 버전 |
| [0021](0021-schema-based-workload-testing.md) | 채택·구현 | INSERT·SELECT 모의 부하와 비재시도 실행 |
| [0022](0022-integrated-sql-editor.md) | 채택·구현 | 관리형 DB 내부 root SQL Editor와 HA 권한 복원 |

## 변경과 성공 기준

핵심 저장 의미·제어 책임·외부 실행 경계 변경은 대안/선택 이유/영향/검증 기준을 기록한다. 대체 시 이전 기록과 새 결정을 연결한다. 현재 Step에서 사용할 수 없는 이전 결정을 현재 기준으로 표시하지 않는다. 구현 완료 후 실제 테스트/실험 결과를 연결해 상태를 갱신한다.
