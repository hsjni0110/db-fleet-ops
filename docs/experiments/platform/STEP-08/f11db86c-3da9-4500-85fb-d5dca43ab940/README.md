# Step 08 실제 전체 수명 검증

2026-12-23 실행. **PASS** — 실제 제품 API와 MySQL로 전체 수명 16개, 실행 안전성 7개가 통과했다. [변경 이유·코드·앞 단계와의 연결](../../../../plans/replication-ha/08-result.md) · [기동과 복원 절차](../../../../../scripts/platform/README.md).

| 성공 기준 | 실제 확인 | 증거 |
|---|---|---|
| 관측 기반 HA | 전환 API를 호출하지 않고 장애 주입, 신규 Primary에서 쓰기 성공. 장애 전 성공 응답한 두 거래와 금액 보존 | ha.json, ha-result.json, api-trace.jsonl |
| 승인 PITR | 승인 기준의 다섯 행이 그대로 복원되고 이후 오갱신을 재적용하지 않음 | pitr.json, pitr-result.json |
| 불명 상태 차단 | 최종 상태를 확인할 수 없으면 기존 Primary를 바꾸지 않고 BLOCKED, 복구 성공으로 세지 않음 | blocked.json, blocked-result.json |
| 수집기 재시작 | 중단 중 표시 끝점이 증가하지 않고 이전 확정 끝점의 실제 행을 격리 복원 | collector-restart.json |
| 읽기 추가 | PITR 이후 새 사본이 실제 조회 처리 | read-growth.json |
| 제어부 복원 | Metadata·전체 Agent 파일·임의 키 복원 후 같은 Docker 자원·데이터·작업 수, 기존 백업으로 다시 복구 | control-restore.json |
| 외부 DB 보호 | 원본 소유권·주소·서버 UUID 유지, 격리 복구 실제 행 확인 | external.json |
| 참조 보호 | 참조 중 삭제 거절, 해제 후 명시 요청으로 파일 정리 | retention.json |
| 결과 재계산 | 서버 없이 원시 행·ACK로 HA/PITR/차단을 별도 판정 | *-result.json |

전체 이력에는 전환 6회가 있다. 자동 HA는 **1회 복구·3회 차단**, 계획 전환과 PITR는 각각 1회 복구다. 차단에는 계획 전환 시간대의 추가 HA 시도도 포함된다. 이를 자동 HA 6회 성공이나 동일 장애 반복 성공률로 표현하지 않는다. 차단은 서비스 미복구이며 성공 RTO 표본에서 제외한다. 보호 재개는 전환별 `protectionState=PROTECTED`와 후속 백업 ID로 따로 확인한다.

`manifest.json`은 환경·범위·파일 해시, `test-result.json`은 실행된 테스트 이름과 결과, `lineage.json`은 같은 논리 자산의 API 이력이다. 요청 본문/자격 증명/키/Agent 원장 원본/Metadata SQL 백업은 포함하지 않는다. API 로그는 경로·응답 코드·식별자만 저장한다. [앞선 실패 실행](../failed-attempts.json)을 별도로 보존한다.

재현:

```bash
./gradlew platformAcceptanceTest --tests com.dbfleetops.failure.platform.PlatformLifecycleAcceptanceTest --tests com.dbfleetops.failure.platform.OperationSafetyAcceptanceTest
python3 scripts/platform/run_acceptance.py verify docs/experiments/platform/STEP-08/f11db86c-3da9-4500-85fb-d5dca43ab940/ha.json
python3 scripts/platform/run_acceptance.py verify docs/experiments/platform/STEP-08/f11db86c-3da9-4500-85fb-d5dca43ab940/pitr.json
```

`blocked.json`의 재계산은 정상적으로 종료 코드 3(BLOCKED)을 반환한다. 테스트는 자신이 만든 소유 자원을 정리한다. 실패 진단에서 남은 격리 복원본 세 개와 그 전용 볼륨은 출처를 확인한 뒤 명시 정리했다. 운영 DB나 다른 Docker 자원은 정리하지 않았다.
