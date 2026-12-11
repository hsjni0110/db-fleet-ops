"""독립 원장과 실제 업무 결과가 다르면 반드시 검출한다."""
import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_consistency import verify


def evidence():
    events = [
        {'type': 'start', 'run_id': 'run-1'},
        {'type': 'request', 'attempt_id': 'a', 'request_id': 'order-1', 'quantity': 2, 'payload_hash': 'h1'},
        {'type': 'result', 'attempt_id': 'a', 'status': 'ACK'},
        {'type': 'end', 'attempts': 1},
    ]
    snapshot = {'run_id': 'run-1', 'quiesced': True, 'required_gtid': 'uuid:1-8', 'gtid_wait': 0,
                'initial_stock': 10, 'stock': 8, 'ledger_position': 2,
                'requests': [{'request_id': 'order-1', 'quantity': 2, 'payload_hash': 'h1', 'result_json': {'quantity': 2}}],
                'effects': [{'request_id': 'order-1', 'quantity': 2}]}
    return events, snapshot


class ConsistencyTest(unittest.TestCase):
    def test_normal_evidence_passes(self):
        self.assertEqual('PASS', verify(*evidence())['verdict'])

    def test_missing_ack_remains_lost_even_when_retry_recreates_it(self):
        events, after = evidence()
        before = copy.deepcopy(after)
        before.update(requests=[], effects=[], stock=10)
        result = verify(events, before, after)
        self.assertEqual('FAIL', result['verdict'])
        self.assertEqual(['order-1'], result['lost_request_ids'])
        self.assertEqual([], result['after_retry']['lost_request_ids'])

    def test_duplicate_effect_and_changed_value_fail(self):
        for mutation in ['duplicate', 'value', 'stock', 'orphan', 'missing_effect']:
            with self.subTest(mutation=mutation):
                events, snapshot = evidence()
                if mutation == 'duplicate': snapshot['effects'].append(snapshot['effects'][0].copy())
                if mutation == 'value': snapshot['requests'][0]['quantity'] = 3
                if mutation == 'stock': snapshot['stock'] = -1
                if mutation == 'orphan': snapshot['effects'].append({'request_id': 'other', 'quantity': 1})
                if mutation == 'missing_effect': snapshot['effects'] = []
                self.assertEqual('FAIL', verify(events, snapshot)['verdict'])

    def test_unknown_is_resolved_by_data_not_counted_as_ack_loss(self):
        events, snapshot = evidence()
        events[2]['status'] = 'UNKNOWN'
        self.assertEqual('PASS', verify(events, snapshot)['verdict'])
        snapshot.update(requests=[], effects=[], stock=10)
        result = verify(events, snapshot)
        self.assertEqual('INCONCLUSIVE', result['verdict'])
        self.assertEqual([], result['lost_request_ids'])
        self.assertEqual(['order-1'], result['unresolved_request_ids'])

    def test_incomplete_or_mismatched_evidence_never_passes(self):
        for mutation in ['no_end', 'missing_result', 'count', 'run', 'wait', 'not_quiesced', 'negative', 'unknown_status', 'missing_boundary', 'partial_boundary', 'invalid_boundary']:
            with self.subTest(mutation=mutation):
                events, snapshot = evidence()
                if mutation == 'no_end': events.pop()
                if mutation == 'missing_result': events.pop(2)
                if mutation == 'count': events[-1]['attempts'] = 2
                if mutation == 'run': snapshot['run_id'] = 'other'
                if mutation == 'wait': snapshot['gtid_wait'] = 1
                if mutation == 'not_quiesced': snapshot['quiesced'] = False
                if mutation == 'missing_boundary': del snapshot['ledger_position']
                if mutation == 'partial_boundary': snapshot['ledger_position'] = 1
                if mutation == 'invalid_boundary': snapshot['ledger_position'] = 999
                if mutation == 'negative': events[1]['quantity'] = -2
                if mutation == 'unknown_status': events[2]['status'] = 'SUCCESSISH'
                self.assertEqual('INCONCLUSIVE', verify(events, snapshot)['verdict'])

    def test_retry_and_payload_conflict_do_not_change_original_ack(self):
        events, snapshot = evidence()
        events[-1:-1] = [
            {'type': 'request', 'attempt_id': 'b', 'request_id': 'order-1', 'quantity': 2, 'payload_hash': 'h1'},
            {'type': 'result', 'attempt_id': 'b', 'status': 'ACK'},
            {'type': 'request', 'attempt_id': 'c', 'request_id': 'order-1', 'quantity': 9, 'payload_hash': 'h2'},
            {'type': 'result', 'attempt_id': 'c', 'status': 'REJECTED'},
        ]
        events[-1]['attempts'] = 3
        snapshot['ledger_position'] = 6
        result = verify(events, snapshot)
        self.assertEqual('PASS', result['verdict'])
        self.assertEqual(1, result['acknowledged_requests'])

    def test_retry_ack_does_not_turn_earlier_unknown_into_ack_loss(self):
        events, after = evidence()
        events[2]['status'] = 'UNKNOWN'
        events[-1:-1] = [dict(events[1], attempt_id='retry'),
                         {'type': 'result', 'attempt_id': 'retry', 'status': 'ACK'}]
        events[-1]['attempts'] = 2
        before = dict(after, requests=[], effects=[], stock=10, ledger_position=2)
        after['ledger_position'] = 4
        result = verify(events, before, after)
        self.assertEqual('INCONCLUSIVE', result['verdict'])
        self.assertEqual([], result['lost_request_ids'])
        self.assertEqual('PASS', result['after_retry']['verdict'])

    def test_stored_result_corruption_fails_and_missing_result_is_inconclusive(self):
        events, snapshot = evidence()
        snapshot['requests'][0]['result_json'] = {'quantity': 999}
        self.assertEqual('FAIL', verify(events, snapshot)['verdict'])
        del snapshot['requests'][0]['result_json']
        self.assertEqual('INCONCLUSIVE', verify(events, snapshot)['verdict'])

    def test_empty_and_malformed_evidence_is_inconclusive(self):
        self.assertEqual('INCONCLUSIVE', verify([], {})['verdict'])
        self.assertEqual('INCONCLUSIVE', verify([None], {})['verdict'])

class ReadMeasurementTest(unittest.TestCase):
    def test_offered_load_keeps_drops_and_measures_end_to_end_latency(self):
        from workload import summarize_reads
        samples = [{'status': 'OK', 'latency_ms': i, 'query_ms': i / 2} for i in range(1, 21)]
        samples += [{'status': 'DROPPED'}] * 9 + [{'status': 'ERROR'}]
        result = summarize_reads(samples, 2)
        self.assertEqual(30, result['offered'])
        self.assertEqual(20, result['completed'])
        self.assertEqual(9, result['dropped'])
        self.assertEqual(1, result['errors'])
        self.assertEqual(19, result['p95_ms'])
        self.assertEqual(10, result['completed_rps'])

    def test_no_success_has_no_fabricated_zero_latency(self):
        from workload import summarize_reads
        result = summarize_reads([{'status': 'ERROR'}], 1)
        self.assertIsNone(result['p95_ms'])


if __name__ == '__main__':
    unittest.main()
