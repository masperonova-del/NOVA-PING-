# NOVA PING — Visual System V5

## Purpose

Evolve the physically validated V4 interface toward a more distinctive, coherent, and production-ready visual system. V5 is an incremental design iteration, not a final 10/10 release.

## Starting point

- Parent branch: `feat/nova-ping-visual-system-v4`
- Parent commit: `5246db5ada865d8017427866620c4797897e87d9`
- V3 received an 8/10 rating and was physically validated.
- V4 passed CI and the user reported all five device checks as OK.
- V4 remains a separate, open, draft, unmerged PR.

## V5 design direction

1. **Distinctive product identity:** develop a restrained NOVA PING visual signature from the existing deep-space, electric-blue, cyan, and silver palette. Avoid generic sci-fi decoration.
2. **Consistent information hierarchy:** distinguish primary state, key action, selected game, measurements, and supporting diagnostics through typography, spacing, and grouping—not color alone.
3. **Compact-screen readability:** inspect the actual Android layouts for the TECNO CK6-sized viewport; prevent clipped labels, crowded controls, and excessive vertical scrolling.
4. **Unified components:** align cards, metric tiles, status surfaces, buttons, section headers, and tab/navigation states.
5. **Meaningful state presentation:** communicate only real app states. No fabricated activity, decorative pseudo-metrics, or misleading live indicators.
6. **Accessible interaction:** preserve readable contrast, clear enabled/disabled states, touch targets, and Android system animation behavior.

## Product structure to preserve

- Four navigation tabs: ACCUEIL, JEUX, TUNNEL, DONNÉES.
- Functional spaces: Accueil, Réseau, Jeux, Diagnostic, Tunnel, Historique.
- Existing radar state mapping and animation lifecycle.
- Existing tunnel state semantics and all existing user actions.

## Non-negotiable engineering boundaries

V5 is presentation-only. Do not change:
- DNS/TCP/TLS/HTTP probes, sockets, network selection, or measurement execution;
- ping calculations, measurement semantics, thresholds, confidence, or decision logic;
- VPN/HEV lifecycle, tunnel routing, endpoint observation, or traffic handling;
- persistence, history records, exports, settings, or background monitoring behavior.

Decorative elements must never imply real measurements or network activity. HTTPS checkpoints must remain explicitly distinct from in-game ping.

## Implementation sequence

1. Audit the V4-to-V5 starting tree and identify UI-only opportunities in existing components.
2. Record each proposed UI change and verify that its call sites are presentation-only.
3. Implement the smallest coherent set of changes; avoid broad rewrites of `MainActivity`.
4. Review the complete diff for accidental behavioral or data changes.
5. Run targeted tests, lint, and the official Android CI.
6. Produce a signed installable APK and verify its signing certificate.
7. Install on the TECNO CK6 and validate all existing functional spaces before considering merge.

## Acceptance criteria

- No changes outside the declared presentation scope, except a necessary CI branch trigger entry.
- No network, tunnel, measurement, or persistence behavior changes.
- No clipping or loss of access to existing controls on the target phone.
- Existing functionality remains intact.
- CI passes and the exact APK artifact is traceable to the V5 commit.
- PR remains draft and unmerged until the user explicitly authorizes otherwise and device validation is complete.

## Release discipline

- Do not modify `main`.
- Do not merge V4 or V5 without explicit authorization.
- Keep V4 as the known-good visual/device baseline.
- Reserve 10/10 for the eventual final version; do not assign it to V5 in advance.
