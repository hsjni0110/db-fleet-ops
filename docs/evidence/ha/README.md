# 실험 증거

이 디렉터리는 기존 로컬 실행 보고서에서 공개 설명에 필요한 측정값과 판정 필드만 추출해 보존한다. 문서 개편 중 새 실험을 실행한 결과가 아니다. 원본의 인증 정보·컨테이너 식별값·요청 식별값을 전체 복사하지 않았으며, 결과 상태와 측정값을 새로 만들어 넣지 않았다.

| 파일 | 출처 | 의미 |
|---|---|---|
| [failover-strategy.json](failover-strategy.json) | 2026-12-24 `build/reports/platform/failover-strategy/.../result.json` | Primary 종료 시 LOSSLESS 중단과 BEST_EFFORT 서비스 커밋, Fencing, 최종 GTID 미확인 |
| [read-scaling.json](read-scaling.json) | 2026-12-30 `build/reports/platform/step07-read-scaling.json` | 관측 표본, Replica 수 변화, 읽기 오류 수, 신규 Replica 응답 여부 |

각 JSON의 `source`는 추출 당시 로컬 원본 경로다. `build/`는 생성 디렉터리이므로 새 실행으로 덮어써질 수 있다. 이 디렉터리의 추출본은 그와 구분한다. Docker Fencing 결과 `false no`는 컨테이너 `Running=false`, 재시작 정책 `no`라는 뜻이다.

[Replica 부하 화면](../../images/ha/replica-load.png)은 사용자가 대화에서 제공한 실제 화면을 편집 없이 복사했다. 정확한 촬영 시각은 이미지에 없으므로 특정 보고서 표본과 동일 시점이라고 주장하지 않는다. [복구 검증 화면](../../images/walkthrough/06-result.png)은 기존 저장소의 실제 복구 결과 화면이다. UI 개편 전 화면이며 현재 메뉴 배치 안내로 사용하지 않는다.

2026-12-20 전환 구간 시간은 [Step 06 결과](https://github.com/hsjni0110/db-fleet-ops/blob/296e99d/docs/plans/replication-ha/06-result.md), 로컬 예산 정리 후 약 75초·100초 관측은 [Step 07 조사 기록](https://github.com/hsjni0110/db-fleet-ops/blob/296e99d/docs/plans/replication-ha/07-read-autoscaling.md)을 인용했다. 이 두 기록은 여기에 원시 전체 실행 로그를 복제한 자료가 아니다. 단일 실행 시간과 이후 수정된 코드의 동작 보장을 혼동하지 않는다.

재실행에는 Docker와 테스트용 자원 여유가 필요하다.

```sh
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*FailoverStrategyAcceptanceTest'
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*ReadScalingAcceptanceTest'
```

실행 코드가 생성하는 보고서와 `build/reports/tests/platformAcceptanceTest/index.html`을 확인한다. 새 결과는 날짜·환경·커밋을 함께 기록하며 기존 실행과 구분한다. 유실 확인 불가를 유실 0건으로 바꾸거나, 단위 테스트를 실제 장애 실험으로 집계하지 않는다.

구조도와 Agent·장애 분기 그림은 현재 코드의 설명용 자료다. `images/ha/`의 SVG 원본과 PNG를 함께 보관한다. `scale-out-observation.png`는 `read-scaling.json`에서 `completedRps`가 있는 표본의 종료 시각과 `ready` 값만 그렸으며 표본 사이를 보간하지 않았다.
