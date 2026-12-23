# Step 00: 복제 실험과 거래 검증

제품 기동과 운영 인수는 [플랫폼 절차](../platform/README.md)를 사용한다. 아래 고정 복제 환경은 거래 판정기용 fixture이며 제품의 동적 구축·HA 경로를 대체하지 않는다.

자동 전환 결과를 믿으려면 먼저 **정상 거래는 통과하고 유실·중복은 실패하는 판정기**가 필요하다. 이 단계는 고정된 Primary 1개/Replica 2개로 판정기를 검증한다. 모니터링 기반 승격·동적 생성·자동 증설은 다음 단계의 구현 대상이다.

## 시작

저장소 루트에서 Docker(OrbStack 또는 Docker Desktop)를 실행하고 다음 명령을 순서대로 실행한다. Python 3.10 이상, Docker Compose가 필요하다.

```bash
python3 -m venv .venv-ha
.venv-ha/bin/pip install -r scripts/ha/requirements.txt
.venv-ha/bin/python scripts/ha/lab.py up
.venv-ha/bin/python scripts/ha/lab.py status
```

고정 프로젝트 `fleetops-ha-step00`만 사용하며 기존 앱 Compose·DB·볼륨과 분리된다. 노드마다 1 CPU/768 MiB 상한, 임의의 loopback 포트를 사용한다. 비밀번호는 Compose와 스크립트의 **공개된 로컬 실험 전용 값**이다. 실제 데이터/운영 자격 증명을 넣지 않는다. 이전 Step 00 스키마의 볼륨이 있다면 증거를 보존하고 `lab.py down` → `lab.py up`으로 재생성한다. `CREATE TABLE IF NOT EXISTS`는 기존 컬럼의 collation을 변경하지 않는다. MySQL 8.4.13 digest를 고정했고 이번 검증은 Mac arm64에서 수행했다.

정상 출력: 서로 다른 UUID 3개, `gtid_mode=ON`, Replica의 I/O/SQL 스레드 `Yes`, `super_read_only=1`. 이 시점의 `Seconds_Behind_Source`가 0이라는 사실만으로 정합성을 판정하지 않는다. 이미지 초기화 거래 때문에 Replica 자체 UUID의 GTID도 존재한다. 엄격한 후보 선출용 GTID 기준은 후속 단계에서 별도로 정한다.

## 직접 확인

동일 실험 DB를 초기화하므로 아래 테스트와 부하 명령은 **한 번에 하나씩** 실행한다.

```bash
.venv-ha/bin/python -m unittest discover -s scripts/ha/tests -v
```

Docker가 없거나 복제가 비정상이면 통합 테스트가 실패한다. 건너뛰기를 성공으로 세지 않는다. 마지막 `OK`는 다음 assertion이 통과했다는 뜻이다.

| 확인할 테스트 | 직접 확인하는 효과 |
|---|---|
| `test_two_replicas_have_distinct_identity_and_catch_up` | 실제 3노드 복제와 읽기 전용 계정 확인 |
| `test_concurrent_retry_commits_once_and_changed_payload_is_rejected` | 같은 ID 8회 동시 요청 → 업무 효과 1건, 재고 2만 차감; 다른 내용은 거절 |
| `test_commit_reply_is_dropped_then_retry_reuses_result` | COMMIT 응답을 읽지 않고 연결을 닫아 UNKNOWN → 재시도 후 효과 1건 |
| `test_frozen_snapshot_retains_loss_after_data_is_recreated` | 성공 거래 1건 삭제 → FAIL; 다시 복원해도 이전 FAIL 보존 |
| `test_snapshot_records_real_write_fence_and_restores_primary` | 실제 쓰기 차단 후 비교, 종료 후 정상 쓰기 복원 |
| `test_request_ids_are_case_and_accent_sensitive` | 대소문자·악센트·끝 공백이 다른 ID를 별개 거래로 처리 |
| `test_unknown_before_retry_is_not_counted_as_acknowledged_loss` | 재시도 후 ACK를 과거 ACK 유실로 잘못 계산하지 않음 |
| `test_result_json_corruption_is_detected` | 저장 결과 JSON만 손상돼도 FAIL |
| 검증기 fixture 테스트 | 누락·중복·값 오류 FAIL, 원장 누락 INCONCLUSIVE |

응답 유실 실험은 PyMySQL의 COMMIT 전송 후 응답을 읽지 않는 테스트 훅이며, 네트워크 프록시가 패킷을 유실시키는 실험은 아니다. 유실 실험도 실제 장애 승격이 아니라 Replica에서 binlog를 남기지 않고 데이터를 삭제하는 **판정기 대조군**이다.

결과는 실행마다 `docs/experiments/ha/STEP-00/acceptance-<시각>-<ID>/`에 저장된다. `consistency-result.json`이 있는 디렉터리에서 다음 파일을 열면 원장을 직접 대조할 수 있다.

- `workload.jsonl`: DB 외부의 요청·ACK·UNKNOWN 원장. 매 기록 flush/fsync.
- `before-retry.json`: 삭제 직후 결과. `lost` 요청 없음.
- `after-retry.json`: 복원 후 결과. `lost` 요청 있음.
- `consistency-result.json`: 바깥 `verdict=FAIL`, `lost_request_ids=["lost"]`, 안쪽 `after_retry.verdict=PASS`.

해당 경로를 대입하여 DB 없이 판정을 재계산할 수도 있다.

```bash
.venv-ha/bin/python scripts/ha/verify_consistency.py \
  <실험경로>/workload.jsonl <실험경로>/before-retry.json \
  --after <실험경로>/after-retry.json
```

각 snapshot의 `ledger_position`은 그 시점까지 기록한 요청/결과 이벤트 수다. 나중에 추가된 ACK는 이전 snapshot의 ACK 집합에 포함하지 않는다. 결과 JSON도 비교하며 필드가 없으면 증거 부족이다.

종료 코드: PASS `0`, FAIL `1`, INCONCLUSIVE `2`. 위 의도적 유실 사례는 **1이 예상 결과**다. DB 외부 원장도 같은 Mac 디스크이므로 물리 호스트 손실까지 보호하지는 않는다.

## 읽기 부하 기준선

```bash
.venv-ha/bin/python scripts/ha/workload.py --rates 10,100,500 --seconds 10
```

10만 행의 범위 집계를 Replica A에 고정 도착률로 요청한다. 4개 지속 연결과 제한된 대기열을 사용한다. p95는 예정 도착 시점부터 응답까지이며 연결/대기 시간도 포함한다. 늦은 발행이나 대기열 포화로 못 보낸 요청을 `dropped`에 포함한다. `completed_rps`만 보고 전체 수요를 처리했다고 판단하지 않는다.

출력 경로의 `manifest.json`은 버전/digest·소스 해시·GTID·자원·쿼리를, `read-<rate>.json`은 원시 측정을, `read-baseline.json`은 집계를 담는다. 첫 저부하 p95의 2배를 탐색 목표로 표시한다. 짧은 1회 측정은 최대 처리량이나 운영 SLA의 근거가 아니며, 후속 확장 실험에서는 동일 조건의 반복 측정이 필요하다.

## 원복

```bash
.venv-ha/bin/python scripts/ha/lab.py down
```

이 실험 프로젝트의 컨테이너/네트워크/볼륨만 삭제한다. 증거 파일은 남는다. `up`으로 새 실험을 시작할 수 있다. 장애 주입 도중 강제 종료해서 복제가 깨졌다면 실험 증거를 먼저 보존한 뒤 `down`, `up`을 실행한다. 결과 파일은 기존 저장소 정책에 따라 Git에서 제외되며 [완료 보고서](../../docs/plans/replication-ha/00-result.md)에 대표 결과를 기록한다.
