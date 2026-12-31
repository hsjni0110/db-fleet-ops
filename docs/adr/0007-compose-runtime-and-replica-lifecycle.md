# ADR-0007. 플랫폼 기동과 PITR·Replica 공통 자원 관리

**상태:** 채택 · 동일 Docker 호스트의 구현과 수용 결과는 [실험 기록](../ha/experiments.md) 참조. 다중 물리 호스트 검증 완료를 뜻하지 않는다.

## 배경과 결정

Compose는 플랫폼의 기반 서비스를 기동한다. PITR 복구본과 Replica를 포함한 관리 MySQL 컨테이너/볼륨은 호스트별 Go Agent의 공통 `InstanceRuntime` 어댑터가 관리한다. **동일한 실행 자원을 기능별 생성 스크립트가 따로 관리하면 소유권·보존·재시작 복구가 어긋나므로 통합한다.**

기존 recovery의 Docker CLI 호출을 인자 배열 기반 작은 어댑터로 추출한다. Recovery의 복원·재생·검증과 Replication의 초기화·동기화·편입 절차는 분리한다. 공통 Runtime은 백업 시점이나 승격 후보를 결정하지 않는다.

## 대안과 이유

Compose scale은 데이터 초기화·복제 적격성을 결정하지 않는다. 기능별 Compose는 테스트 fixture로 남길 수 있지만 제품의 생성 경로로 사용하지 않는다. Kubernetes 등 실행 기반 선택은 [ADR-0012](0012-host-agent-docker-platform.md)에 기록한다. 사용자는 플랫폼 API/UI를 통해 복구·Replica 추가·정리를 요청한다.

## 영향과 제약

생성과 사용 가능 상태를 분리한다. Replica는 동기화 후 라우팅에 편입하고 PITR 복구본은 격리 복원·업무 검증 후 제공한다. hostId/instanceId/volumeId/actionId와 Docker ID·label을 대조한다. 외부 DB는 등록만으로 삭제·재생성 권한을 부여하지 않는다.

컨테이너와 데이터 볼륨의 수명을 분리하고 보존 자원도 용량 예산에 포함한다. PITR과 Replica 생성의 자원 예약은 공통으로 검사한다. 기존 백업 호환성·복구 이력·명령별 재시도 제한을 보존한다. Compose와 Agent가 같은 관리 DB를 동시에 소유하지 않는다.

## 구현 순서와 근거

[ADR-0013](0013-platform-operation-contracts.md)의 전체 운영 계약을 따른다. Step 01에서 기존 백업/복구 회귀와 최소 자산/결과 계약을 고정하고 기존 PITR의 Docker 경계를 먼저 추출한다. Step 02에서 안전 실행/예약, Step 03에서 DB 구축, Step 04에서 복구본 보존/정리, Step 05에서 Replica 연결을 완성한다. Runtime은 업무 정책을 갖지 않는다.

## 성공 기준

Step 01의 기존 PITR 전후 실제 회귀, Step 03의 실제 신규 구축, Step 04/05의 격리 복구·Replica 편입 수용 테스트를 통과한다. 중복 생성·검증 전 트래픽·소유하지 않은 자원 변경은 0이며 보존 볼륨/참조 artifact 삭제는 거부한다. Step 06/07에서 전환 후 구성 복원과 안전 축소를 연결한다.

[현재 설계](../plans/replication-ha/design.md) · [실험 목적과 결과](../ha/experiments.md)
