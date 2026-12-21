import sys
import unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from read_metrics import ReadMetrics


class ReadMetricsTest(unittest.TestCase):
    def test_request_boundary_keeps_inflight_and_counts_error_separately(self):
        metrics = ReadMetrics()
        first = metrics.begin()
        second = metrics.begin()
        metrics.finish(first, False)
        report = metrics.snapshot()
        self.assertEqual((report['offered'], report['completed'], report['errors'], report['inFlight']), (2, 1, 1, 1))
        metrics.finish(second, True)
        next_report = metrics.snapshot()
        self.assertEqual((next_report['offered'], next_report['completed'], next_report['errors'], next_report['inFlight']), (0, 1, 0, 0))
        self.assertEqual(report['end'], next_report['start'])
        self.assertIsNotNone(next_report['p95Millis'])

    def test_empty_window_is_reported_instead_of_replaying_old_load(self):
        metrics = ReadMetrics()
        report = metrics.snapshot()
        self.assertEqual(report['offered'], 0)
        self.assertIsNone(report['p95Millis'])

class WorkloadInstrumentationTest(unittest.TestCase):
    def test_reads_are_measured_at_execution_boundary(self):
        from unittest.mock import patch, MagicMock
        from workload import read_load
        metrics = ReadMetrics()
        with patch('workload.lab.connect', return_value=MagicMock()), patch('workload.lab.sql', return_value=[]):
            result = read_load('replica', 5, 1, metrics=metrics)
        report = metrics.snapshot()
        self.assertEqual(report['offered'], 5)
        self.assertEqual(report['completed'], 5)
        self.assertEqual(report['inFlight'], 0)
        self.assertEqual(report['errors'], result['errors'] + result['dropped'])

if __name__ == '__main__':
    unittest.main()
