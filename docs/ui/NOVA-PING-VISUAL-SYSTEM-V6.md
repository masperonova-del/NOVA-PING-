# NOVA PING — Visual System V6

## Starting point
V6 is based on the physically validated V5 commit:
`af06198177fc8027d8498e1d1eb34269393150e4`.

## Phase 1 — audit and design specification
- Audit V5 screens and visual components before changing code.
- Identify concrete usability issues only; do not invent product metrics or network states.
- Define a coherent visual language for hierarchy, spacing, typography, status, cards, and touch feedback.
- Preserve compact-screen readability on the TECNO CK6.

## Strict scope
- Presentation and accessibility only, unless a separately reviewed proposal is approved.
- Preserve ACCUEIL, JEUX, TUNNEL, DONNÉES and all functional spaces.
- Preserve real app-state mapping and existing animation lifecycle.
- No changes to network probes, sockets, measurements, ping semantics, thresholds, Decision Engine, VPN/HEV, routing, persistence, history, exports, settings, or background monitoring.
- HTTPS checkpoints remain distinct from in-game ping.
- No fake network activity, pseudo-metrics, or simulated results.

## Validation gates
1. Audit V5 diff and current UI implementation.
2. Record V6 design specification before implementation.
3. Run CI and inspect the resulting APK.
4. Physical TECNO CK6 validation before any merge.

This is an audit/specification baseline, not authorization for broad UI changes. Keep the PR draft and unmerged until validation is complete. `main` remains untouched.
