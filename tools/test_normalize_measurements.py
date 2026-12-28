import csv
import tempfile
import unittest
from pathlib import Path

from normalize_measurements import load_rows, metric_row, grouped


HEADER = "dataset,timestamp,destination,cycle,attempt,phase,elapsed_ms,http_status,failure,tcp_attempt_count\n"


class NormalizeMeasurementsTests(unittest.TestCase):
    def write_csv(self, directory: str, body: str) -> Path:
        path = Path(directory) / "input.csv"
        path.write_text(HEADER + body, encoding="utf-8")
        return path

    def test_route_phases_keep_phase_identity_and_timestamp_precision(self):
        with tempfile.TemporaryDirectory() as directory:
            path = self.write_csv(
                directory,
                "ROUTE_PHASE,2026-12-28 14:36:38,Google Connectivity,1,1,DNS,8,,,\n"
                "ROUTE_PHASE,2026-12-28 14:36:38,Google Connectivity,1,1,TCP_CONNECTED_ADDRESS,128,,,2\n"
                "HTTPS,2026-12-28 14:36:38.271,Google Connectivity,1,1,HTTPS,781,204,,\n",
            )
            rows = load_rows(path)

        self.assertEqual(len(rows), 3)
        self.assertEqual(rows[0]["timestamp_precision"], "SECOND")
        self.assertEqual(rows[1]["phase_sequence"], 2)
        self.assertEqual(rows[1]["tcp_attempt_count"], "2")
        self.assertEqual(rows[2]["timestamp_precision"], "MILLISECOND")
        collisions = grouped(rows[:2], ("dataset", "destination", "cycle", "source_attempt"))
        self.assertEqual(len(collisions), 1)
        self.assertEqual(len(next(iter(collisions.values()))), 2)

    def test_statistics_are_calculated_on_one_phase_only(self):
        rows = [
            {"elapsed_ms": 10, "http_status": "", "failure": ""},
            {"elapsed_ms": 20, "http_status": "", "failure": ""},
            {"elapsed_ms": 30, "http_status": "", "failure": ""},
        ]
        result = metric_row(rows, {"dataset": "ROUTE_PHASE", "phase_name": "DNS"})
        self.assertEqual(result["n"], 3)
        self.assertEqual(result["p50_ms"], 20)
        self.assertEqual(result["p95_ms"], 29)
        self.assertEqual(result["mean_abs_successive_delta_ms"], 10)

    def test_successive_delta_uses_chronological_order_not_csv_row_order(self):
        rows = [
            {"elapsed_ms": 30, "http_status": "", "failure": "", "timestamp_raw": "2026-12-28 10:00:03", "cycle": 1, "source_attempt": 3},
            {"elapsed_ms": 10, "http_status": "", "failure": "", "timestamp_raw": "2026-12-28 10:00:01", "cycle": 1, "source_attempt": 1},
            {"elapsed_ms": 20, "http_status": "", "failure": "", "timestamp_raw": "2026-12-28 10:00:02", "cycle": 1, "source_attempt": 2},
        ]
        result = metric_row(rows, {"dataset": "ROUTE_PHASE", "phase_name": "DNS"})
        self.assertEqual(result["mean_abs_successive_delta_ms"], 10)

    def test_legacy_nine_column_csv_is_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "legacy.csv"
            path.write_text(
                "dataset,timestamp,destination,cycle,attempt,phase,elapsed_ms,http_status,failure\\n"
                "HTTPS,2026-12-28 10:00:00,Google Connectivity,1,1,HTTPS,100,204,\\n",
                encoding="utf-8",
            )
            rows = load_rows(path)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["dataset"], "HTTPS")
        self.assertEqual(rows[0]["tcp_attempt_count"], "")

    def test_invalid_timestamp_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = self.write_csv(
                directory,
                "HTTPS,not-a-time,Google Connectivity,1,1,HTTPS,100,204,\n",
            )
            with self.assertRaisesRegex(ValueError, "timestamp"):
                load_rows(path)


if __name__ == "__main__":
    unittest.main()
