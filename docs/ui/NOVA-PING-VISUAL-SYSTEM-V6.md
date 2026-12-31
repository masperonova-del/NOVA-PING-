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


## Phase 1 audit findings — V5 source inspection

Inspected the V5 pull-request diff and the current `MainActivity.kt` / `NovaVisualTokens.kt` source on `feat/nova-ping-visual-system-v5`.

### Confirmed structure

- The four destination pages are assembled from existing section views.
- Existing views and listeners are moved into page containers rather than recreated.
- The brand header and four destination tabs remain outside the scrolling page content.
- The page content is hosted by a single vertical `ScrollView`.
- Shared visual helpers centralize metric tiles, action backgrounds, section headings, cards, and text labels.

### Concrete audit observations

1. The dashboard places three metric tiles in one horizontal row. Each tile has a 70dp minimum height; the title is constrained to one line. Verify actual truncation and readability on the TECNO CK6 before changing the layout.
2. The dashboard radar is explicitly described in the UI as Android connectivity-state visualization, not a ping or game-server measurement. Preserve this disclosure and its existing state source.
3. The shared card helper uses 17dp internal padding, 20dp corners, and 2dp elevation. These are consistent tokens; do not globally change them without checking the resulting compact-screen density.
4. The shared action backgrounds distinguish primary and secondary button surfaces, but many individual actions still use the secondary helper. V6 may improve hierarchy only where the action's existing role is unambiguous; do not change enabled state, click listeners, or action behavior.
5. The TUNNEL destination contains numerous diagnostics, observation controls, phase markers, and export actions. Improve scanability through presentation-only grouping and spacing; do not hide, remove, reorder in a way that changes lifecycle, or disable controls differently.
6. The JEUX destination includes route analysis and DIRECT/CANDIDATE comparison. Preserve the explanatory distinction between HTTPS measurements and in-game ping, plus all current gating and button behavior.

### V6 implementation proposal — pending visual/device confirmation

- Dashboard: inspect the three metric tiles at the target viewport; if labels or values are cramped, use a more readable responsive arrangement without changing their data sources.
- Dashboard: make the network state, transport/internet/metered indicators, and radar explanation easier to scan through typography and grouping only.
- Shared components: refine visual hierarchy between section headings, card titles, supporting explanations, and results; retain the existing palette and semantic status mapping.
- Actions: visually distinguish existing primary actions from secondary actions and disabled actions without changing any `isEnabled`, listener, or operation.
- JEUX/TUNNEL/DONNÉES: introduce clearer visual grouping for long content while preserving all controls and their existing order unless a separate review proves a pure layout move safe.

### Required evidence before implementation

- Capture or inspect V5 on the TECNO CK6 at the normal display size and identify actual clipping, crowding, or excessive scrolling.
- Map each proposed UI edit to exact view construction code and verify it has no effect on state, persistence, network execution, or action lifecycle.
- If no device evidence supports a proposed change, leave that area unchanged.

No application source code is changed by this audit update.
