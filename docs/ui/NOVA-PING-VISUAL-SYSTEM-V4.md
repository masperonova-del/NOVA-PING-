# NOVA PING — Visual System V4

## Purpose

Continue the physically validated V3 visual baseline without redesigning the product or disturbing its established behavior.

V4 is an incremental product-design evolution. The final 10/10 rating is reserved for the eventual final design; V4 is not expected to be the final visual system.

## Design objectives

1. **Recognizable identity** — strengthen NOVA PING's own visual signature rather than relying on generic futuristic decoration.
2. **Clear hierarchy** — make the primary network state, selected game, key actions, and supporting diagnostics easier to distinguish at a glance.
3. **Information density** — improve grouping and spacing so dense technical information remains readable on a phone-sized display.
4. **Component consistency** — align cards, metric tiles, status surfaces, actions, section headings, and navigation.
5. **Restrained depth** — use light, gradients, borders, and elevation sparingly; avoid visual clutter and excessive glow.
6. **Accessibility and motion** — preserve readable contrast, accessible labels, and the already validated animation lifecycle.

## Existing product structure to preserve

- Four navigation tabs: ACCUEIL, JEUX, TUNNEL, DONNÉES.
- Existing functional spaces: Accueil, Réseau, Jeux, Diagnostic, Tunnel, Historique.
- Existing radar data and state mapping.
- Existing tunnel state and status presentation semantics.

## Non-negotiable engineering boundaries

V4 is presentation-only. Do not modify:
- network probes, sockets, DNS/TCP/TLS/HTTP measurement behavior;
- ping calculations, measurement semantics, thresholds, confidence, or decision logic;
- VPN/HEV startup, tunnel routing, endpoint observation, or network selection;
- persistence, history records, exports, or settings behavior.

Decorative radar details and transitions must never be represented as real measurements or network activity. HTTPS checkpoints must remain explicitly distinct from in-game ping.

## Validation gates

1. Review the V3-to-V4 diff before implementation is considered complete.
2. Run the Android test-only validation workflow.
3. Run the official Android CI, including native HEV checks, lint, APK builds, packaged-library verification, and persistent signing verification.
4. Install the signed APK on the TECNO CK6 and verify the existing functional spaces.
5. Keep this PR draft and unmerged until physical validation is reported.

## Baseline

- Parent: V3 branch `feat/nova-ping-visual-system-v3`
- Baseline commit: `ec111230bc13ae6ac6c655604c7ba5327c37b8bb`
- V3 received an 8/10 design rating and passed the user's initial physical validation.
- `main` must remain untouched.
