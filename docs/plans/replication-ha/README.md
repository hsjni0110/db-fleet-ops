# 단계별 개발 기록

이 디렉터리는 Step 00~08의 설계·검증 이력이다. 현재 동작은 [HA 아키텍처](../../ha/architecture.md), [읽기 확장](../../ha/read-scaling.md), [ADR](../../adr/README.md)을 먼저 읽는다.

| 기록 | 당시 검증 목적 |
|---|---|
| [00](00-result.md) | 부하 생성과 독립 데이터 판정 도구 |
| [01](01-result.md) | 물리 자산 식별과 Task 독립 관측 |
| [02](02-result.md) | 작업 충돌·예약·응답 유실 |
| [03](03-result.md) | 관리 DB 생성과 사용 가능 판정 |
| [04](04-result.md) | 백업·Binlog·격리 복구 |
| [05](05-result.md) | 전체 seed와 읽기 라우팅 |
| [06](06-result.md) | 무손실 우선 HA·계획 전환·PITR |
| [07 당시 결과](07-result.md) | 이후 폐기된 애플리케이션 계측 기반 확장 |
| [07 현재 구현 기록](07-read-autoscaling.md) | Agent 관측 확장·분리 프로세스·예약·축소 수정 |
| [08](08-result.md) | 전환 이후 백업·복구까지의 전체 수명 |

06 이후 [가용성 우선 Failover](../../adr/0020-configurable-failover-strategy.md)를 추가했다. 07·08 당시 애플리케이션 QPS·p95 계측은 [Agent 관측](../../adr/0009-read-only-autoscaling.md)으로 대체했다. 테스트 개수·메뉴명·단일 실행 수치는 작성 당시 결과이며 현재 운영 보장값이 아니다. 과거 실패 원인을 보존하기 위해 결과 기록은 삭제하지 않는다.
