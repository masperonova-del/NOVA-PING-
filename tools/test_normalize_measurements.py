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
                "dataset,timestamp,destination,cycle,attempt,phase,elapsed_ms,http_status,failure\n"
                "HTTPS,2026-12-28 10:00:00,Google Connectivity,1,1,HTTPS,100,204,\n",
                encoding="utf-8",
            )
            rows = load_rows(path)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["dataset"], "HTTPS")
        self.assertEqual(rows[0]["tcp_attempt_count"], "")

    def test_tcp_identical_pair_audit_ignores_absent_or_ambiguous_phases(self):
        # Missing phases must not compare as equal None values; duplicate rows
        # must not be silently collapsed by a dictionary comprehension.
        phases = [
            {"destination": "Google", "cycle": 1, "phase_name": "DNS", "elapsed_ms": "8"},
            {"destination": "Google", "cycle": 2, "phase_name": "TCP_CONNECTED_ADDRESS", "elapsed_ms": "12"},
            {"destination": "Google", "cycle": 2, "phase_name": "TCP_ADDRESS_ATTEMPTS_TOTAL", "elapsed_ms": "12"},
            {"destination": "Google", "cycle": 3, "phase_name": "TCP_CONNECTED_ADDRESS", "elapsed_ms": "12"},
            {"destination": "Google", "cycle": 3, "phase_name": "TCP_CONNECTED_ADDRESS", "elapsed_ms": "12"},
            {"destination": "Google", "cycle": 3, "phase_name": "TCP_ADDRESS_ATTEMPTS_TOTAL", "elapsed_ms": "12"},
            {"destination": "Google", "cycle": 4, "phase_name": "TCP_CONNECTED_ADDRESS", "elapsed_ms": ""},
            {"destination": "Google", "cycle": 4, "phase_name": "TCP_ADDRESS_ATTEMPTS_TOTAL", "elapsed_ms": ""},
        ]
        by_phase_cycle = grouped(phases, ("destination", "cycle"))
        tcp_equal_groups = []
        for key, members in by_phase_cycle.items():
            tcp = {}
            for row in members:
                if row["elapsed_ms"] != "":
                    tcp.setdefault(row["phase_name"], []).append(row["elapsed_ms"])
            connected = tcp.get("TCP_CONNECTED_ADDRESS", [])
            attempts_total = tcp.get("TCP_ADDRESS_ATTEMPTS_TOTAL", [])
            if len(connected) == 1 and len(attempts_total) == 1 and connected[0] == attempts_total[0]:
                tcp_equal_groups.append((key, connected[0]))
        self.assertEqual(tcp_equal_groups, [(("Google", 2), "12")])

    def test_fractional_timestamp_must_have_millisecond_precision(self):
        with tempfile.TemporaryDirectory() as directory:
            path = self.write_csv(
                directory,
                "HTTPS,2026-12-28 10:00:00.123456,Google Connectivity,1,1,HTTPS,100,204,\n",
            )
            with self.assertRaisesRegex(ValueError, "timestamp"):
                load_rows(path)

    def test_non_finite_elapsed_values_are_rejected(self):
        for value in ("NaN", "Infinity", "-Infinity"):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as directory:
                path = self.write_csv(
                    directory,
                    f"HTTPS,2026-12-28 10:00:00,Google Connectivity,1,1,HTTPS,{value},204,\n",
                )
                with self.assertRaisesRegex(ValueError, "valeur numérique hors limites"):
                    load_rows(path)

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
