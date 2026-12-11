# ADR-0007. 플랫폼 기동과 PITR·Replica 공통 자원 관리

**상태:** 채택 — ADR-0012에 따라 기존 제안 갱신, 구현 검증 전 · **갱신:** 2026-12-11

## 배경과 결정

Compose는 플랫폼의 기반 서비스를 기동한다. PITR 복구본과 Replica를 포함한 관리 MySQL 컨테이너/볼륨은 호스트별 Go Agent의 공통 `InstanceRuntime` 어댑터가 관리한다. **동일한 실행 자원을 기능별 생성 스크립트가 따로 관리하면 소유권·보존·재시작 복구가 어긋나므로 통합한다.**

기존 recovery의 Docker CLI 호출을 인자 배열 기반 작은 어댑터로 추출한다. Recovery의 복원·재생·검증과 Replication의 초기화·동기화·편입 절차는 분리한다. 공통 Runtime은 백업 시점이나 승격 후보를 결정하지 않는다.

## 대안과 이유

Compose scale은 데이터 초기화·복제 적격성을 결정하지 않는다. 기능별 Compose는 테스트 fixture로 남길 수 있지만 제품의 생성 경로로 사용하지 않는다. Kubernetes 등 실행 기반 선택은 [ADR-0012](0012-host-agent-docker-platform.md)에 기록한다. 사용자는 플랫폼 API/UI를 통해 복구·Replica 추가·정리를 요청한다.

## 영향과 제약

생성과 사용 가능 상태를 분리한다. Replica는 동기화 후 라우팅에 편입하고 PITR 복구본은 격리 복원·업무 검증 후 제공한다. hostId/instanceId/volumeId/actionId와 Docker ID·label을 대조한다. 외부 DB는 등록만으로 삭제·재생성 권한을 부여하지 않는다.

컨테이너와 데이터 볼륨의 수명을 분리하고 보존 자원도 용량 예산에 포함한다. PITR과 Replica 생성의 자원 예약은 공통으로 검사한다. 기존 백업 호환성·복구 이력·명령별 재시도 제한을 보존한다. Compose와 Agent가 같은 관리 DB를 동시에 소유하지 않는다.

## 구현 순서와 근거

기존 PITR과 신규 HA의 실행 방식이 달라지는 재작업을 막기 위해 Runtime 추출을 Step 03에서 Step 01로 앞당긴다. 순서는 기존 PITR 회귀 기준 확보 → 최소 자산/소유권 계약 → 기존 PITR의 공통 Runtime 전환·실제 회귀 → 독립 관측이다. Step 02에서 안전 실행·예약을 추가하고 Step 03에서 Replica 연결 및 전체 보존·정리 정책을 완성한다. 복구 업무 절차 자체를 공통화하거나 실행 어댑터에 정책을 넣지 않는다.

## 성공 기준

Step 01에서 기존 PITR의 전환 전후 회귀 및 공통 Runtime 수용 테스트를 통과한다. Step 03에서는 해당 테스트를 유지·확장하면서 Replica 연결과 전체 자원 수명 정책을 검증한다. 복구본/Replica의 실제 고유 자원 생성, 응답 유실 후 중복 생성 0, 검증 전 서비스 트래픽 0, 자원 예약 초과 거부, 컨테이너 정리 후 보존 볼륨 유지와 소유하지 않은 자원 변경 0을 확인한다. Step 05/06에서 복원·축소 정책을 연결한다.

[현재 설계](../plans/replication-ha/design.md) · [전체 계획](../11-Replication-HA-DR-확장-계획.md)
