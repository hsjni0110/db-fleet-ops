#!/usr/bin/env python3
"""Read-only evidence export for a deployed recovery. No source or candidate mutations."""
import argparse
import json
from datetime import datetime, timezone
import urllib.request
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument('--api', required=True)
parser.add_argument('--database', required=True, type=int)
parser.add_argument('--run', required=True, type=int)
parser.add_argument('--output', required=True, type=Path)
args = parser.parse_args()
base = args.api.rstrip('/')

def get(path):
    with urllib.request.urlopen(base + path, timeout=30) as response:
        return json.load(response)

run = get(f'/api/v1/database-instances/{args.database}/recoveries/{args.run}')
plan = json.loads(run['planJson'])
evidence = {
    'capturedAt': datetime.now(timezone.utc).isoformat(),
    'registeredRules': get(f'/api/v1/database-instances/{args.database}/recovery-rules'),
    'backupVerification': get(f'/api/v1/jobs/{plan["backupSource"]["jobId"]}/restore-verification'),
    'database': get(f'/api/v1/database-instances/{args.database}'),
    'run': run,
    'job': get(f'/api/v1/jobs/{run["jobId"]}'),
    'backupJob': get(f'/api/v1/jobs/{plan["backupSource"]["jobId"]}'),
    'replayedTransactions': len(plan['ranges']),
}
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(evidence, ensure_ascii=False, indent=2))
print(f'Recovery {run["id"]}: {run["status"]}; replayed transactions: {len(plan["ranges"])}')
