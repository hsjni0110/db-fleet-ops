import unittest
import subprocess
import sys
from pathlib import Path

from run_acceptance import verify, collect
from unittest.mock import patch
import io
import json


class EvidenceTest(unittest.TestCase):
    def proof(self, mode="HA"):
        return {"runId": "test", "mode": mode, "databaseId": 7,
                "cutoff": "2026-12-21T01:00:00Z", "before": [[1, 700]],
                "after": [[1, 700]], "acknowledged": [[1, 700]],
                "quiesced": True, "sourceUuid": "old", "targetUuid": "new"}

    def test_acknowledged_row_loss_fails_even_if_report_claims_success(self):
        proof = self.proof()
        proof.update(after=[], status="PASS")
        self.assertEqual(verify(proof)["status"], "FAIL")

    def test_pitr_uses_approved_rows_instead_of_later_acknowledgements(self):
        proof = self.proof("PITR")
        proof["acknowledged"] = [[1, 700], [2, 900]]
        self.assertEqual(verify(proof)["status"], "PASS")
        proof["after"].append([2, 900])
        self.assertEqual(verify(proof)["status"], "FAIL")

    def test_missing_cutoff_or_snapshot_never_passes(self):
        for field in ("cutoff", "after", "before", "sourceUuid", "quiesced"):
            proof = self.proof()
            del proof[field]
            self.assertEqual(verify(proof)["status"], "INCONCLUSIVE")

    def test_duplicate_or_changed_business_effect_fails(self):
        for rows in ([[1, 700], [1, 700]], [[1, 701]]):
            proof = self.proof()
            proof["after"] = rows
            self.assertEqual(verify(proof)["status"], "FAIL")

    def test_safe_block_never_gets_service_recovery_credit(self):
        proof = {"runId": "test", "mode": "BLOCKED", "databaseId": 7,
                 "transition": {"state": "BLOCKED", "serviceRestored": False,
                                "serviceRestoredAt": None, "reason": "F 미확인"},
                 "beforePrimary": "a", "afterPrimary": "a"}
        result = verify(proof)
        self.assertEqual(result["status"], "BLOCKED")
        self.assertFalse(result["serviceRestored"])
        proof["afterPrimary"] = "b"
        self.assertEqual(verify(proof)["status"], "FAIL")

    def test_ack_absent_from_pre_fault_snapshot_is_insufficient_evidence(self):
        proof = self.proof()
        proof["before"] = []
        self.assertEqual(verify(proof)["status"], "INCONCLUSIVE")

    def test_missing_evidence_file_uses_inconclusive_exit_code(self):
        process = subprocess.run([sys.executable, str(Path(__file__).with_name("run_acceptance.py")),
                                  "verify", "/nonexistent/fleetops-evidence.json"],
                                 text=True, capture_output=True)
        self.assertEqual(process.returncode, 2)
        self.assertIn("INCONCLUSIVE", process.stdout)

    def test_collect_pages_all_artifacts_and_excludes_secrets_and_other_assets(self):
        def response(url, timeout):
            if "/protection/artifacts" in url:
                start = 100 if "offset=100" in url else 0
                end = 101 if start else 100
                body = [{"id": n, "sourceUuid": "source", "password": "secret"}
                        for n in range(start, end)]
            elif "/api/v1/jobs" in url:
                body = [{"jobId": 1, "targetDatabaseId": 7, "parametersJson": "secret"},
                        {"jobId": 2, "targetDatabaseId": 8}]
            else:
                body = {"id": 7, "primaryDatabaseId": 7, "agentToken": "secret", "approvalToken": "secret"}
            return io.StringIO(json.dumps(body))
        with patch("urllib.request.urlopen", side_effect=response):
            captured = collect("http://localhost", 7, "cluster")
        self.assertEqual(len(captured["api"]["/api/databases/7/protection/artifacts"]), 101)
        self.assertEqual(captured["api"]["/api/v1/jobs"], [{"jobId": 1, "targetDatabaseId": 7}])
        self.assertNotIn("secret", json.dumps(captured))

    def test_invalid_cutoff_type_is_inconclusive_instead_of_crashing(self):
        proof = self.proof()
        proof["cutoff"] = 123
        self.assertEqual(verify(proof)["status"], "INCONCLUSIVE")

    def test_collect_rejects_cluster_from_another_logical_database(self):
        with patch("urllib.request.urlopen", side_effect=lambda *args, **kwargs: io.StringIO(
                "[]" if "/protection/artifacts" in args[0] or "/api/v1/jobs" in args[0]
                else '{"primaryDatabaseId":8}')):
            with self.assertRaisesRegex(ValueError, "논리 DB"):
                collect("http://localhost", 7, "other-cluster")

    def test_unidentified_primary_cannot_receive_safe_block_credit(self):
        proof = {"runId": "test", "databaseId": 7, "mode": "BLOCKED",
                 "beforePrimary": None, "afterPrimary": None,
                 "transition": {"state": "BLOCKED", "serviceRestored": False,
                                "serviceRestoredAt": None, "reason": "unknown"}}
        self.assertEqual(verify(proof)["status"], "INCONCLUSIVE")


if __name__ == "__main__":
    unittest.main()
