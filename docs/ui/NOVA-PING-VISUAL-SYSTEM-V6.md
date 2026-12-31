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


## Phase 1 — deeper page-assembly audit

Inspected the exact V5 source ranges in `MainActivity.kt` (source blob `c32842be3d9b9c58e0eb5e9049e9b79007c9de30`).

### Confirmed destination mapping

- ACCUEIL: dashboard, Wi-Fi Lock, Mobile Data Lock, network stability monitoring.
- JEUX: Game Intelligence, destination comparison, Route Engine.
- TUNNEL: VPN application/game controls, endpoint observations and phase markers, internal VPN diagnostics, HEV engine status.
- DONNÉES: local history, measurement details/exports, roadmap and transparency notice.

The mapping is performed by classifying existing section-heading TextViews and moving the already-created child views into four page containers. Existing views and listeners are intentionally retained. Do not replace this with a page rebuild or recreate controls during navigation.

### Confirmed shell and navigation constraints

- Brand header and four destination tabs are outside the single page ScrollView.
- Page changes toggle existing page visibility, reset the scroll position, and invoke the existing reveal/pulse motion.
- The four tabs use equal weights and 48dp minimum/actual height; retain their order, labels, content descriptions, and touch area.
- Preserve the page scroll host and existing entrance/reveal animation lifecycle.

### Additional safe-review findings

- ACCUEIL has several dense explanatory paragraphs and action stacks in Wi-Fi Lock, Mobile Data Lock, and network monitoring. These are candidates for later visual grouping, but do not remove or collapse content without a full visibility/accessibility check.
- JEUX currently exposes explicit caveats that no match server is verified and that published connectivity ports do not prove a match-server IP. Keep these explanations visible and semantically unchanged.
- TUNNEL contains controls whose enabled state depends on live VPN/service state. Any styling must derive from the existing state and must not alter enablement, click listeners, request flow, or lifecycle.
- DONNÉES includes CSV/report export actions and detailed measurement dialogs. Preserve every action and its current ordering and target.
- The dashboard's three metric tiles remain the only identified narrow horizontal metric row. No responsive rearrangement is approved without device evidence.

### Implementation gate update

Source inspection now confirms the destination mapping and navigation constraints. It does not establish that any particular label clips or that any screen is visually crowded on the TECNO CK6. Therefore, V6 implementation remains limited to code-provable, presentation-only corrections; layout changes requiring viewport evidence remain deferred.

No application source code has been changed by this deeper audit.


## Phase 2 — JEUX and TUNNEL component audit

Inspected V5 `MainActivity.kt` source lines 640–1008. Findings below are source-verifiable; they do not claim that clipping or poor readability was observed on the physical device.

### JEUX — verified structure

1. Game Intelligence has a source-evidence explanation before the diagnostic controls.
2. The multi-destination HTTPS diagnostic includes a long methodological explanation and a primary action.
3. Route Engine includes a second methodology explanation, phase analysis action, results area, and a DIRECT/CANDIDATE comparison subsection.
4. Both `LANCER LE DIAGNOSTIC` and `CAPTURER DIRECT` currently use the primary action background within the same destination. This is a hierarchy consistency concern, not proof of a functional defect.
5. CANDIDATE is intentionally disabled until an external VPN is active. Its state and explanation must not be changed.
6. The copy explicitly distinguishes HTTPS response times from in-game ping and says the phase analysis does not trace intermediate routers or measure a match server.

**Safe V6 candidates**
- Use consistent sub-section heading treatment to distinguish diagnostic, phase analysis, and comparison blocks.
- Improve spacing between methodology copy, action, and result region without changing their order.
- Review primary/secondary visual hierarchy for the two primary-looking actions. Do not change button roles until the intended priority is confirmed.
- Preserve all caveats, result text, enablement rules, and click listeners verbatim.

### TUNNEL — verified structure

1. Game selection and Android VPN consent explanation appear first.
2. Optional endpoint observation is opt-in and off by default; it has a persistent preference, status text, result text, and refresh action.
3. GNI timeline and manual phase markers are separate subsections within the same consent card.
4. Four phase-marker buttons are laid out in two rows, two columns each, with fixed 44dp row height.
5. Automatic suggestion toggle and VPN start/stop control follow the phase markers.
6. Internal diagnostics, report refresh/export, and HEV engine status are separate cards/sections.
7. The HEV availability check is asynchronous and updates an existing status TextView on the UI thread. Do not replace that view or interfere with the executor/lifecycle checks.

**Safe V6 candidates**
- Strengthen visual separation of consent, optional observation, timeline, phase markers, and tunnel start/stop groups.
- Apply consistent sub-section labels and restrained spacing within existing cards.
- Improve long diagnostic text readability while preserving selectable report output.
- Keep opt-in default, saved preferences, service-dependent enabled states, Android consent, notification stop behavior, report export, and asynchronous HEV status untouched.

### Risk classification

| Candidate | Risk | Gate |
|---|---|---|
| Subsection label styling | Low | Verify shared token impact |
| Internal card spacing | Low–medium | Check no view reordering |
| Button visual hierarchy | Medium | Confirm semantic priority first |
| Changing enabled/disabled state | Prohibited | No V6 scope |
| Rewriting technical explanations | Medium | Preserve technical meaning and caveats |
| Rebuilding cards or controls | Prohibited | Existing view/listener identity must remain |

### Current implementation decision

No Kotlin change is authorized by this audit alone. The source proves content density and competing visual emphasis, but does not prove a device-specific rendering defect. V6 may proceed with a narrowly scoped presentation pass only after the exact component helpers and shared token usage are checked. All functional state, listeners, persistence, VPN consent, service behavior, diagnostics, and measurement semantics remain frozen.
