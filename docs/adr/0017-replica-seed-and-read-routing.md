# ADR-0017. Replica 전체 seed와 읽기 경로

- 상태: 채택·수용 검증 완료
- 범위: Step 05

## 결정

Replica는 동일 MySQL 8.4.13 관리형 인스턴스의 전체 업무 스키마로 만든다. `SCHEMA` 백업에 서버 전체 GTID가 있어도 전체 seed로 인정하지 않는다. 원본 UUID·스키마 목록·GTID·파일 SHA-256을 함께 기록하며, 실제 파일과 복원본 검증이 끝나기 전에는 읽기를 허용하지 않는다.

운영자는 최초 seed 검증 과정에서 **최대 30초의 원본 쓰기 중지**를 허용했다. 이를 넘기면 생성을 중단하고 미완성 사본을 격리한다. 컨테이너 준비는 쓰기 중지 전에 수행한다.

쓰기 중지는 전용 SQL 세션의 `FLUSH TABLES WITH READ LOCK`으로 처리한다. `super_read_only` 같은 영구 서버 설정을 원본에서 바꾸지 않는다. 잠금 획득에 최대 5초, 실제 seed 작업에 최대 23초, 해제 확인에 최대 1초를 배정하고 전체 제한 30초를 적용한다. 잠금 세션은 작업 중 추가 쿼리를 보내지 않고 서버 `wait_timeout=24`로 만료되게 한다. Agent 종료로 정상 해제가 실행되지 않아도 연결 종료 또는 서버의 유휴 세션 만료가 잠금을 해제한다.

이 제한은 정상적으로 실행되는 MySQL의 세션·타이머에 의존한다. 서버 자체 Hang이나 Docker VM 정지는 30초 내 쓰기 재개를 보장하지 않는다. 해제 확인에 실패하면 성공으로 처리하지 않는다. seed 외부 작업의 종료를 확인하지 못하면 자원 예약을 유지하고 재실행을 차단한다.

복제 연결에는 관리 계정을 재사용하지 않고 사본별 전용 계정을 만든다. MySQL의 `SOURCE_PASSWORD`는 최대 32자이므로 24바이트 난수로 32자 비밀번호를 생성하고 `REPLICATION SLAVE`만 부여한다. 비밀번호는 SQL 표준 입력으로만 전달하며 Job·Task·manifest에 기록하지 않는다. 해당 계정 생성은 원본 로컬 bootstrap으로 처리해 업무 GTID에 추가하지 않는다. 중간 실패 후 계정이 남을 수 있으므로 instanceId 기반 계정 식별로 확인하고 자동 재실행하지 않는다. [MySQL 복제 접속 설정](https://dev.mysql.com/doc/refman/8.4/en/change-replication-source-to.html)

Replica의 MySQL 포트는 Mac에 직접 공개하지 않는다. 업무 클라이언트는 HAProxy의 분산 읽기 포트로 접속하며, 전용 Docker 네트워크는 Agent·DB·Proxy의 관리 및 복제 통신에 사용한다. 정상 배출은 HAProxy 신규 연결 차단 후 기존 연결 0을 확인하고 컨테이너를 중지한다. 관리 네트워크를 통한 직접 읽기 계정 연결도 추가 확인하지만, 관리자 권한으로 새 우회 경로를 만드는 행위까지 제어하지는 않는다. Primary의 기존 Mac 접속 방식은 유지한다.


Proxy는 clusterId의 앞 32비트로 20000~59999 사이 고정 포트 쌍을 선택한다. 임시 공개 포트는 실제 Docker 재시작에서 바뀌므로 사용하지 않는다. 다른 서비스/클러스터와 포트가 충돌하면 생성 실패로 남기고 기존 경로를 변경하지 않는다. 자동 포트 재배정이나 다중 호스트 서비스 발견은 지원하지 않는다.

## 선택 이유와 대안

- 전체 seed와 공통 GTID/행 대조는 부분 복원본의 잘못된 편입을 막는다. SCHEMA 백업/PITR 경로는 유지한다.
- 온라인 물리 snapshot은 쓰기 중지 시간을 줄일 수 있지만 현재 저장·복원 경로와 다른 도구 및 프로필 검증이 필요하다. 이번에는 운영자가 허용한 최대 30초 안의 논리 seed로 제한한다. 그 안에 끝나지 않는 데이터 규모는 거절한다.
- 영구 쓰기 금지 설정 대신 세션 잠금 수명에 쓰기 중지를 연결한다. 소스 데이터 손상 복구와 실패 자원 삭제를 자동화하지 않는다.
- MySQL 8.4.13·동일 호스트·InnoDB·PK·통제된 스키마를 먼저 지원한다. Event/Trigger/Routine/View와 필터를 사전 거절하며, 관리 계정에 보이지 않는 다른 스키마 객체도 소유 컨테이너의 root 조회로 검사한다.
- 기존 Job/Task·예약·실행 journal을 재사용한다. 사본별 새 UUID/볼륨을 만들고, 동일 명령의 결과를 재전송한다. 종료 불명 작업은 재실행하지 않는다.
- 복제 관측은 5초 주기·최대 동시 4개·단계별 3초 제한으로 백업과 분리한다. GTID/오류/읽기 전용/15초 신선도를 통과한 후보를 HAProxy에 반영하고, 실제 반영 응답까지 별도 기록한다. TCP Proxy는 SQL 종류를 판별하지 않는다.
- HAProxy 기본 HTTP health check가 Controller의 readiness(상태 코드만 반환)를 1초마다 확인한다. 15초 관측 만료·격리·Controller 응답 실패 시 신규 읽기를 막고 기존 연결을 종료한다. Agent가 정지해도 이 확인은 Proxy에서 계속된다. 정상 DRAINING은 관측이 신선한 동안 기존 연결을 유지한다. API 응답에는 비밀이나 자산 상세가 없다. 현재 HTTP/IPv4 전용 관리 네트워크를 지원한다.
- Controller/metadata 중단도 분산 읽기를 차단하는 가용성 비용을 받아들인다. Primary의 UUID·쓰기 가능 상태는 Replica 상태 조회 전에 별도 확인하고 라우팅을 독립적으로 조정한다. 따라서 모든 Replica가 부적격이어도 정상 Primary 경로를 복구할 수 있다.

## 성공 기준과 검증

실제 MySQL에서 쓰기 차단/정상 해제/23초 작업 중단/잠금 세션 방치 후 서버 만료를 확인한다. 두 업무 스키마의 GTID·행 대조, seed 뒤 추가 거래 복제, 명령 재전송 실행 1회, 실제 읽기 분산, 배출 취소/완료, Proxy 재시작 차단/복귀를 수용 테스트로 검증한다. 결과와 사용자 확인 절차는 [Step 05 결과](../plans/replication-ha/05-result.md)에 기록한다.

## 참고

- [MySQL mysqldump와 GTID 범위](https://dev.mysql.com/doc/refman/8.4/en/mysqldump.html)
- [MySQL FLUSH TABLES](https://dev.mysql.com/doc/refman/8.4/en/flush.html)
- [MySQL wait_timeout](https://dev.mysql.com/doc/refman/8.4/en/server-system-variables.html#sysvar_wait_timeout)
- [HAProxy 동적 서버](https://www.haproxy.com/documentation/haproxy-runtime-api/reference/add-server/)

- [HAProxy HTTP health check](https://www.haproxy.com/documentation/haproxy-configuration-tutorials/reliability/health-checks/)
