# Protocole de certification réseau sur appareil

Date de préparation : 26 décembre 2026  
Cible de référence : TECNO CK6, Android 14 / API 34  
Statut : protocole préparé, **aucun essai physique déclaré exécuté**.

Ce document définit les preuves à recueillir avant de qualifier de stables les fonctions réseau de NOVA PING. Il ne remplace pas les résultats réels de l'appareil et ne transforme pas une présence dans le code en capacité certifiée.

## 1. Règles de conduite

- Exécuter les essais sur un seul appareil et consigner le modèle, la version Android, la version de l'application et l'identifiant de session.
- Ne modifier qu'un paramètre à la fois.
- Conserver le même point d'accès, la même SIM et le même profil de test pendant une comparaison, sauf lorsque le scénario demande explicitement un changement.
- Pour chaque essai, noter l'heure locale, l'état initial, l'action réalisée, le résultat affiché, les journaux disponibles et l'état final.
- Ne pas interpréter un checkpoint HTTPS comme une mesure du ping en match.
- Ne pas interpréter un endpoint observé comme un serveur de match confirmé.
- Ne pas interpréter « UP », « READY » ou « TUN établi » comme preuve suffisante d'un handshake distant ou d'un trafic utile.
- Interrompre l'essai si l'accès réseau normal n'est pas restauré après l'arrêt du tunnel ou si l'application signale une erreur de sécurité.

## 2. Fiche d'environnement à remplir

| Champ | Valeur à relever |
|---|---|
| Appareil | TECNO CK6 (ou modèle réellement testé) |
| Android / API | Version et niveau API |
| Version NOVA PING | Version + versionCode |
| Build | Debug / autre |
| Réseau initial | Wi-Fi ou données mobiles |
| Wi-Fi | SSID et BSSID si disponibles |
| SIM | Opérateur et SIM active, sans publier de numéro |
| VPN externe | Inactif / actif ; préciser le contexte |
| Profil WireGuard | Identifiant non secret ; ne jamais joindre de clé privée |
| Session | ID complet affiché par l'application |
| Date et heure | Heure locale de début et de fin |

## 3. Matrice des essais

### A. Wi-Fi Lock — identité et reconnexion

**But :** vérifier que le verrouillage distingue correctement le réseau choisi du réseau réellement connecté et qu'une reconnexion au même réseau n'est pas traitée comme un changement de réseau.

1. Connecter l'appareil au Wi-Fi de test et relever SSID/BSSID si disponibles.
2. Ouvrir NOVA PING, sélectionner ce réseau comme préférence et relever l'état affiché.
3. Déclencher une reconnexion au même point d'accès sans changer de réseau.
4. Revenir dans l'application et relever si la préférence est conservée, si l'état connecté est exact et si les tests sont réinitialisés ou non.
5. Répéter séparément avec un changement réel de point d'accès ou de BSSID, si l'environnement le permet.

**À consigner :** SSID choisi, SSID connecté, BSSID avant/après si disponible, état du verrouillage, éventuel reset de session, message utilisateur.

**Acceptation :** le réseau préféré et le réseau connecté sont présentés sans ambiguïté ; une reconnexion au même réseau n'est pas confondue avec un changement réel ; tout reset est explicite et justifié.

### B. Mobile Data Lock — transitions et permissions

**But :** vérifier le comportement déclaré du verrouillage des données mobiles lors des transitions réseau et des changements d'autorisation.

1. Relever l'état initial du Wi-Fi, des données mobiles et de la SIM active.
2. Activer la fonction depuis l'application et consigner précisément son état.
3. Effectuer une transition contrôlée Wi-Fi vers données mobiles, puis revenir au Wi-Fi.
4. Si une permission ou un réglage Android est demandé, noter le libellé exact et accorder/refuser uniquement selon le scénario documenté.
5. Vérifier l'état affiché après chaque transition et après retour à l'écran principal.

**À consigner :** réseau actif, SIM active, permissions demandées, état affiché, erreurs, continuité ou interruption observée.

**Acceptation :** aucun état « verrouillé » n'est affiché si la contrainte n'est pas réellement appliquée ; les limites imposées par Android sont indiquées clairement ; le retour au réseau initial est vérifié.

### C. Tunnel HEV — cycle de vie et réseau sous-jacent

**But :** vérifier le démarrage, l'arrêt et la restauration du réseau, sans confondre état local du moteur et connectivité distante.

1. Démarrer depuis un réseau stable, sans autre VPN actif, sauf scénario explicitement consacré à un VPN externe.
2. Accorder le consentement Android si demandé et relever les étapes de démarrage affichées.
3. Vérifier séparément les états du pont SOCKS5, de l'interface TUN et du moteur HEV.
4. Effectuer un test réseau de contrôle autorisé et consigner les résultats sans les qualifier de ping de match.
5. Arrêter le tunnel depuis l'application.
6. Vérifier que l'interface VPN est arrêtée et que la connectivité normale revient.
7. Répéter dans un scénario distinct de bascule Wi-Fi/données mobiles, si cette transition est supportée.

**À consigner :** ID de session, étapes READY/échec, code de sortie, état TUN, état SOCKS5, état HEV, réseau sous-jacent, restauration après arrêt.

**Acceptation :** démarrage et arrêt reproductibles ; absence de boucle VPN observée ; restauration vérifiée ; les états locaux ne sont jamais présentés comme preuve d'un accès distant.

### D. WireGuard — handshake et trafic utile

**Préconditions :** profil de test valide fourni par l'utilisateur ou l'administrateur du serveur. Ne jamais inclure de clé privée, de secret ou de configuration sensible dans les rapports.

1. Vérifier que le profil sélectionné est celui prévu pour l'essai.
2. Démarrer le tunnel et relever l'état local du backend.
3. Vérifier dans une source fiable côté pair ou serveur si un handshake récent est enregistré.
4. Générer un trafic de test autorisé et vérifier des compteurs ou journaux cohérents des deux côtés.
5. Arrêter le tunnel et vérifier le retour au réseau normal.

**À consigner :** identifiant non secret du profil, état local, preuve côté pair du handshake, compteurs de trafic avant/après, résultat du trafic de test, restauration.

**Acceptation :** handshake récent confirmé côté pair et trafic utile constaté ; « backend UP » seul est insuffisant.

### E. Comparaison DIRECT / CANDIDATE

**But :** contrôler la reproductibilité des mesures HTTPS et la validité des comparaisons, sans conclure à une amélioration en match.

1. Garder le même réseau physique et les mêmes destinations.
2. Exécuter les sessions dans l'ordre DIRECT puis CANDIDATE, par paires.
3. Réaliser trois paires complètes sans changer les autres paramètres.
4. Conserver les tentatives, succès/échecs, médiane, P95 et dispersion si disponibles.
5. Refaire toute paire interrompue ; ne pas mélanger des sessions provenant de réseaux différents.

**Acceptation :** trois paires exploitables, même réseau et mêmes destinations ; les échecs et écarts sont conservés ; le rapport décrit uniquement les mesures HTTPS effectivement réalisées.

## 4. Modèle de résultat

Pour chaque scénario, enregistrer :

- **Statut :** PASS / FAIL / BLOCKED / NOT RUN.
- **Session(s) :** identifiants exacts.
- **Préconditions :** satisfaites / non satisfaites.
- **Observations :** valeurs et messages exacts.
- **Preuves :** export ou extrait de rapport, sans secret.
- **Écart :** comportement attendu versus observé.
- **Conclusion :** limitée à ce que les preuves établissent.
- **Suivi :** défaut à corriger, nouvelle exécution ou raison du blocage.

## 5. Règles de décision

- **PASS :** toutes les conditions d'acceptation du scénario sont démontrées par des éléments reproductibles.
- **FAIL :** au moins une condition d'acceptation est contredite par une observation.
- **BLOCKED :** une précondition externe manque (profil, serveur, permission, réseau ou matériel).
- **NOT RUN :** aucun essai n'a été effectué.

Un scénario BLOCKED ou NOT RUN ne peut pas être compté comme certifié. Une capture d'écran isolée ne remplace pas un rapport de session lorsqu'un identifiant ou un journal est disponible.

## 6. Périmètre de certification

La certification est propre au modèle d'appareil, à la version Android, à la version de l'application et à la configuration réseau testés. Un résultat sur TECNO CK6 / Android 14 ne prouve pas le comportement sur tous les appareils Android.

Aucun résultat de ce protocole ne permet, à lui seul, d'affirmer que NOVA PING réduit le ping en match. Cette affirmation nécessiterait une méthode de mesure du serveur de jeu validée indépendamment.
