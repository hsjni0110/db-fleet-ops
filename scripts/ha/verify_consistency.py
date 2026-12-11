"""재시도 전 유실과 재시도 후 업무 결과를 분리하는 오프라인 검증기."""
import argparse
from collections import Counter
import json
from pathlib import Path


def _verify(events, snapshot):
    if not events or events[0]['type'] != 'start' or events[-1]['type'] != 'end':
        raise ValueError('원장의 시작/종료 기록 없음')
    if snapshot['run_id'] != events[0]['run_id']:
        raise ValueError('실행 ID 불일치')
    if snapshot['quiesced'] is not True or snapshot['gtid_wait'] != 0 or not snapshot['required_gtid']:
        raise ValueError('쓰기 정지와 공통 GTID 적용 증거 없음')
    requests, results = {}, {}
    for event in events[1:-1]:
        attempt = event['attempt_id']
        if event['type'] == 'request':
            if attempt in requests or type(event['quantity']) is not int or event['quantity'] <= 0:
                raise ValueError('중복 시도 또는 잘못된 수량')
            if not event['request_id'] or not event['payload_hash']:
                raise ValueError('요청 식별자 없음')
            requests[attempt] = event
        elif event['type'] == 'result':
            if attempt not in requests or attempt in results or event['status'] not in ('ACK', 'UNKNOWN', 'REJECTED'):
                raise ValueError('잘못된 응답 순서/상태')
            results[attempt] = event['status']
        else:
            raise ValueError('알 수 없는 원장 항목')
    if not requests or set(requests) != set(results) or len(requests) != events[-1]['attempts']:
        raise ValueError('원장 시도/응답 누락')
    position = snapshot['ledger_position']
    if type(position) is not int or not 0 <= position <= len(events) - 2:
        raise ValueError('원장 경계 없음/범위 오류')
    prefix = events[1:1 + position]
    captured_requests = {e['attempt_id'] for e in prefix if e['type'] == 'request'}
    captured_results = {e['attempt_id'] for e in prefix if e['type'] == 'result'}
    if captured_requests != captured_results:
        raise ValueError('스냅샷 시점에 미완료 요청 존재')
    requests = {key: requests[key] for key in captured_requests}
    results = {key: results[key] for key in captured_results}
    ack, unknown, expected = set(), set(), {}
    for attempt, request in requests.items():
        status, rid = results[attempt], request['request_id']
        if status == 'REJECTED':
            continue
        value = (request['quantity'], request['payload_hash'])
        if rid in expected and expected[rid] != value:
            raise ValueError('확정되지 않은 요청 내용 충돌')
        expected[rid] = value
        (ack if status == 'ACK' else unknown).add(rid)
    rows, effects = snapshot['requests'], snapshot['effects']
    row_counts = Counter(row['request_id'] for row in rows)
    effect_counts = Counter(row['request_id'] for row in effects)
    actual = {row['request_id']: (row['quantity'], row['payload_hash']) for row in rows}
    effect_qty = Counter()
    for row in effects:
        if type(row['quantity']) is not int or row['quantity'] <= 0:
            raise ValueError('효과 증거의 수량 형식 오류')
        effect_qty[row['request_id']] += row['quantity']
    lost = sorted(ack - actual.keys())
    changed = sorted(rid for rid in expected.keys() & actual.keys() if expected[rid] != actual[rid])
    changed_results = sorted(row['request_id'] for row in rows
                             if row['result_json'] != {'quantity': row['quantity']})
    duplicates = sorted(rid for rid in row_counts.keys() | effect_counts.keys()
                        if row_counts[rid] > 1 or effect_counts[rid] > 1)
    violations = []
    if set(actual) != set(effect_qty):
        violations.append('REQUEST_EFFECT_MISMATCH')
    if any(qty != effect_qty[rid] for rid, (qty, _) in actual.items()):
        violations.append('EFFECT_QUANTITY_MISMATCH')
    if set(actual) - expected.keys():
        violations.append('UNACCOUNTED_REQUEST')
    if type(snapshot['stock']) is not int or type(snapshot['initial_stock']) is not int:
        raise ValueError('재고 증거 형식 오류')
    if snapshot['stock'] < 0 or snapshot['stock'] != snapshot['initial_stock'] - sum(effect_qty.values()):
        violations.append('STOCK_INVARIANT')
    unresolved = sorted(unknown - actual.keys() - ack)
    failed = bool(lost or changed or changed_results or duplicates or violations)
    return {'verdict': 'FAIL' if failed else ('INCONCLUSIVE' if unresolved else 'PASS'),
            'acknowledged_requests': len(ack), 'lost_request_ids': lost,
            'changed_request_ids': changed, 'changed_result_ids': changed_results, 'duplicate_effect_ids': duplicates,
            'business_violations': violations, 'unresolved_request_ids': unresolved,
            'resolved_unknown_ids': sorted(unknown & actual.keys()), 'evidence_errors': []}


def verify(events, before_retry, after_retry=None):
    try:
        result = _verify(events, before_retry)
    except (KeyError, TypeError, ValueError) as error:
        result = {'verdict': 'INCONCLUSIVE', 'evidence_errors': [str(error)]}
    if after_retry is not None:
        # 재시도 후 복구 성공으로 장애 직후 판정을 덮어쓰지 않는다.
        result['after_retry'] = verify(events, after_retry)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('ledger', type=Path)
    parser.add_argument('before', type=Path)
    parser.add_argument('--after', type=Path)
    args = parser.parse_args()
    try:
        events = [json.loads(line) for line in args.ledger.read_text().splitlines()]
        result = verify(events, json.loads(args.before.read_text()),
                        json.loads(args.after.read_text()) if args.after else None)
    except (OSError, ValueError) as error:
        result = {'verdict': 'INCONCLUSIVE', 'evidence_errors': [str(error)]}
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return {'PASS': 0, 'FAIL': 1, 'INCONCLUSIVE': 2}[result['verdict']]


if __name__ == '__main__':
    raise SystemExit(main())
