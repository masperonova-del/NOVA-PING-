# NOVA PING measurement CSV normalizer

This standalone tool normalizes the existing measurement CSV exports without changing the Android application, VPN, HEV engine, or routing.

## Input compatibility

The normalizer accepts the original nine-column CSV schema and the extended schema with an optional trailing `tcp_attempt_count` column. When present, this field is preserved in the normalized phase output and reported as supporting evidence for TCP phase interpretation. Older exports remain valid; the field is left blank when it is absent.

`tcp_attempt_count` records the number of address attempts represented by the source `tcpAttempts` array. It is not inferred from timing values. In particular, equal values in `TCP_CONNECTED_ADDRESS` and `TCP_ADDRESS_ATTEMPTS_TOTAL` can be legitimate when only one address was attempted.

## Run

Requires Python 3.10+ and only the standard library:

```bash
python tools/normalize_measurements.py "NOVA-PING-mesures (4).csv" --output-dir normalized
```

## Outputs

- `normalized_phases.csv`: one row per ROUTE_PHASE record, with explicit `phase_name`, phase order, original timestamp and timestamp precision; optional `tcp_attempt_count` is preserved when supplied.
- `measurement_statistics.csv`: P50, P95, mean, sample standard deviation, IQR, min/max and descriptive successive-duration variation, grouped independently by dataset, destination and phase.
- `cycle_analysis.csv`: the same metrics grouped by cycle and phase. Different phases are never averaged together.
- `data_quality_report.txt`: row counts, timestamp precision, source-key collision groups, identical TCP phase pairs and available TCP attempt-count evidence.

Percentiles use linear interpolation (R-7). The successive-duration delta is explicitly **not** packet jitter. HTTPS durations are complete HTTPS transaction timings, not CODM match RTT. ROUTE_PHASE values are kept separate by phase. Identical TCP values are flagged, not removed. Missing failure values are not treated as proof of success. Timestamps with only second precision are preserved; milliseconds are never fabricated.

## Tests

```bash
python -m unittest discover -s tools -p 'test_*.py' -v
```
