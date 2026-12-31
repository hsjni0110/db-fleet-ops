# HA 관측 시각화 구현 계획

> 기능 개발 당시의 계획이다. 현재 동작과 검증 범위는 [HA/DR 실험 기록](../../ha/experiments.md)과 해당 ADR에서 확인한다.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans or superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox syntax for tracking.

**Goal:** 현재 노드 관계와 근거 있는 전환 타임라인을 콘솔에 제공한다.

**Architecture:** 현재 API를 공유 조회하고 순수 화면 모델을 통해 Vue/SVG 컴포넌트에 전달한다. 전환 상태 변경 이벤트는 기존 트랜잭션에 저장하고 Agent의 실제 단계 시각을 재사용한다. 서버 작업과 화면 작업은 합의된 DTO를 기준으로 병렬 수행한다.

**Tech Stack:** 기존 Spring/JPA, Vue/TypeScript, SVG, Node 내장 테스트.

**Spec:** [ADR-0019](../../adr/0019-ha-observation-visualization.md). 대화에서 승인된 설계를 기록했다.

## Global Constraints

- 한글 계약 주석, 명확한 이름, 단일 책임, 기존 HA 정책·잠금·API 응답 보존.
- 별도 브랜치 사용. 외부 그래프 의존성 추가 없음.
- 미관측 값·중간 시각·RTO·과거 토폴로지 추정 금지.

## Review Focus

- 응답 도착 순서가 바뀌어도 다른 클러스터 데이터가 섞이지 않는다.
- 관측 만료·연결 실패가 정상으로 표시되지 않는다.
- Primary 승격 후 같은 인스턴스가 중복 노드로 표시되지 않는다.
- 중복 Agent 결과와 보호 확인 반복은 이력을 중복 생성하지 않는다.
- 기존 전환의 누락된 이벤트와 잘못된 시각을 숨기거나 추정하지 않는다.

## Task 1: 영속 전환 이벤트와 조회 API

**Files:** `ha/domain/TransitionRun.java`, 신규 이벤트 및 조회 서비스·Controller, 관련 테스트, migration.
**Interface:** `GET /api/clusters/{clusterId}/transitions/{transitionId}/timeline` → 전환 식별자와 source/target, events(id, sequence, phase, status, targetInstanceId, occurredAt, recordedAt, reason, evidenceSource), coverage.

- [x] 영속 재조회·중복·롤백·클러스터 불일치·잘못된 근거 테스트 작성 후 실패 확인.
- [x] 기존 전환 상태 변경과 동일 트랜잭션에 이벤트 저장, allowlist로 기존 Agent stages 변환.
- [x] Java 대상 테스트와 전체 회귀 테스트 통과.

## Task 2: 화면 데이터와 조회 제어

**Files:** `features/cluster-observation/observationViewModel.ts`, `useClusterObservation.ts`, `types.ts`, API, Node 테스트.
**Interface:** 현재 snapshot → 노드·연결·요약. timeline → 유효한 이벤트·기록 구간. 조회 결과는 최신 요청만 반영.

- [x] 미확인·만료·중복 노드·시각 역전·늦은 응답 테스트 작성 후 실패 확인.
- [x] 순수 변환과 취소 가능한 공유 조회 구현.
- [x] Node 테스트 통과.

## Task 3: 시각화와 기존 콘솔 연결

**Files:** `features/cluster-observation/components/`의 요약·연결도·상세·타임라인, `pages/ClusterDetailPage.vue`.
**Interface:** 컴포넌트는 표시 데이터와 선택 이벤트만 사용, 기존 운영 요청은 페이지 유지.

- [x] 연결도·근거 상세·전환 선택·단계 타임라인 구현.
- [x] 콘솔 빌드 및 Vue 렌더링으로 빈 상태·조회 실패·만료·전환 근거 확인.
- [x] 실제 Safari의 `/clusters`에서 Primary·Replica·HAProxy 연결도, 정상 관측, Replica 클릭 상세와 복제 지연을 확인.
- [ ] 좁은 화면·키보드 조작·실제 전환 사건 선택 검증은 별도 확인 필요.
- [x] 독립 코드 검토와 문서·마이그레이션 안내 정리.

## 검증 결과 · 2026-12-24

- Java 회귀 테스트: 499개 통과, 실패·오류·건너뜀 없음. 장애 테스트 컴파일 통과.
- 콘솔 Node/Vue 렌더링 테스트: 35개 통과. 관측 및 라우팅 만료, 늦은 응답, 미확인 값, 전환 근거 표시 검증.
- 콘솔 TypeScript 검사와 프로덕션 빌드 통과. 기존 큰 번들 경고는 남아 있다.
- Docker `TransitionAcceptanceTest`: 9개 통과. 관측 기반 자동 전환, 30초 중단, 보호 복원, 계획 전환, 승인 PITR 전환 검증. 실제 타임라인 API의 차단·승격 근거를 `ha-timeline.json`에 저장했다.
- 마지막 Replica 라우팅 만료 필드 추가는 Java 회귀 및 콘솔 테스트로 확인했다. Docker 수용 테스트는 해당 읽기 필드 추가 전 서버로 실행했다.
- 실제 Safari에서 노드 선택 및 현재 연결도를 확인하고 스크린샷을 캡처했다. 예시 페이지는 제거했고 단위 테스트용 입력 데이터만 유지한다. 실제 클러스터에는 전환 이력이 없어 전환 사건 조작은 검증하지 않았다.
- 사용자 요청에 따라 로컬 API·Worker를 갱신했다. Metadata를 로컬 백업 후 기본 스키마 갱신을 적용했고, 기존 실습 DB #8을 Primary로 클러스터와 Replica 1개를 구성했다. 자동 HA는 비활성이며 원본 업무 데이터를 보존했다. [실습 문서](../../ha/experiments.md)의 시각화 절차와 [007 스키마 변경](../../migrations/007-transition-timeline.sql)을 제공한다.
