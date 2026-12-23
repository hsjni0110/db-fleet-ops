"""플랫폼 기본 기동이 쿠폰 실험 DB를 암묵적으로 생성하지 않는지 확인한다."""
import json
import os
import subprocess
import unittest


class ComposeTest(unittest.TestCase):
    def services(self, *options):
        environment = dict(os.environ, DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        result = subprocess.run(["docker", "compose", "--env-file", "/dev/null", *options,
                                 "config", "--services"], env=environment, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        return set(result.stdout.splitlines())

    def test_platform_starts_without_experiment_database(self):
        services = self.services()
        self.assertIn("db-fleet-agent", services)
        self.assertNotIn("target-mysql", services)

    def test_fixture_is_explicitly_available_in_the_same_compose_file(self):
        self.assertIn("target-mysql", self.services("--profile", "fixture"))

    def test_job_producer_and_worker_use_the_utc_clock(self):
        # 예약 시각이 한국 시각으로 기록되면 UTC Worker가 9시간 동안 작업을 기다린다.
        environment = dict(os.environ, DB_FLEETOPS_CREDENTIAL_ENCRYPTION_KEY="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        result = subprocess.run(
            ["docker", "compose", "--env-file", "/dev/null", "config", "--format", "json"],
            env=environment, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        services = json.loads(result.stdout)["services"]
        for name in ("db-fleetops-api", "db-fleetops-worker"):
            with self.subTest(service=name):
                self.assertEqual(services[name]["environment"]["TZ"], "UTC")
