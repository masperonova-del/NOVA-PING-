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


## Phase 3 — ACCUEIL and DONNÉES audit

Inspected V5 `MainActivity.kt` source ranges 240–640 and 1000–1450, plus the shared helper implementations and `NovaVisualTokens.kt` (blob `f99428ae7d46b803745b2465012fd5c31dd07ce8`). Findings are source-based; no claim of physical-screen clipping is made.

### ACCUEIL — verified content and hierarchy

1. The dashboard card begins with network state, then three equal-weight metric tiles: TRANSPORT, INTERNET, and RÉSEAU FACTURÉ.
2. The three tiles share a single horizontal row, each with a 70dp minimum height, 12dp/10dp horizontal padding, and a one-line title. This remains a viewport-sensitive area; do not rearrange without device evidence.
3. The radar is 176dp high and carries the explicit disclosure that it visualizes Android state and measures neither ping nor game servers. Preserve the wording and its distinction.
4. Wi-Fi Lock has a long explanatory paragraph, current preferred-network status, and five actions: detect networks, choose locking mode, open Wi-Fi settings, toggle the lock, and verify current network. The mode dialog explicitly says intelligent mode is not implemented and keeps manual mode selected. Do not make it appear implemented through styling or copy.
5. Mobile Data Lock explains its tunnel-specific mobile-network preference and Android boundaries, then shows Android network status, tunnel transport status, a toggle, and Internet settings action.
6. Network monitoring explains foreground/background behavior and possible Android sleep delays, then exposes live status, start/stop action, and recent event history.
7. The three feature cards are separate and ordered Wi-Fi Lock → Mobile Data Lock → Surveillance réseau.

**Safe V6 candidates**
- Use restrained subsection/title hierarchy inside the existing cards so explanatory copy, current status, and action clusters are easier to distinguish.
- Normalize vertical rhythm between the long description, status labels, and action buttons without moving controls or changing their behavior.
- Review long paragraphs for line length and readability, but preserve all technical caveats and wording unless a separately reviewed copy change is approved.
- Keep the dashboard metrics row unchanged until physical viewport evidence establishes a real problem.

### DONNÉES — verified content and hierarchy

1. HISTORIQUE LOCAL displays a heading stating “10 dernières comparaisons”, a history text area, and the action to compare the two latest comparable sessions.
2. DÉTAILS DES MESURES explains that individual attempts from the latest comparison and five attempts per DNS/TCP/TLS/HTTP phase can be consulted. It exposes three actions: HTTPS measures, DNS/TCP/TLS/HTTP phases, and CSV export.
3. FEUILLE DE ROUTE presents five numbered roadmap items covering network diagnostics, Game Intelligence, Route Engine, Decision Engine, and future NOVA BOOST gated on real validated gains.
4. The final transparency notice states that HTTPS includes service response time and is not game-server ping, history is stored only on-device, and this version does not modify the connection.
5. The history, detail, export, roadmap, and transparency elements are classified into DONNÉES by the existing page assembler. Preserve this order and all action targets.

**Safe V6 candidates**
- Give the history heading, history content, and comparison action a clearer visual grouping while retaining the ten-session statement and existing action.
- Visually distinguish the three measurement-detail actions as one related group without changing their order or click targets.
- Improve the readability of the five roadmap entries using spacing and consistent text treatment; retain numbering, sequence, and wording.
- Keep the transparency statement visible and legible; do not demote it to hidden, collapsed, or low-contrast fine print.

### Shared helper and token audit

- `card()` is a shared vertical LinearLayout with 17dp padding, 20dp radius, 2dp elevation, and 12dp bottom margin. A global change would affect every destination; prefer local, explicit treatment only after impact review.
- `label()` applies text size/color/gravity, disables font padding, and disables automatic hyphenation on supported Android versions. Avoid global typography changes that could alter wrapping or accessibility unexpectedly.
- `sectionTitle()` centralizes cyan color, letter spacing, and top/bottom insets. It is the safest shared hierarchy point to evaluate, but any change affects all four tabs.
- `actionButtonBackground()` and `primaryActionButtonBackground()` are separate visual roles. Preserve each control's existing listener, enabled state, dimensions, and semantic priority; do not globally promote secondary actions.
- `dashboardMetric()` owns the compact metric tile geometry and typography. Any responsive change here affects the three dashboard tiles and requires a physical-device check.
- `NovaVisualTokens.kt` already centralizes dark surfaces, blue/cyan accents, semantic status colors, borders, radii, and spacing. V6 should reuse these tokens rather than introduce a parallel palette or duplicate constants.
- Status colors are semantic: info, success, warning, error, and neutral. They must continue to reflect supplied application state only, never inferred or decorative activity.

### Cross-cutting implementation gates

| Area | Assessment | Gate |
|---|---|---|
| Section/subsection title treatment | Low–medium | Confirm shared impact across all four pages |
| Local spacing within an existing card | Low–medium | Preserve child order, listeners, and visibility |
| Shared card geometry | Medium | No global change without full four-page impact review |
| Global label typography | Medium | Check wrapping, accessibility, and all destinations |
| Metric tile geometry | Medium | Physical TECNO CK6 evidence required |
| Action hierarchy | Medium | Preserve existing semantic priority and behavior |
| Hiding/collapsing content or controls | Out of scope | Do not implement |
| Changing data, status mapping, or behavior | Prohibited | No V6 scope |

### Phase 1 audit completion decision

The source audit now covers ACCUEIL, JEUX, TUNNEL, DONNÉES, page assembly/navigation, shared helpers, and visual tokens. The audit identifies presentation opportunities but does not prove a device-specific rendering defect. Because the user cannot currently provide device screenshots, viewport-dependent layout changes remain deferred.

**Recommended next stage:** prepare a narrowly scoped V6 implementation plan that only uses code-verifiable, presentation-only adjustments. Prefer local subsection hierarchy and carefully bounded spacing over global geometry or responsive rearrangement. Do not change Kotlin until each proposed edit is mapped to exact source lines and checked against the frozen behavior list. No application source code has been changed by this audit.


## Phase 2 — bounded implementation plan (no Kotlin changes yet)

### Objective

Deliver a restrained visual refinement on top of the validated V5 baseline. This is not a redesign. It must improve scanability without changing the existing view tree's functional identity, page order, app state, or any operation.

### Proposed implementation sequence

**V6-A — local subsection hierarchy**
- Add a presentation-only helper only if source review confirms it can be applied locally without changing existing section-title semantics.
- Apply it only to identified internal groups in JEUX, TUNNEL, and DONNÉES: methodology/result boundaries, consent/observation/phase groups, and history/detail/roadmap groups.
- Do not replace or alter the existing sectionTitle() helper globally in this first pass.
- Reuse existing NovaVisualTokens colors. No new palette and no decorative status colors.

**V6-B — bounded local spacing**
- Adjust only explicit child padding/margins within existing cards where adjacent explanation/status/action groups are present.
- Preserve child insertion order, parent containers, visibility, all view references, and all listeners.
- Do not change shared card() geometry, global label() typography, the dashboard metric helper, or navigation dimensions.

**V6-C — action hierarchy review**
- Do not change button backgrounds in the first implementation pass. The two primary-looking JEUX actions require a product-priority decision that source code alone cannot establish.
- Preserve every button's current background role, size, enabled state, text, listener, content description, and target.

### Exact source areas allowed for review

| Destination | Source area | Permitted treatment |
|---|---|---|
| JEUX | Existing Game Intelligence / HTTPS diagnostic / Route Engine / DIRECT-CANDIDATE subsections (previously audited around lines 640–750) | Local subsection label treatment and bounded spacing only |
| TUNNEL | Consent, endpoint observation, GNI timeline, phase markers, tunnel controls, diagnostics (around lines 750–1008) | Local subsection label treatment and bounded spacing only |
| DONNÉES | History, measurement detail, roadmap, transparency construction (around lines 1000–1120) | Local grouping and bounded spacing only |
| ACCUEIL | Dashboard and feature cards (around lines 240–640) | No metric geometry or card reordering; defer unless an unambiguous source-only improvement is found |

Line numbers are navigation hints, not stable patch anchors. Before editing, re-fetch the exact V5 source and map each proposed change to the current code block and parent layout.

### Frozen behavior and regression checklist

- Four tabs, labels, order, selected state, content descriptions, and 48dp touch height unchanged.
- Existing page containers, child views, IDs/references, listeners, and view creation lifecycle unchanged.
- Existing scroll host, page visibility transitions, scroll reset, reveal animation, and tab pulse unchanged.
- No changes to network calls, sockets, DNS/TCP/TLS/HTTP measurement, probe targets, result calculations, thresholds, confidence, or Decision Engine.
- No changes to VPN consent, tunnel service, endpoint observation preference/default, HEV checks, phase markers, automatic suggestions, or stop behavior.
- No changes to history retention, comparison logic, export format/targets, settings, preferences, or background monitoring.
- No changes to technical caveats, especially HTTPS response time versus in-game ping and radar visualization versus actual measurement.
- No fake live states, invented values, hidden controls, collapsed content, or altered enabled/disabled conditions.
- No change to signing configuration or release identity.

### Required implementation and verification protocol

1. Re-fetch V5 MainActivity.kt and NovaVisualTokens.kt; confirm base SHA remains af06198177fc8027d8498e1d1eb34269393150e4.
2. Prepare the smallest possible patch on feat/nova-ping-visual-system-v6; no edits to main.
3. Inspect the complete diff and reject any unrelated line, functional statement, listener, state, data, or lifecycle change.
4. Run the repository's applicable CI workflow on the V6 PR. A documentation-only commit is not a substitute for an application build.
5. Inspect APK artifact metadata and signing identity before offering a device test.
6. Physical TECNO CK6 check must cover all four tabs, scrolling, touch targets, text wrapping, button states, and visual regression against V5.
7. Keep PR #130 draft and unmerged until CI and physical validation are explicitly confirmed.

### Go / no-go decision

**GO:** only local subsection styling and local spacing edits that pass the frozen checklist and can be reviewed as a minimal presentation-only diff.

**NO-GO:** dashboard metric rearrangement, global typography/card geometry changes, action-role changes, content rewriting, control movement across parent containers, any behavior/state/network/persistence change, or any edit whose safety depends on unverified device rendering.

**Current state:** this plan is documentation only. No Kotlin source, build configuration, workflow, signing material, or runtime behavior has been modified. Implementation remains a separate next step after this plan is reviewed.
