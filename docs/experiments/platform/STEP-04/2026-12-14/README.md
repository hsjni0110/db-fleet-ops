# Step 04 실행 증거 · 2026-12-14

판정: **PASS**. 기준 `78380d1`, 변경 브랜치 `feat/step04-data-protection`.
변경 전에는 수동 백업과 요청 시 로그 수집을 사용했다. 정기 정책·확정 구간·참조 보호를 연결해 원본이 중단되어도 보관한 범위의 복구와 명시적 정리를 수행한다.
구현 위치·변경 이유·화면 확인 순서는 [Step 04 결과](../../../../plans/replication-ha/04-result.md), 결정은 [ADR-0016](../../../../adr/0016-data-protection-and-retention.md)을 따른다.

| 성공 기준 | 실행한 검증 | 결과·증거 |
|---|---|---|
| 일정 중복 방지 | `BackupPolicyApiTest.scheduledBackupRunsOnceAcrossRepeatedTicks` | 반복 tick·서비스 재생성 후 같은 예정 시각의 Job 1개 |
| 덤프 출처 고정 | `TestProtectionCollectionIntegration/dumpSessionRejectsSourceChangedAfterProbe` | 실제 dump 연결 UUID 변경 시 거부, [로그](protection.txt) |
| 부분 거래·게시 중단 | `TestCollectorNeverPublishesPartialTransaction`, `TestCollectorCrashNeverAdvancesPublication` | 완전한 거래까지만 확정, 파일 동기화/rename/게시 직후 종료 후 중복 아카이브 0 |
| 회전·공백·손상·버전 | `rotationReconnectPreservesContinuousRange` | 회전·재연결 통과, 보관하지 못한 원본 로그 만료·로컬 손상·버전 불일치 차단 |
| 다운로드 출처 고정 | `downloadRejectsDifferentServerDespiteMatchingPositions` | SQL은 A, 다운로드는 B로 보내도 B의 GTID가 게시되지 않음 |
| 장기 이력과 보존 | `ArtifactHistoryTest` | 다른 DB의 최신 수집 대상 유지, 180시간 이력의 만료 자료도 페이지 조회 가능 |
| 원본 없이 시점 복구 | `scheduledBackupProducesIsolatedVerifiedArtifact` | 원본 종료 후 복구 `PASSED`, SQL `SELECT SUM(quantity) FROM stock` = **30**, [API](protection-api.json)의 `restoredSum` |
| 원본 불변 | `TestProtectionCollectionIntegration` | 복구본 합계30, 원본 재기동 후 합계100. 원본을 덮어쓰지 않음 |
| 참조 중 삭제 금지 | 위 API 수용 및 `ArtifactRetentionApiTest` | pin 중409, pin/삭제 경쟁에서 하나만 성공, 해제 후 정리, 복구본·이력 보존 |
| 오래된 증거 사용 금지 | `BackupArtifactTest`, `RecoveryBackupSourceTest` | legacy UNKNOWN, 무효화/정리된 보호 백업은 legacy로 우회하지 않음 |
| 기존 기능 보존 | 전체 platform 수용17개 | 기존8.0 PITR [로그](recovery.txt), 장시간 백업 중 관측 [로그](monitor.txt) |

전체 Java387개·Docker 수용17개 모두 실패0/skip0. Go 전체 패키지와 콘솔 빌드 통과. 상세 집계는 [manifest](manifest.json).

## 재현

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*DataProtectionAcceptanceTest'
```

`build/reports/tests/platformAcceptanceTest/index.html`에서 두 수용 테스트를 확인한다. 테스트는 별도 API·Worker·Agent·metadata·업무 DB를 만들고 소유 자원만 정리한다. 보존 기간 대기를 줄이기 위해 테스트 metadata의 해당 artifact 생성 시각만 8일 전으로 조정한다. 정책 활성화·복구·정리는 실제 API, 복원 데이터는 실제 SQL로 검증한다.

API 자료는 정책·산출물의 UUID/hostId/instanceId·Job/복구 ID·확정 좌표·참조·정리 결과를 연결한다. 인증 정보는 저장하지 않는다. 테스트 종료 후 해당 컨테이너는 남지 않으므로 직접 조작하려면 결과 문서의 콘솔 절차로 별도 DB를 사용한다.

## 조건과 한계

단일 Mac Docker, 신규 보호 MySQL8.4.13, 기존8.0.39 호환, 3~4행 기능 fixture의 최종 통합 실행1회다. 성능·RPO/RTO·대용량 내구성 수치로 일반화하지 않는다. API 수용과 UI 빌드는 확인했으나 브라우저 클릭 검증은 하지 않았다. 10초 pull과 전체 파일 재조회/메모리 적재·불변 아카이브의 저장 비용이 있다. 원격 저장소 장애·호스트 전체 손실 보호는 후속이다.
