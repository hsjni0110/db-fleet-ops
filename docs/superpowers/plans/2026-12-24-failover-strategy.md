# Failover 전략 설정 구현 계획

> 기능 개발 당시의 계획이다. 현재 동작과 검증 범위는 [HA/DR 실험 기록](../../ha/experiments.md)과 해당 ADR에서 확인한다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task.

**Goal:** 클러스터 생성·수정에서 전환 전략을 선택하고 Primary 종료 시 선택한 정책으로 동작한다.
**Architecture:** 정책·버전·작업 스냅샷은 Java, 실제 Fencing·복제 검증은 Go Agent, 설정과 위험 고지는 Vue가 담당한다. 기존 제어권과 실행 원장을 유지한다.
**Tech Stack:** Spring/JPA, Go, Vue/TypeScript, 기존 Docker 수용 테스트.
**Spec:** [ADR-0020](../../adr/0020-configurable-failover-strategy.md). 사용자가 생성과 수정 시 전략 선택을 요청했다.

- [x] 서버: LOSSLESS/BEST_EFFORT 정책·동의·버전, 생성 시 원자적 정책 등록, 작업 전략 스냅샷, 후보 선정 및 결과 검증. 기본값·거절·호환성 회귀 테스트.
- [x] Agent: 종료된 Primary의 BEST_EFFORT 분기, Fencing과 Relay Log/후보 검증, 정직한 데이터 유실 미확인 근거, Reconcile. 단위 및 Docker 테스트.
- [x] 콘솔: 생성·수정 공통 정책 폼, 설정 요약, 위험 동의, 비활성·차단 사유, 전환 이력 전략 표시. 렌더링·요청 테스트와 빌드.
- [x] 통합: Java/Go 회귀, Docker 전략 비교, 독립 리뷰, API·Worker·Agent 로컬 배포. 현재 클러스터의 자동 Failover 비활성·LOSSLESS와 종료된 Primary가 유지됨을 확인했다.
- [ ] 실제 브라우저에서 생성·수정 폼 클릭 확인. 사용자 화면 변경과 화면 캡처 오류로 조작 검증을 완료하지 못했다. 콘솔 렌더링·입력 검증 테스트와 빌드는 통과했다.

## 검증 결과

- Java 회귀 테스트 523개, 콘솔 테스트 40개 및 프로덕션 빌드, Go 전체 테스트 통과.
- Docker 통합 테스트 11개 통과. Primary 종료 시 LOSSLESS는 변경 전에 차단되고, BEST_EFFORT는 원본을 재시작하지 않고 Replica 승격·서비스 커밋까지 완료한다. 최종 GTID와 유실량은 미확인으로 기록한다.
- 실제 MySQL에서 후보 접근 불가·Applier 중단·GTID 분기·태그 형식·Fencing 실패를 거절하고, 완료 응답 유실 후 중복 쓰기 없이 상태를 확인했다.
- 기존 30초 제한, Switchover, PITR, 전환 후 백업·Replica 복원 회귀 통과.
- 재실행: `./gradlew platformAcceptanceTest --tests '*FailoverStrategyAcceptanceTest' --tests '*TransitionAcceptanceTest'`. 상세 결과는 `build/reports/tests/platformAcceptanceTest`, 전략 근거는 `build/reports/platform/failover-strategy`에 남는다.
