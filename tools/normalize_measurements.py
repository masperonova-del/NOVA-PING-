#!/usr/bin/env python3
"""Normalize NOVA PING measurement exports without inventing timing data.

Usage:
  python tools/normalize_measurements.py input.csv --output-dir normalized

Only Python's standard library is required. Percentiles use linear interpolation
(R-7). HTTPS transaction durations and ROUTE_PHASE durations are never merged
into a single latency or jitter metric.
"""
from __future__ import annotations

import argparse
import csv
import math
import re
import statistics
import sys
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path
from typing import Iterable

REQUIRED = {
    "dataset", "timestamp", "destination", "cycle", "attempt",
    "phase", "elapsed_ms", "http_status", "failure",
}
PHASE_ORDER = {
    "DNS": 1,
    "TCP_CONNECTED_ADDRESS": 2,
    "TCP_ADDRESS_ATTEMPTS_TOTAL": 3,
    "TLS": 4,
    "HTTP_STATUS_LINE": 5,
}
OUTPUT_FIELDS = [
    "row_id", "dataset", "timestamp_raw", "timestamp_precision",
    "destination", "cycle", "source_attempt", "phase_name",
    "phase_sequence", "elapsed_ms", "http_status", "failure", "tcp_attempt_count",
]


def parse_timestamp_precision(value: str) -> str:
    value = value.strip()
    if not value:
        return "MISSING"
    # The export contract supports whole seconds or exactly three fractional
    # digits. Do not label microsecond/partial fractions as milliseconds.
    formats = (
        (r"\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}", "%Y-%m-%d %H:%M:%S.%f", "MILLISECOND"),
        (r"\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}", "%Y-%m-%d %H:%M:%S", "SECOND"),
    )
    for pattern, timestamp_format, precision in formats:
        if re.fullmatch(pattern, value):
            try:
                datetime.strptime(value, timestamp_format)
                return precision
            except ValueError:
                return "INVALID"
    return "INVALID"


def percentile(values: list[float], p: float) -> float:
    """R-7 / linear-interpolated percentile."""
    ordered = sorted(values)
    if not ordered:
        return math.nan
    if len(ordered) == 1:
        return ordered[0]
    position = (len(ordered) - 1) * p
    lower = math.floor(position)
    upper = math.ceil(position)
    if lower == upper:
        return ordered[lower]
    fraction = position - lower
    return ordered[lower] + (ordered[upper] - ordered[lower]) * fraction


def metric_row(rows: list[dict], group_fields: dict) -> dict:
    values = [float(row["elapsed_ms"]) for row in rows if row["elapsed_ms"] != ""]
    statuses = [row["http_status"] for row in rows if row["http_status"] != ""]
    failures = sum(1 for row in rows if row["failure"] != "")
    result = {
        **group_fields,
        "n": len(values),
        "mean_ms": round(statistics.mean(values), 3) if values else "",
        "p50_ms": round(percentile(values, 0.50), 3) if values else "",
        "p95_ms": round(percentile(values, 0.95), 3) if values else "",
        "min_ms": min(values) if values else "",
        "max_ms": max(values) if values else "",
        "stdev_sample_ms": round(statistics.stdev(values), 3) if len(values) > 1 else "",
        "iqr_ms": round(percentile(values, 0.75) - percentile(values, 0.25), 3) if values else "",
        "mean_abs_successive_delta_ms": "",
        "http_status_counts": ";".join(f"{key}:{count}" for key, count in sorted(Counter(statuses).items())),
        "failure_count": failures,
    }
    # Sort by the source timestamp before comparing adjacent observations.
    # Stable tie-breakers preserve deterministic order when timestamps have second precision.
    ordered_rows = sorted(
        (row for row in rows if row["elapsed_ms"] != ""),
        key=lambda row: (
            row.get("timestamp_raw", row.get("timestamp", "")),
            int(row.get("cycle", 0) or 0),
            int(row.get("source_attempt", row.get("attempt", 0)) or 0),
            int(row.get("row_id", 0) or 0),
        ),
    )
    ordered_values = [float(row["elapsed_ms"]) for row in ordered_rows]
    # This is descriptive variation between recorded durations, not packet jitter.
    if len(ordered_values) > 1:
        result["mean_abs_successive_delta_ms"] = round(
            statistics.mean(abs(b - a) for a, b in zip(ordered_values, ordered_values[1:])), 3
        )
    return result


def write_csv(path: Path, rows: list[dict], fields: list[str]) -> None:
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def load_rows(source: Path) -> list[dict]:
    with source.open("r", newline="", encoding="utf-8-sig") as handle:
        reader = csv.DictReader(handle)
        headers = set(reader.fieldnames or [])
        missing = REQUIRED - headers
        if missing:
            raise ValueError("Colonnes manquantes : " + ", ".join(sorted(missing)))
        rows = []
        for line_number, raw in enumerate(reader, start=2):
            dataset = (raw.get("dataset") or "").strip().upper()
            if dataset not in {"HTTPS", "ROUTE_PHASE"}:
                raise ValueError(f"Ligne {line_number} : dataset inconnu {dataset!r}")
            try:
                cycle = int(raw["cycle"])
                attempt = int(raw["attempt"])
                elapsed = float(raw["elapsed_ms"]) if raw["elapsed_ms"].strip() else ""
            except (TypeError, ValueError) as exc:
                raise ValueError(f"Ligne {line_number} : cycle/attempt/elapsed_ms invalide") from exc
            if cycle < 1 or attempt < 1 or (elapsed != "" and (not math.isfinite(elapsed) or elapsed < 0)):
                raise ValueError(f"Ligne {line_number} : valeur numérique hors limites")
            phase = (raw.get("phase") or "").strip()
            if dataset == "HTTPS" and phase != "HTTPS":
                raise ValueError(f"Ligne {line_number} : phase HTTPS inattendue {phase!r}")
            if dataset == "ROUTE_PHASE" and not phase:
                raise ValueError(f"Ligne {line_number} : phase ROUTE_PHASE vide")
            timestamp = (raw.get("timestamp") or "").strip()
            precision = parse_timestamp_precision(timestamp)
            if precision in {"MISSING", "INVALID"}:
                raise ValueError(f"Ligne {line_number} : timestamp absent ou invalide")
            rows.append({
                "row_id": len(rows) + 1,
                "dataset": dataset,
                "timestamp_raw": timestamp,
                "timestamp_precision": precision,
                "destination": (raw.get("destination") or "").strip(),
                "cycle": cycle,
                "source_attempt": attempt,
                "phase_name": phase,
                "phase_sequence": PHASE_ORDER.get(phase, ""),
                "elapsed_ms": elapsed,
                "http_status": (raw.get("http_status") or "").strip(),
                "failure": (raw.get("failure") or "").strip(),
                "tcp_attempt_count": (raw.get("tcp_attempt_count") or "").strip(),
            })
    return rows


def grouped(rows: Iterable[dict], keys: tuple[str, ...]):
    groups = defaultdict(list)
    for row in rows:
        groups[tuple(row[key] for key in keys)].append(row)
    return groups


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input_csv", type=Path)
    parser.add_argument("--output-dir", type=Path, default=Path("normalized"))
    args = parser.parse_args()

    try:
        rows = load_rows(args.input_csv)
    except (OSError, ValueError) as exc:
        print(f"ERREUR: {exc}", file=sys.stderr)
        return 2

    args.output_dir.mkdir(parents=True, exist_ok=True)
    phases = [row for row in rows if row["dataset"] == "ROUTE_PHASE"]
    write_csv(args.output_dir / "normalized_phases.csv", phases, OUTPUT_FIELDS)

    stat_fields = [
        "dataset", "destination", "phase_name", "n", "mean_ms", "p50_ms",
        "p95_ms", "min_ms", "max_ms", "stdev_sample_ms", "iqr_ms",
        "mean_abs_successive_delta_ms", "http_status_counts", "failure_count",
    ]
    stats = []
    for key, members in sorted(grouped(rows, ("dataset", "destination", "phase_name")).items()):
        stats.append(metric_row(members, dict(zip(("dataset", "destination", "phase_name"), key))))
    write_csv(args.output_dir / "measurement_statistics.csv", stats, stat_fields)

    cycle_fields = [
        "dataset", "destination", "cycle", "phase_name", "n", "mean_ms",
        "p50_ms", "p95_ms", "min_ms", "max_ms", "stdev_sample_ms", "iqr_ms",
        "mean_abs_successive_delta_ms", "http_status_counts", "failure_count",
    ]
    cycle_stats = []
    cycle_keys = ("dataset", "destination", "cycle", "phase_name")
    for key, members in sorted(grouped(rows, cycle_keys).items()):
        cycle_stats.append(metric_row(members, dict(zip(cycle_keys, key))))
    write_csv(args.output_dir / "cycle_analysis.csv", cycle_stats, cycle_fields)

    # Collision audit: the original source key is not unique for ROUTE_PHASE
    # because one source attempt contains multiple named phases.
    collision_key = ("dataset", "destination", "cycle", "source_attempt")
    collisions = grouped(rows, collision_key)
    collision_groups = [
        (key, members) for key, members in collisions.items() if len(members) > 1
    ]
    timestamp_counts = Counter(row["timestamp_precision"] for row in rows)
    tcp_attempt_counts = Counter(row["tcp_attempt_count"] for row in phases if row["tcp_attempt_count"])
    by_phase_cycle = grouped(phases, ("destination", "cycle"))
    tcp_equal_groups = []
    for key, members in by_phase_cycle.items():
        tcp = defaultdict(list)
        for row in members:
            if row["elapsed_ms"] != "":
                tcp[row["phase_name"]].append(row["elapsed_ms"])
        connected = tcp.get("TCP_CONNECTED_ADDRESS", [])
        attempts_total = tcp.get("TCP_ADDRESS_ATTEMPTS_TOTAL", [])
        # Compare only an unambiguous pair: exactly one recorded value per phase.
        if len(connected) == 1 and len(attempts_total) == 1 and connected[0] == attempts_total[0]:
            tcp_equal_groups.append((key, connected[0]))

    report = [
        f"input_rows={len(rows)}",
        f"https_rows={sum(row['dataset'] == 'HTTPS' for row in rows)}",
        f"route_phase_rows={len(phases)}",
        f"timestamp_millisecond_rows={timestamp_counts['MILLISECOND']}",
        f"timestamp_second_rows={timestamp_counts['SECOND']}",
        f"timestamp_invalid_rows={timestamp_counts['INVALID']}",
        f"blank_failure_rows={sum(not row['failure'] for row in rows)}",
        f"source_key_collision_groups={len(collision_groups)}",
        f"tcp_identical_pair_groups={len(tcp_equal_groups)}",
        f"tcp_attempt_count_rows={sum(tcp_attempt_counts.values())}",
        "tcp_attempt_count_distribution=" + ";".join(f"{key}:{count}" for key, count in sorted(tcp_attempt_counts.items())),
        "",
        "INTERPRETATION:",
        "- P50/P95 are calculated independently for each dataset/destination/phase.",
        "- HTTPS elapsed_ms is a complete HTTPS transaction duration, not game RTT.",
        "- ROUTE_PHASE elapsed_ms values are not combined across different phases.",
        "- mean_abs_successive_delta_ms describes adjacent recorded durations; it is not network packet jitter.",
        "- Identical TCP phase values are flagged, never deleted or silently deduplicated.",
        "- tcp_attempt_count is preserved when present; older exports without it remain valid.",
        "- Second-precision timestamps are preserved as supplied; no milliseconds are fabricated.",
        "- Blank failure values are reported, not assumed to prove success.",
        "",
        "TCP_IDENTICAL_PAIRS (destination,cycle,value_ms):",
    ]
    report.extend(f"{key[0]},{key[1]},{value}" for key, value in sorted(tcp_equal_groups))
    (args.output_dir / "data_quality_report.txt").write_text("\n".join(report) + "\n", encoding="utf-8")

    print(f"OK: {len(rows)} lignes traitées.")
    print(f"Sorties écrites dans : {args.output_dir}")
    print("Aucune donnée source supprimée ; aucun jitter de paquet n'est inféré.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
