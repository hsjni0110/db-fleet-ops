# ADR-0002. 복제 관측을 일반 Task 실행에서 분리

**날짜:** 2026-12-11 · **상태:** 제안 — 확장 계획의 설계 기준, 구현/실험 검증 전

## 배경과 결정

Agent Heartbeat, 일반 Task worker, Replication monitor를 독립 실행 흐름으로 둔다. Task가 mysqldump 완료를 기다리는 동안에도 DB 장애와 관측 공백을 구분해야 한다.

## 대안과 선택 이유

관측을 주기적 Task로 넣으면 기존 흐름을 재사용하지만 백업 뒤에 대기한다. API 서버 직접 probe는 Agent의 네트워크 접근 경계를 우회한다. Agent의 별도 read-only probe와 인증된 보고 API를 선택한다.

## 영향과 제약

goroutine뿐 아니라 pool·timeout·동시성·buffer 상한을 둔다. 관측은 제어권이나 쓰기 차단 증거가 아니다. sequence/generation과 freshness 검사가 필요하며 누락은 UNKNOWN/STALE로 남긴다.

## 성공 기준

v2 Step 01/07에서 백업 중 관측, API 중단, stale/역순/중복 보고 및 lag=0 오판 방지 검사를 통과한다.

## 검증 및 상태 갱신

[전체 계획](../11-Replication-HA-DR-확장-계획.md)의 해당 Step 결과를 연결한 뒤 채택 여부와 검증 범위를 갱신한다. 실패 시 결정의 한계를 기록하며 실험 없이 운영 보장으로 바꾸지 않는다.
