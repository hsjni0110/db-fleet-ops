"""중지된 로컬 FleetOps의 이전 자동 확장 전용 컬럼을 제거한다. 운영 작업 이력은 보존한다."""
import argparse
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--container', default='db-fleetops-metadata-mysql')
    parser.add_argument('--database', default='db_fleetops')
    args = parser.parse_args()
    if not args.database.replace('_', '').isalnum():
        parser.error('올바른 메타데이터 DB 이름이 필요합니다.')

    def sql(statement):
        return subprocess.check_output([
            'docker', 'exec', '-i', args.container, 'sh', '-c',
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B "$1"',
            'mysql', args.database,
        ], input=statement, text=True).strip()

    running = set(subprocess.check_output(['docker', 'ps', '--format', '{{.Names}}'], text=True).splitlines())
    if running.intersection({'db-fleetops-api', 'db-fleetops-worker'}):
        raise SystemExit('API·Worker를 정지한 뒤 실행하세요.')

    columns = set(sql("SHOW COLUMNS FROM read_scaling_state").splitlines())
    columns = {line.split('\t')[0] for line in columns}
    obsolete = ['reporter_id', 'encrypted_token', 'capacity_per_replica',
                'target_p95_millis', 'before_completed_rate', 'before_p95']
    drops = [name for name in obsolete if name in columns]
    if not drops:
        print('이미 전환된 스키마입니다.')
        return
    if int(sql('SELECT COUNT(*) FROM read_scaling_state WHERE pending_job_id IS NOT NULL')):
        raise SystemExit('진행 중인 Replica 조정이 있습니다. 완료 후 전환하세요.')
    sql("UPDATE read_scaling_state SET enabled=0, sample_json=NULL, metric_end=NULL, "
        "condition_since=NULL, last_metric_end=NULL, sustained_action='HOLD', evaluate_effect_after=NULL")
    sql('ALTER TABLE read_scaling_state ' + ', '.join('DROP COLUMN '+name for name in drops))
    print('이전 보고 계약 컬럼 제거 완료. Agent 기반 정책은 화면에서 다시 설정하세요.')


if __name__ == '__main__':
    main()
