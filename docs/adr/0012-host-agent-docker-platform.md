# ADR-0012. FleetOps + 호스트별 Agent + Docker 운영지원 플랫폼

**상태:** 채택 — 사용자 확정, 구현은 단계별 진행 · **날짜:** 2026-12-11

## 결정과 한 줄 근거

기존 Spring 제어부와 호스트별 Go Agent를 유지하고 Docker를 실행 기반으로 사용한다. **DB 운영지원에 필요한 관측·복구·검증에 집중하면서 기존 PITR 실행 경로와 물리 서버 관리 경로를 함께 활용하기 위해서다.**

Kubernetes·Swarm·Nomad를 현재 필수 기반으로 도입하지 않는다. 범용 스케줄러나 미사용 Kubernetes 어댑터를 선제적으로 구현하지 않는다. Compose는 플랫폼 기동과 테스트 fixture 정의에 사용하며 사용자의 PITR·Replica 생성 요청은 플랫폼 API를 통해 처리한다.

## Kubernetes를 지금 선택하지 않는 판단 근거 — 두 줄

기존 물리 서버·VM의 MySQL을 함께 관리하려면 Kubernetes만으로는 부족하고 별도 Agent 연동이 필요하다.
Kubernetes 기본 기능이 GTID 기반 승격 안전성이나 PITR 업무 정합성을 판단하지 않으므로, 현재는 기존 Agent 확장의 도입 비용이 작다.

이는 Kubernetes에서 구현할 수 없다는 뜻이 아니다. Operator를 추가하거나 기존 DB Operator를 연동할 수 있지만 운영 기반과 제어 책임을 추가로 설계해야 한다. [StatefulSet](https://kubernetes.io/docs/concepts/workloads/controllers/statefulset/), [Operator 패턴](https://kubernetes.io/docs/concepts/extend-kubernetes/operator/)

## 책임과 소유권

| 주체 | 책임 |
|---|---|
| FleetOps 제어부 | DB 자산·호스트·정책·권한·작업 상태·자원 예약·감사 이력, 클러스터 단위 변경 조정 |
| 호스트별 Agent | 해당 호스트의 관측, 허용된 Docker·MySQL 명령, 실행 기록과 재시작 후 실제 자원 대조 |
| Docker | 컨테이너 실행·자원 제한·네트워크·볼륨 기능 제공 |
| 기존 Recovery | 복구 계획·백업 복원·Binlog 재생·업무 검증. HA 판단과 별도 업무 절차 유지 |

외부 등록 DB(`EXTERNAL`)와 FleetOps 생성 자원(`FLEETOPS_MANAGED`)을 구분한다. 외부 DB는 기존에 허용된 관측·백업·운영 작업을 유지하지만 등록만으로 생성·삭제·재구축·자동 승격 권한을 부여하지 않는다. 초기 자동 HA·증설은 명시적으로 관리하는 클러스터에 한정한다. 외부 원본으로 PITR을 수행해도 새 복구본만 FleetOps 소유가 되며 원본의 소유권은 바뀌지 않는다.

PITR 복구본과 Replica는 인스턴스·볼륨·호스트·자원 예약 관리와 Docker 어댑터를 공유한다. 복구본은 격리 복원/검증 후 보존·제공·정리하고, Replica는 동기화 검증 후 읽기에 편입한다. 복구 성공은 서비스 전환 승인이 아니다. 기존 Recovery 전체를 HA 상태 기계에 넣지 않는다.

## 실행 및 저장 계약

- hostId는 Agent 프로세스 ID와 분리한다. 같은 Docker daemon을 여러 Agent가 보고해도 여러 물리 호스트로 계산하지 않는다. 호스트별 활성 실행기 하나, 클러스터별 변경 조정자는 하나로 시작한다.
- 고정된 허용 호스트 목록에서 자원 여유와 기존 예약을 확인해 배치한다. PITR과 Replica가 동일한 CPU·메모리·디스크 예산을 사용한다. 중지/실패 볼륨도 디스크 사용량에 포함한다.
- instanceId·volumeId·hostId·actionId로 소유권을 기록하고 실제 Docker ID/label과 대조한다. label만 있다고 관리 권한을 인정하지 않는다. 외부 자원의 자동 편입·삭제는 거절한다.
- 컨테이너 중지·삭제와 볼륨 삭제를 분리한다. 복구본/실패 볼륨은 보존 정책과 명시적인 정리 작업으로 처리한다. 복구 작업 ID와 결과 이력은 자원 정리 후에도 남긴다.
- 백업·Binlog는 출처 UUID·범위·저장 위치·접근 가능한 호스트·보존 정책을 추적한다. 대상 호스트가 접근할 수 없는 백업은 실행 전 중단한다. 컨테이너 재생성이 데이터 이동을 뜻하지 않는다.
- 기존 백업 이미지/엔진 버전 호환성을 유지한다. 공통 Docker 어댑터 추출을 이유로 기존 MySQL 8.0 복구 경로를 실험용 8.4로 일괄 변경하거나 기존 볼륨을 재사용하지 않는다.
- Agent 통신은 인증하고 할당된 호스트/자원에 대한 제한된 명령만 허용한다. Docker 접근은 호스트 Agent로 제한하며 중앙 API에 임의 Docker 명령을 노출하지 않는다.
- 호스트별 실행 잠금은 클러스터 전체 제어권이나 DB fencing을 대신하지 않는다. 이전 실행의 종료를 확인하지 못하면 다른 호스트로 변경 작업을 넘기지 않는다. 도달 불가 호스트의 Primary 정지를 추정하지 않으며 독립 차단 증거가 없으면 승격은 BLOCKED다.

## 대안과 비용

| 대안 | 판단 |
|---|---|
| Compose + 기능별 스크립트 | fixture로 유지. 제품 자원 수명/중복 실행/재시작 복구의 기준 경로로 삼지 않음 |
| 호스트 Agent + Docker | 채택. 기존 코드 활용, 외부 DB와 생성 자원 통합. 제한된 배치·예약·재조정은 직접 구현해야 함 |
| Kubernetes + FleetOps Controller | 배포 대상이 K8s로 정해지고 스토리지/운영 기반이 제공될 때 재검토 |
| Kubernetes + 기존 DB Operator | 운영 자동화 활용 가능. FleetOps 자체 HA 요구와 책임 배분을 다시 결정해야 함 |
| Swarm/Nomad | 기존 운영 기반이 없는 현재 별도 도입하지 않음 |
| Agent + systemd | 물리/VM DB의 관측은 지원 방향으로 유지. 비컨테이너 DB 자동 설치·생성은 후속 범위 |

## 단계 및 성공 기준

- Step 01: 기존 PITR 회귀 기준 확보 → 최소 hostId·인스턴스·소유권 계약 → PITR의 공통 Runtime 전환·실제 회귀 → 독립 관측 순서로 진행한다. API/화면에서 소유권·상태를 확인하고 기존 이력 ID 보존과 동일 daemon 중복 등록 방지를 검증한다.
- Step 02: Step 01에서 검증한 Runtime 위에 안전 실행과 자원 예약을 추가한다. 호스트별 실행과 클러스터별 직렬 조정 구분. 잘못된 호스트·소유권 명령 거부, 응답 유실/재시작 중 중복 변경 0.
- Step 03: 기존 공통 Runtime에 Replica 생성 경로를 연결하고 PITR/Replica의 전체 보존·정리 정책을 완성한다. 두 경로가 공통 Runtime을 통해 생성되고 서로의 자원을 삭제하지 않음. 예약 초과 거부, 복원 후 검증·보존·정리 확인, 기존 PITR 회귀 통과.
- Step 04~06: 도달 불가 호스트는 정지로 오판하지 않음. 소유 자원에 한정해 전환·복원·읽기 증설 수행.
- Step 07: 사용자 API/UI에서 PITR과 Replica 수명을 함께 확인. 실험 전용 생성 경로 대신 제품 API로 시나리오 실행.

Mac 한 대에서는 실제 호스트 하나로 검증한다. 다중 호스트 배치·호스트 간 네트워크·백업 접근은 Linux 호스트/VM을 준비한 별도 수용 환경에서 확인하며, 같은 Mac의 VM 실험을 물리 장애 내성 증명으로 보고하지 않는다. 이번 문서 변경은 해당 기능 구현 완료를 뜻하지 않는다.

[전체 계획](../11-Replication-HA-DR-확장-계획.md) · [공통 설계](../plans/replication-ha/design.md) · [공통 Runtime 결정](0007-compose-runtime-and-replica-lifecycle.md)
