# NOVA PING measurement CSV normalizer

This standalone tool normalizes the existing nine-column export without changing the Android application, VPN, HEV engine, or routing.

## Run

Requires Python 3.10+ and only the standard library:

```bash
python tools/normalize_measurements.py "NOVA-PING-mesures (4).csv" --output-dir normalized
```

## Outputs

- `normalized_phases.csv`: one row per ROUTE_PHASE record, with explicit `phase_name`, phase order, original timestamp and timestamp precision.
- `measurement_statistics.csv`: P50, P95, mean, sample standard deviation, IQR, min/max and descriptive successive-duration variation, grouped independently by dataset, destination and phase.
- `cycle_analysis.csv`: the same metrics grouped by cycle and phase. Different phases are never averaged together.
- `data_quality_report.txt`: row counts, timestamp precision, source-key collision groups and identical TCP phase pairs.

Percentiles use linear interpolation (R-7). The successive-duration delta is explicitly **not** packet jitter. HTTPS durations are complete HTTPS transaction timings, not CODM match RTT. ROUTE_PHASE values are kept separate by phase. Identical TCP values are flagged, not removed. Missing failure values are not treated as proof of success. Timestamps with only second precision are preserved; milliseconds are never fabricated.

## Tests

```bash
python -m unittest discover -s tools -p 'test_*.py' -v
```
