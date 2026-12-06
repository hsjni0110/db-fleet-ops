# DB FleetOps Go Agent

관리 대상 호스트에서 실행되는 Go Agent. 관제 서버에 등록한 ID·토큰으로 Task를 가져오고, 실행 중 lease를 갱신하며, 실행 번호와 보고 ID를 포함해 결과를 전송한다. lease 소실 시 실행 context를 취소하고 이전 실행의 결과 보고를 중단한다.

## 지원 Task

- `COLLECT_LINUX_STATUS`: 호스트 상태 수집
- `MYSQL_LOGICAL_BACKUP`: 논리 백업, 선택적 binlog 좌표 수집
- `MYSQL_RESTORE_VERIFY`: 백업 복원 및 기술·업무 규칙 검증
- `MYSQL_RECOVERY_CATALOG`, `MYSQL_RECOVERY_PLAN`: 복구 아카이브·트랜잭션 분석
- `MYSQL_RECOVERY_RESTORE`, `MYSQL_RECOVERY_REPLAY`, `MYSQL_RECOVERY_VERIFY`: 격리 인스턴스 복원·binlog 재생·복구 검증

백업 검증과 복구 검증은 서로 다른 Task다. 복구는 MySQL 8.0의 실제 백업·ROW binlog를 지원하며, 운영 DB 수정·서비스 라우팅은 연결하지 않는다. [복구 API·배포 설정](../docs/api/recovery-api.md)

## 실행

```bash
cd agent-go
go test ./...
CONTROL_PLANE_URL=http://localhost:8080 go run ./cmd/db-fleet-agent
```

`AGENT_STATE_FILE`에 등록 ID·토큰을 보관한다. 기존 Agent의 상태 파일을 다른 Agent와 공유하지 않는다. `BACKUP_DIRECTORY`는 백업 저장 경로이며, 복구와 별도로 유지한다.

복구는 API가 전달한 검증된 백업 메타데이터와 현재 관리 DB의 binlog를 사용한다. `BACKUP_CAPTURE_BINLOG_POSITION=true`로 백업 당시 binlog 좌표와 원본 UUID를 기록한다. `BACKUP_DIRECTORY/recovery/`에 계획별 로그 manifest를 보관하며 별도의 DB별 아카이브 매핑 파일은 필요하지 않다.

Docker CLI·daemon 접근과 `mysql:8.0-debian` 이미지가 필요하다. 기본 Compose의 Agent에 Docker socket을 연결한다. 원본 MySQL 계정에는 백업 및 binlog 수집 권한이 필요하다. 복구 인스턴스는 네트워크를 격리하고 원본과 별도 데이터 볼륨을 사용한다. API·Worker에는 Docker 접근이 필요 없다.

복원·재생 Task는 첫 lease 만료 시 시간 초과로 종료한다. Agent도 실행 번호가 2 이상이면 자동 재적용을 거부한다. 재생 시작 마커도 복구 인스턴스에 저장한다. 불확실한 실행은 신규 인스턴스·Job으로 재복구하며, 읽기 전용 분석·검증 Task는 기존 lease 재시도 정책을 사용한다.
