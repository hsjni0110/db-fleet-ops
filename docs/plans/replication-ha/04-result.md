# Step 04. 백업·복구·보존 결과

상태: 구현·수용 검증 완료. 기준 커밋 `78380d1`.

## 무엇을 왜 바꿨는가

| 변경 | 이유 한 줄 | 구현·확인 위치 |
|---|---|---|
| 정기 백업 정책을 기존 BACKUP Job에 연결 | 같은 예정 시각을 두 번 처리해도 백업을 중복 생성하지 않는다 | `BackupPolicyService`, `BackupPolicyApiTest` |
| 출처가 고정된 덤프와 별도 컨테이너 검증 | 파일 생성 성공과 실제 복원 성공을 구분한다 | `mysql_dump_runner.go`, `dump_verification.go` |
| 독립 Binlog 수집과 불변 아카이브 | 부분 수신·미완료 거래를 복구 가능 범위로 표시하지 않는다 | `binlog_collector.go`, `BinlogPublicationTest` |
| 저장 아카이브 기반 Recovery 계획·실행 | 원본 DB가 꺼져도 이미 보관한 범위로 복구한다 | `RecoveryBackupSource`, `runner.go`, `artifacts.go` |
| 복구 참조와 명시적 정리 Job | 실행 중인 복구 파일을 지우지 않고 만료 자료만 선택해서 정리한다 | `ArtifactRetentionService`, `RecoveryArtifactReferences` |
| 보호 상태·참조 해제 화면 | 어떤 범위가 확정됐고 무엇 때문에 삭제가 막혔는지 확인한다 | `DataProtectionPanel.vue`, `RecoveryPage.vue` |

## 확인된 동작

- 실제 MySQL 8.4.13에서 정책 → 백업 → 네트워크가 격리된 복원 검증 → 아카이브 게시를 확인했다.
- 원본 종료 후 저장한 확정점으로 복원·재생·검증했다. 복구본 합계는 30, 별도 Agent 수용 실험에서 원본을 다시 켠 뒤 합계는 100으로 원본 불변을 확인했다.
- 복구가 참조 중인 만료 파일 정리는 HTTP 409였다. 참조 해제 후 명시적으로 정리하면 DELETED가 되고, 기존 계획의 재시도는 409로 차단된다. 복구 컨테이너와 결과 이력은 남는다.
- 실제 덤프 연결의 UUID가 사전 관측과 달라지면 백업을 실패시킨다. 부분 거래·체크섬 오류·과거 위치의 보고는 확정 범위를 전진시키지 못한다.
- 파일 fsync 후 게시 전, 게시 후 metadata 기록 전의 자식 프로세스 종료를 주입했다. 재시작 후 같은 내용은 아카이브 하나로 게시한다.
- 원본 접속 실패는 이전에 저장한 파일을 재검증한 범위만 유지한다. 로컬 파일 손상은 그 범위도 무효화한다.

Java 385개·Docker 수용 17개 모두 실패 0·skip 0, Go 전체 패키지와 콘솔 빌드 통과. [실행 증거와 성공 기준별 판정](../../experiments/platform/STEP-04/2026-12-14/README.md).

## 직접 확인

Docker가 실행 중인 저장소 루트에서 다음 명령을 실행한다. 테스트는 별도 API·Worker·Agent·metadata·업무 MySQL을 생성하고 자신이 만든 자원만 정리한다.

```bash
FAILURE_TEST_REQUIRE_DOCKER=true ./gradlew platformAcceptanceTest --tests '*DataProtectionAcceptanceTest'
```

보고서: `build/reports/tests/platformAcceptanceTest/index.html`.

- `scheduledBackupProducesIsolatedVerifiedArtifact`: 정책 API, 격리 검증, 원본 종료, 시점 복구, 참조 중 삭제 거부, 참조 해제, 명시적 정리, 복구본·이력 보존을 확인한다.
- `rotationReconnectPreservesContinuousRange`: 실제 MySQL의 로그 회전, 이미 보관한 원본 로그 만료, 수집 재시작, 저장 로그 손상, 원본 없는 시점 복구를 확인한다.
- `ArtifactRetentionApiTest`: 복구 참조 등록과 삭제 요청을 동시에 실행해 둘 중 하나만 성공하는지 확인한다.
- `TestCollectorCrashNeverAdvancesPublication`: 파일 확정 전후 프로세스를 종료하고 재게시 중복이 없는지 확인한다.

## 콘솔에서 확인

1. 검증할 업무 테이블이 있는 DB 상세의 **백업·복구 가능 범위**에서 백업 주기와 보존 일수를 입력하고 보호 정책을 켠다. 격리 검증에는 호스트에 추가 1 CPU·1 GiB 메모리·10 GiB 논리 디스크 예산이 필요하다.
2. 최근 정책 Job에서 덤프와 격리 복원 검증 결과를 확인한다. 산출물의 출처 UUID·버전·수신 좌표·확정 좌표·확정 시각을 함께 본다.
3. 기존 복구 화면에서 확정 범위 안의 시각을 선택해 분석하고 실행한다. 복구본 검증만으로 서비스가 전환되지는 않는다.
4. 더 이상 해당 계획을 실행하지 않을 때 **백업 참조 해제**를 누른다. 실행 중이거나 종료 불명인 작업은 해제할 수 없다. 참조 해제는 복구본과 결과 이력을 삭제하지 않는다.
5. 보존 기간이 지난 산출물은 **만료 · 삭제 후보**로 표시된다. **만료 자료 정리**를 명시적으로 요청해야 파일이 삭제된다. 정리된 파일의 이력은 남는다.

## 배포와 범위

- 기존 metadata에는 `docs/migrations/004-data-protection.sql`을 001~003 이후 적용한다. 기존 백업·Job·Task·복구 ID를 유지한다. 새 DB는 기존 Hibernate 초기화 방식을 따른다.
- 기존 Compose 파일을 계속 사용한다. API·Worker·Agent 이미지를 함께 갱신한다. 이 문서를 읽는 것만으로 기존 환경을 변경하지 않는다.
- 신규 보호 정책은 검증된 MySQL 8.4.13 프로필을 대상으로 한다. Agent는 8.4.13 클라이언트와 기존 8.0용 덤프 도구를 함께 유지한다. 최소 이미지에 없는 `mysqlbinlog`는 같은 버전의 공식 RPM에서 가져오고 서명을 검사한다. 기존 MySQL 8.0 복구 호환 경로는 유지한다.
- 신규 관리형 DB에는 지정 스키마의 EVENT·TRIGGER·SHOW VIEW 권한을 내부 관리 계정에 추가한다. 기존 컨테이너의 권한은 자동으로 변경하지 않으므로 보호 백업 전에 운영자가 확인해야 한다. 서비스 계정 권한은 그대로다.
- 보호 산출물은 **SCHEMA** 범위다. 스키마 복구에 원본 GTID를 이식하지 않으며 인스턴스 전체 복제 seed로 취급하지 않는다.
- 수집은 10초 주기의 pull 방식이며, 늦은 게시·다운로드·파일 재검증에 따른 추가 지연과 저장 비용이 있다. 현재 전체 파일을 메모리에 적재하므로 대용량 운영 전 스트리밍·저장 예산 검증이 필요하다. 과거 아카이브는 불변이고 새 기준점이 확정되면 이전 기준점의 확장을 멈춘다. 자동 파일 정리는 하지 않는다.
- 최신 구간 조회는 저장소 전체의 무손실 보장이 아니다. Mac·Agent 저장소 전체 손실은 원격 DR 범위이며 이번 단계에 포함하지 않는다.
- 실제 브라우저 조작은 수행하지 않았다. UI는 타입 검사·빌드와 대응 API 수용 테스트로 확인한다.
