"""외부에서 삭제된 로컬 자원의 잔여 예약을 점검한다. 실제 Docker 자원은 삭제하지 않는다."""
import argparse
import json
import subprocess
import uuid


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', required=True)
    parser.add_argument('--target', required=True)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    host, target = str(uuid.UUID(args.host)), str(uuid.UUID(args.target))

    def sql(statement):
        return subprocess.check_output([
            'docker', 'exec', '-i', 'db-fleetops-metadata-mysql', 'sh', '-c',
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B db_fleetops',
        ], input=statement, text=True).strip()

    # 다른 Docker 데몬의 빈 목록을 삭제 증거로 사용하지 않는다.
    if sql(f"SELECT daemon_identity FROM managed_host WHERE id='{host}'") != docker('info', '--format', '{{.ID}}'):
        raise SystemExit('등록 호스트와 현재 Docker 데몬이 다릅니다.')
    references = sum(int(sql(f"SELECT COUNT(*) FROM {table} WHERE id='{target}'"))
                     for table in ['instance_deployment', 'replica_deployment'])
    references += int(sql(f"SELECT COUNT(*) FROM database_cluster WHERE primary_instance_id='{target}'"))
    references += int(sql(f"SELECT COUNT(*) FROM managed_database WHERE instance_id='{target}' AND status='ACTIVE'"))
    references += int(sql(f"SELECT COUNT(*) FROM database_instance WHERE id='{target}' AND (purpose<>'RECOVERY' OR ownership<>'FLEETOPS_MANAGED')"))
    runtime = sql(f"SELECT runtime_ref FROM database_instance WHERE id='{target}'")
    if references:
        raise SystemExit('등록된 인스턴스입니다. 플랫폼의 제거 절차를 사용하세요.')
    for container_id in docker('ps', '-aq').splitlines():
        container = json.loads(docker('inspect', container_id))[0]
        labels = container.get('Config', {}).get('Labels') or {}
        if target in container['Name'] or target in labels.values() or (runtime and container['Id'] == runtime):
            raise SystemExit('대상 컨테이너가 존재하므로 예약을 반환하지 않습니다.')
    volume_present = int(sql(f"SELECT COUNT(*) FROM managed_volume WHERE instance_id='{target}'")) > 0
    for name in docker('volume', 'ls', '-q').splitlines():
        volume = json.loads(docker('volume', 'inspect', name))[0]
        volume_present |= target in name or target in (volume.get('Labels') or {}).values()
    condition = f"host_id='{host}' AND target_id='{target}' AND retained=1 AND uncertain=0"
    rows = sql(f"SELECT command_id,cpu,memory_bytes,storage_bytes FROM operation_reservation WHERE {condition}")
    print(json.dumps({'host': host, 'target': target, 'reservations': rows.splitlines(),
                      'action': 'RELEASE_COMPUTE' if volume_present else 'RELEASE_ALL'}, ensure_ascii=False))
    if not args.apply or not rows:
        return
    running = set(docker('ps', '--format', '{{.Names}}').splitlines())
    if running.intersection({'db-fleetops-api', 'db-fleetops-worker'}):
        raise SystemExit('적용 전 API·Worker를 정지하세요.')
    if int(sql("SELECT COUNT(*) FROM operation_job WHERE status IN ('QUEUED','RUNNING')")):
        raise SystemExit('진행 중인 작업이 있어 반환하지 않습니다.')
    if volume_present:
        sql(f"UPDATE operation_reservation SET cpu=0,memory_bytes=0 WHERE {condition}")
    else:
        sql(f"DELETE FROM operation_reservation WHERE {condition}")
    print('확인된 잔여 예약 반환 완료')


if __name__ == '__main__':
    main()
