# ADR-0006. FleetOps 단일 Controller와 실행기

**상태:** 채택 · 동일 Docker 호스트의 구현과 수용 결과는 [실험 기록](../ha/experiments.md) 참조. 다중 물리 호스트 검증 완료를 뜻하지 않는다.

## 배경과 결정

사용자가 FleetOps의 관측 기반 직접 HA를 핵심으로 확정했다. 기존 Spring 내 Controller와 호스트별 기존 Go Agent의 관리 실행기로 구성하며 Group Replication 자체 선출을 주 구현으로 두지 않는다.

## 대안과 이유

다중 Controller/etcd는 제어부 자체 HA가 필요한 경우 유효하지만 현재 Mac 실험에는 복잡도가 크다. 단일 프로세스 구성과 영속 Action·실제 상태 재조정을 먼저 선택한다.

## 영향과 제약

제어부 장애 중 자동화는 중단될 수 있다. 실행기 직렬화/배타 실행은 fencing을 대체하지 않는다. 잔존 원격 작업을 판정할 수 없으면 다음 변경을 중단한다.

호스트마다 활성 실행기는 하나이며, 서로 다른 호스트 명령은 Controller의 클러스터별 영속 Action으로 직렬 조정한다. 로컬 실행 잠금을 분산 제어권으로 해석하지 않는다. 이전 실행 종료가 불명확하면 다른 호스트로 자동 재배정하지 않는다. [ADR-0012](0012-host-agent-docker-platform.md)의 책임 경계를 따른다.

## 성공 기준

Step 02/06/08에서 중복 요청·재시작·지연 완료·fencing 불확실 시 상충 변경 0과 근거 표시.

[현재 설계](../plans/replication-ha/design.md) · [실험 목적과 결과](../ha/experiments.md)

