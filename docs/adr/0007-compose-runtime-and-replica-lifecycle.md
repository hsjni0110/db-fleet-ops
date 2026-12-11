# ADR-0007. Compose 기반 서비스와 동적 DB 소유권 분리

**상태:** 사용자 요구에 따른 재설계 제안 · 구현 검증 전

## 배경과 결정

Compose는 기반 서비스, Go InstanceRuntime은 동적 MySQL 컨테이너/볼륨을 관리한다. 기존 Docker CLI 방식을 작은 adapter로 감싸고 action/instance label로 자원 소유권을 고정한다.

## 대안과 이유

compose scale만으로는 상태를 가진 DB의 초기화·고유 식별·복제 적격성을 표현하기 어렵다. Kubernetes Operator는 현재 단일 Mac 목표에 필수적이지 않다.

## 영향과 제약

생성과 READY를 분리하고 seed 범위·GTID·실제 데이터 검증을 요구한다. read drain 완료 전 제거하지 않으며 볼륨 즉시 삭제는 하지 않는다. Docker 접근 권한은 실행기로 한정한다.

## 성공 기준

v2 Step 03/05에서 실제 신규 UUID 생성·동기화 전 트래픽 0·중복 생성 0·안전 축소 확인.

[현재 설계](../plans/replication-ha/design.md) · [현재 전체 계획](../11-Replication-HA-DR-확장-계획.md)
