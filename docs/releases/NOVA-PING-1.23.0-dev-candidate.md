# NOVA PING 1.23.0-dev — candidat de validation

## Contenu
- Correction prudente de la détection du réseau physique candidat lorsqu'un VPN tiers est actif.
- Comparaison DIRECT/CANDIDATE conservée uniquement lorsqu'un seul réseau physique visible, non-VPN, validé et doté d'Internet est admissible.
- Refus de comparer lorsque le réseau physique candidat est absent ou ambigu.

## Limites connues
- Android ne fournit pas d'API publique générale permettant de confirmer le réseau sous-jacent réellement configuré par un VPN tiers.
- La détection d'un candidat physique unique ne prouve ni l'identité du fournisseur, ni celle du serveur VPN.
- Les mesures de NOVA PING restent des contrôles HTTPS ; elles ne représentent pas le ping du serveur de match de Call of Duty: Mobile.

## Validation appareil requise
1. Installer cet APK uniquement après vérification de sa signature persistante.
2. Garder le même réseau Wi-Fi physique pendant toute la comparaison.
3. Effectuer les mesures en alternance : DIRECT1 → CANDIDATE1 → DIRECT2 → CANDIDATE2 → DIRECT3 → CANDIDATE3.
4. Activer le VPN tiers uniquement pour les captures CANDIDATE et le désactiver pour les captures DIRECT.
5. Ne pas lancer simultanément le tunnel NOVA PING et le VPN tiers.
6. Conserver les résultats bruts et les éventuels messages de refus ; ne pas interpréter un refus conservateur comme une mesure de ping de jeu.

Ce document accompagne le candidat de validation 1.23.0-dev. Il ne constitue pas une déclaration de disponibilité stable ou une preuve d'optimisation des serveurs CODM.
