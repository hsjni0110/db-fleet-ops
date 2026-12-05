"""Coupon fixtures shared by the MySQL PITR rehearsal and a local SQL preflight."""
import json
import sqlite3
import tempfile
from contextlib import closing
from pathlib import Path

SIZES = (10, 100_000, 1_000_000)
GRANT_A = "INSERT INTO grant_record VALUES (101, 1, 10001)"
GRANT_B = "INSERT INTO grant_record VALUES (102, 2, 10002)"
INCIDENT = "UPDATE grant_record SET recipient=90001 WHERE request_id=101"
FOCUS = "SELECT request_id, recipient FROM grant_record WHERE request_id IN (101,102) ORDER BY request_id"
MISMATCH = """SELECT COUNT(*) AS violation_count FROM grant_record g
              LEFT JOIN coupon c ON c.id=g.coupon_id WHERE c.id IS NULL OR g.recipient <> c.owner_id"""


def seed_sql(size):
    if size not in SIZES:
        raise ValueError("unsupported fixture size")
    places = len(str(size - 1))
    terms = [f"d{i}.n * {10 ** i}" for i in range(places)]
    sources = [f"digit d{i}" for i in range(places)]
    number = " + ".join(terms)
    return f"""
        CREATE TABLE coupon (id INT PRIMARY KEY, owner_id INT NOT NULL);
        CREATE TABLE grant_record (
            request_id INT PRIMARY KEY, coupon_id INT NOT NULL UNIQUE,
            recipient INT NOT NULL, FOREIGN KEY (coupon_id) REFERENCES coupon(id)
        );
        CREATE TABLE digit(n INT PRIMARY KEY);
        INSERT INTO digit VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
        INSERT INTO coupon SELECT n, 10000 + MOD(n-1, 10007) + 1
            FROM (SELECT 1 + {number} AS n FROM {' CROSS JOIN '.join(sources)}) seq;
        INSERT INTO grant_record SELECT 1000 + id, id, owner_id FROM coupon WHERE MOD(id,10)=0;
        DROP TABLE digit;
    """


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def preflight(size, directory):
    with closing(sqlite3.connect(directory / "current.db")) as current, \
         closing(sqlite3.connect(directory / "before.db")) as before:
        current.create_function("MOD", 2, lambda a, b: a % b)
        current.execute("PRAGMA foreign_keys=ON")
        current.executescript(seed_sql(size))
        issued = current.execute("SELECT COUNT(*) FROM coupon").fetchone()[0]
        require(issued == size, "issued count mismatch")
        receipts = {}
        with current:
            current.execute(GRANT_A)
        receipts[101] = 10001
        current.backup(before)
        with current:
            current.execute(INCIDENT)
        with current:
            current.execute(GRANT_B)
        receipts[102] = 10002
        damaged = dict(current.execute(FOCUS))
        snapshot = dict(before.execute(FOCUS))
        require(damaged == {101: 90001, 102: 10002}, "incident not reproduced")
        require(snapshot == {101: 10001}, "unexpected snapshot")
        count = current.execute("SELECT COUNT(*) FROM grant_record").fetchone()[0]
        require(count == size // 10 + 2, "unexpected grant count")
        require(current.execute(MISMATCH).fetchone()[0] == 1, "incorrect mismatch count")
        with current:
            for request, recipient in damaged.items():
                if recipient == receipts[request]:
                    continue
                require(snapshot.get(request) == receipts[request], "conflicting evidence")
                changed = current.execute("""UPDATE grant_record SET recipient=?
                    WHERE request_id=? AND recipient=?""", (snapshot[request], request, recipient))
                require(changed.rowcount == 1, "concurrent change")
        final = dict(current.execute(FOCUS))
        mismatches_after = current.execute(MISMATCH).fetchone()[0]
        require(final == receipts and mismatches_after == 0,
                "reconciliation failed")
        return dict(issued=issued, grants=count, acknowledged=receipts, incident=damaged,
                    before_incident=snapshot, corrected=final, mismatches_after=mismatches_after)


if __name__ == "__main__":
    results = []
    for size in SIZES:
        with tempfile.TemporaryDirectory() as temp:
            results.append(preflight(size, Path(temp)))
    print(json.dumps(dict(engine="SQLite " + sqlite3.sqlite_version, runs=results), indent=2))
