"""실제 MySQL 복제·원자성·응답 유실을 검증하며 환경 부재를 건너뛰지 않는다."""
import concurrent.futures
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import lab
from workload import Ledger, purchase, snapshot
from verify_consistency import verify


class LabIntegrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        lab.require_ready()

    def setUp(self):
        self.run_id, self.directory = lab.new_run('acceptance')
        lab.reset(self.run_id)
        lab.save(self.directory / 'manifest.json', dict(lab.manifest(self.run_id), test=self._testMethodName))
        self.ledger = Ledger(self.directory / 'workload.jsonl', self.run_id)

    def tearDown(self):
        self.ledger.close()
        data = snapshot('primary', self.run_id, self.ledger)
        lab.save(self.directory / 'primary-final.json', data)
        lab.save(self.directory / 'primary-final-result.json', verify(self.ledger.events(), data))

    def test_two_replicas_have_distinct_identity_and_catch_up(self):
        with lab.connect('primary', 'writer') as conn:
            purchase(conn, self.ledger, 'one', 2)
        self.ledger.close()
        topology = lab.inspect_topology()
        self.assertEqual(3, len({row['uuid'] for row in topology.values()}))
        for service in ('replica-a', 'replica-b'):
            data = snapshot(service, self.run_id, self.ledger)
            self.assertEqual('PASS', verify(self.ledger.events(), data)['verdict'])
        with lab.connect('replica-a', 'reader') as conn:
            with self.assertRaises(lab.pymysql.MySQLError):
                conn.cursor().execute('UPDATE inventory SET stock=0')

    def test_concurrent_retry_commits_once_and_changed_payload_is_rejected(self):
        def request():
            with lab.connect('primary', 'writer') as conn:
                return purchase(conn, self.ledger, 'same', 2)
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(lambda _: request(), range(8)))
        self.assertEqual(['ACK'] * 8, results)
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('REJECTED', purchase(conn, self.ledger, 'same', 3))
        self.ledger.close()
        data = snapshot('replica-a', self.run_id, self.ledger)
        self.assertEqual(1, len(data['effects']))
        self.assertEqual(9998, data['stock'])
        self.assertEqual('PASS', verify(self.ledger.events(), data)['verdict'])

    def test_commit_reply_is_dropped_then_retry_reuses_result(self):
        with lab.connect('primary', 'writer') as conn:
            status = purchase(conn, self.ledger, 'unknown', 2, commit=lab.commit_without_reply)
        self.assertEqual('UNKNOWN', status)
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('ACK', purchase(conn, self.ledger, 'unknown', 2))
        self.ledger.close()
        data = snapshot('replica-b', self.run_id, self.ledger)
        self.assertEqual(1, len(data['effects']))
        self.assertEqual('PASS', verify(self.ledger.events(), data)['verdict'])

    def test_snapshot_records_real_write_fence_and_restores_primary(self):
        with lab.connect('primary', 'writer') as conn:
            purchase(conn, self.ledger, 'fence', 1)
        data = snapshot('replica-a', self.run_id, self.ledger)
        self.assertEqual(1, data['primary_super_read_only_at_capture'])
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('ACK', purchase(conn, self.ledger, 'after-fence', 1))

    def test_request_ids_are_case_and_accent_sensitive(self):
        with lab.connect('primary', 'writer') as conn:
            for rid in ('Order-1', 'order-1', 'order-1 ', 'cafe', 'café'):
                self.assertEqual('ACK', purchase(conn, self.ledger, rid, 1))
        self.ledger.close()
        data = snapshot('primary', self.run_id, self.ledger)
        self.assertEqual(5, len(data['effects']))
        self.assertEqual('PASS', verify(self.ledger.events(), data)['verdict'])

    def test_unknown_before_retry_is_not_counted_as_acknowledged_loss(self):
        def disconnect_before_commit(conn):
            raise lab.pymysql.OperationalError(2013, 'COMMIT 전 연결 오류 대조군')
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('UNKNOWN', purchase(conn, self.ledger, 'retry-later', 1, disconnect_before_commit))
        before = snapshot('replica-a', self.run_id, self.ledger)
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('ACK', purchase(conn, self.ledger, 'retry-later', 1))
        self.ledger.close()
        after = snapshot('replica-a', self.run_id, self.ledger)
        result = verify(self.ledger.events(), before, after)
        lab.save(self.directory / 'before-retry.json', before)
        lab.save(self.directory / 'after-retry.json', after)
        lab.save(self.directory / 'unknown-retry-result.json', result)
        self.assertEqual('INCONCLUSIVE', result['verdict'])
        self.assertEqual([], result['lost_request_ids'])
        self.assertEqual('PASS', result['after_retry']['verdict'])

    def test_result_json_corruption_is_detected(self):
        with lab.connect('primary', 'writer') as conn:
            purchase(conn, self.ledger, 'bad-result', 1)
        with lab.connect('primary') as conn:
            lab.sql(conn, "UPDATE processed_requests SET result_json=JSON_OBJECT('quantity',999) WHERE request_id='bad-result'")
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('UNKNOWN', purchase(conn, self.ledger, 'bad-result', 1))
        self.ledger.close()
        data = snapshot('replica-a', self.run_id, self.ledger)
        self.assertEqual('FAIL', verify(self.ledger.events(), data)['verdict'])

    def test_insufficient_stock_does_not_leave_request_or_effect(self):
        with lab.connect('primary', 'writer') as conn:
            self.assertEqual('REJECTED', purchase(conn, self.ledger, 'too-many', 10001))
            self.assertEqual('ACK', purchase(conn, self.ledger, 'good', 1))
        self.ledger.close()
        data = snapshot('primary', self.run_id, self.ledger)
        self.assertEqual(['good'], [row['request_id'] for row in data['requests']])
        self.assertEqual('PASS', verify(self.ledger.events(), data)['verdict'])

    def test_frozen_snapshot_retains_loss_after_data_is_recreated(self):
        with lab.connect('primary', 'writer') as conn:
            purchase(conn, self.ledger, 'lost', 2)
        self.ledger.close()
        healthy = snapshot('replica-a', self.run_id, self.ledger)
        try:
            lab.poison_replica('replica-a', 'lost')
            before = snapshot('replica-a', self.run_id, self.ledger, frozen_gtid=healthy['required_gtid'])
            lab.restore_poisoned_replica('replica-a', healthy)
            after = snapshot('replica-a', self.run_id, self.ledger, frozen_gtid=healthy['required_gtid'])
            result = verify(self.ledger.events(), before, after)
            lab.save(self.directory / 'before-retry.json', before)
            lab.save(self.directory / 'after-retry.json', after)
            lab.save(self.directory / 'consistency-result.json', result)
            self.assertEqual('FAIL', result['verdict'])
            self.assertEqual(['lost'], result['lost_request_ids'])
            self.assertEqual('PASS', result['after_retry']['verdict'])
        finally:
            lab.restore_poisoned_replica('replica-a', healthy)
            lab.resume_replica('replica-a')



if __name__ == '__main__':
    unittest.main()
