# NOVA PING — Audit du diagnostic de latence en jeu

**Branche :** `audit/game-latency-diagnostics-v1`  
**Base :** `main` — `83517c6cab77ae68f3c8c151638be680de386905`  
**Périmètre :** audit documentaire et plan de validation.  
**Modifications applicatives :** aucune dans ce jalon.

## 1. Constat produit

Les observations utilisateur disponibles sont les suivantes :
- le ping CODM peut commencer autour de 68 ms pendant la présentation des équipes ;
- il monte fréquemment vers 100 ms ou davantage pendant la partie ;
- il peut rester élevé pendant une durée importante ;
- certaines parties restent autour de 80 ms ;
- selon les essais déjà rapportés, le comportement est comparable avec et sans NOVA PING ; aucune amélioration ou dégradation reproductible n'est démontrée.

Ces observations décrivent le symptôme, mais ne déterminent pas sa cause. Elles ne prouvent ni congestion opérateur, ni mauvais routage, ni surcharge du tunnel.

## 2. Capacités confirmées sur la base auditée

### Contexte réseau Android
`MainActivity.currentNetworkContext()` lit le transport actif, l'état INTERNET/VALIDATED, le caractère mesuré, l'itinérance lorsqu'elle est déterminable et les estimations de bande passante descendante/montante fournies par Android.

Limites :
- les débits annoncés par `NetworkCapabilities` ne sont pas un débit réellement mesuré ;
- l'état VALIDATED ne prouve pas une faible latence ;
- le transport VPN peut masquer le transport physique sous-jacent dans la simple classification du réseau actif ;
- aucun niveau de signal radio, RSRP/RSRQ/SINR, identifiant de cellule ou changement de cellule n'est actuellement consigné par ce contexte.

### Surveillance de stabilité
`NetworkStabilityTracker` et les callbacks `ConnectivityManager` enregistrent la disponibilité Wi-Fi, la validation Internet Wi-Fi et les changements du réseau par défaut, lorsque l'activité est au premier plan.

Limites :
- cette surveillance n'est pas un échantillonnage continu de la qualité radio mobile ;
- elle n'observe pas les paquets CODM ;
- elle ne mesure pas le RTT de match ;
- les événements survenus pendant que la surveillance est suspendue ne doivent pas être reconstruits artificiellement.

### Route Engine
La documentation d'architecture confirme que les mesures actuelles couvrent DNS, TCP, TLS et le délai jusqu'à la ligne de statut HTTP sur des endpoints HTTPS de contrôle.

Limites :
- les endpoints publics sont des cibles de diagnostic, pas le serveur de match ;
- les durées HTTPS ne sont pas le ping affiché par CODM ;
- le moteur ne découvre pas les routeurs intermédiaires ;
- aucune destination CODM n'est actuellement vérifiée comme serveur de match.

### Observation du trafic du jeu
L'audit `GAME-TRAFFIC-OBSERVER-AUDIT.md` conclut que la base `main` ne contient pas de `VpnService` déclaré ni de TUN actif. Les relais SOCKS5 ne voient que les datagrammes/connexions qui leur sont explicitement envoyés ; ils ne capturent pas automatiquement les sockets natifs de CODM.

Conséquence : aucun « ping réel CODM » ne doit être calculé à partir des mesures HTTPS ou des délais du relais SOCKS5.

## 3. Hypothèses à départager — non confirmées

1. **Qualité radio / réseau d'accès :** variation du signal, de la cellule ou de la charge locale de l'accès mobile.
2. **Réseau opérateur / transport amont :** variation de latence ou de congestion après l'accès radio.
3. **Chemin vers le service de jeu :** route ou région de matchmaking différente selon la partie.
4. **Serveur / simulation de jeu :** différence de serveur ou de charge ; le ping affiché reste toutefois une mesure fournie par le jeu dont la méthode interne n'est pas vérifiée.
5. **Effet du tunnel :** possible en théorie, mais non étayé par les comparaisons utilisateur déjà rapportées.

Ne pas choisir une cause avant collecte de données qui la distingue des autres.

## 4. Plan de diagnostic, sans changement de routage

### D1 — Enrichir le contexte d'accès
Étudier une collecte Android compatible avec les permissions et API disponibles :
- transport physique sous-jacent lorsque l'information est accessible ;
- type de réseau cellulaire et état de connexion ;
- mesures de signal radio disponibles et autorisées ;
- événements de changement de réseau/cellule ;
- horodatage monotone et état de disponibilité de chaque mesure.

Chaque champ doit porter un indicateur de disponibilité. Ne jamais remplacer une donnée absente par une valeur supposée. Les API radio peuvent exiger des permissions, être limitées par Android ou le constructeur et fournir des valeurs obsolètes ; leur disponibilité doit être vérifiée sur le TECNO CK6 avant intégration.

### D2 — Mesures réseau indépendantes et synchronisées
Sur une session de diagnostic, lancer des sondes courtes et espacées vers plusieurs endpoints de contrôle indépendants, avec protocole documenté. Conserver les échantillons bruts, horodatages, erreurs et tailles d'échantillon. Calculer médiane, P95, jitter selon une formule déclarée et pertes uniquement lorsque la méthode permet de les mesurer.

Ces mesures restent des indicateurs du chemin vers les endpoints choisis, pas du RTT CODM. Éviter les sondes agressives ou fréquentes qui consommeraient inutilement les données mobiles ou créeraient elles-mêmes de la charge.

### D3 — Corrélation avec les parties CODM
Pour chaque session volontaire, noter seulement :
- heure de début/fin ;
- réseau d'accès déclaré (Wi-Fi ou mobile) ;
- ping observé dans CODM sous forme de plages ou de relevés périodiques fournis par l'utilisateur ;
- événements réseau observés par Android ;
- résultats des sondes indépendantes avant, pendant et après la partie.

Ne pas automatiser l'extraction d'écran, inspecter le contenu des paquets ou supposer les adresses des serveurs de match. Le relevé CODM est une observation utilisateur, distincte des mesures NOVA PING.

### D4 — Attribution prudente
Comparer les séries temporelles :
- hausse simultanée du ping CODM et de plusieurs sondes indépendantes : compatible avec un problème d'accès ou de transport partagé, sans en prouver la localisation ;
- hausse du ping CODM sans hausse des sondes indépendantes : compatible avec un chemin ou service de jeu spécifique, sans prouver l'identité du serveur ;
- variation des mesures radio corrélée à la hausse : indice d'un problème d'accès radio, pas preuve causale ;
- hausse seulement lorsque le tunnel est actif : à vérifier avec plusieurs essais appariés, pas à conclure sur une seule partie.

Aucune recommandation de changement de route ne doit être déclenchée sur une simple corrélation.

## 5. Portes de validation avant toute modification applicative

- **G0 — Audit source :** terminé pour les fichiers documentés ici ; aucun changement de production.
- **G1 — Faisabilité Android :** vérifier API, permissions, valeurs réellement disponibles sur Android 14 / TECNO CK6 et comportement en arrière-plan.
- **G2 — Modèle de données :** définir unités, horodatage, disponibilité, qualité et rétention locale.
- **G3 — Tests unitaires :** tests de valeurs absentes, obsolètes, changements de transport, calculs médiane/P95/jitter et erreurs.
- **G4 — CI :** exécuter les tests et builds sur cette branche dédiée.
- **G5 — Validation appareil :** confirmer la collecte sur le TECNO CK6 sans interrompre CODM, sans changer DNS/route et sans perturber un VPN externe.
- **G6 — Décision :** seulement après résultats reproductibles, proposer un changement ciblé dans une PR séparée.

## 6. Garde-fous

- Ne pas toucher à `main`.
- Ne pas modifier les signatures, keystores, identifiants de package ou workflows de release dans ce jalon.
- Ne pas démarrer un second `VpnService` ni remplacer le VPN externe.
- Ne pas changer silencieusement DNS, routes, réseau préféré ou paramètres Android.
- Ne pas annoncer de ping CODM réel à partir d'un endpoint HTTPS.
- Ne pas attribuer une IP à un serveur CODM sans preuve.
- Garder les diagnostics localement par défaut et limiter la fréquence des sondes.
- Aucun merge n'est autorisé par ce document.

## 7. Décision d'audit

La prochaine amélioration techniquement justifiée n'est pas un nouvel algorithme de routage. C'est une couche de diagnostic synchronisée qui compare le ping observé dans le jeu aux mesures indépendantes de plusieurs endpoints et au contexte radio/réseau disponible sur l'appareil.

Le premier livrable doit être une collecte passive et vérifiable. Tant que la base de preuve n'est pas suffisante, NOVA PING doit expliquer l'incertitude plutôt que promettre une optimisation.

## 8. Faisabilité radio Android — vérification documentaire

Le manifeste audité ne déclare actuellement que `INTERNET` et `ACCESS_NETWORK_STATE`. Aucun accès téléphonie ou localisation n'est demandé.

Références Android officielles vérifiées pour Android 14 / API 34 :
- `TelephonyManager.getSignalStrength()` expose le dernier état de signal rapporté par le modem, mais Android précise que cette valeur mise en cache peut ne pas être à jour. Vérifier la présence de `FEATURE_TELEPHONY_RADIO_ACCESS` et traiter `null` comme indisponible.
- `SignalStrength.getCellSignalStrengths()` peut fournir des mesures typées lorsqu'elles sont disponibles. Pour LTE, `CellSignalStrengthLte` expose notamment RSRP, RSRQ, RSSI et RSSNR ; chaque champ peut être indisponible.
- `TelephonyManager.requestCellInfoUpdate()` demande les informations des cellules observées et requiert `ACCESS_FINE_LOCATION`. Les demandes sont limitées par Android et les mises à jour ne sont pas garanties ; il faut vérifier l'horodatage de chaque résultat.
- Les anciennes API `PhoneStateListener` sont dépréciées depuis API 31 au profit de `TelephonyCallback`.

Sources :
- [TelephonyManager — Android Developers](https://developer.android.com/reference/android/telephony/TelephonyManager)
- [CellSignalStrengthLte — Android Developers](https://developer.android.com/reference/android/telephony/CellSignalStrengthLte)
- [PhoneStateListener — Android Developers](https://developer.android.com/reference/android/telephony/PhoneStateListener)

### Décision de confidentialité et de faisabilité

1. Ne pas ajouter `ACCESS_FINE_LOCATION` dans ce jalon uniquement pour obtenir des informations de cellule.
2. Ne pas collecter d'identifiant de cellule, d'identifiant d'abonné, de numéro de téléphone ou de localisation.
3. Étudier d'abord si une lecture de force du signal sans données d'identité de cellule est accessible sur cet appareil et avec les permissions minimales. Ne pas demander `READ_PHONE_STATE` ou une autre permission sans confirmer qu'elle est indispensable et expliquer son utilité à l'utilisateur.
4. Si le constructeur ou Android ne fournit pas la mesure, afficher « mesure radio indisponible » plutôt que demander des permissions plus larges ou inventer une valeur.
5. Toute collecte éventuelle doit être déclenchée explicitement, visible, limitée à la session de diagnostic et conservée localement.

### 8.1 — Listener de signal — précision API

`TelephonyCallback.SignalStrengthsListener` existe depuis l'API 31 et reçoit les changements de force du signal pour l'abonnement associé au `TelephonyManager`. La sous-interface documentée ne liste pas de permission dédiée, contrairement à l'écoute des informations de cellule. Cela ne suffit toutefois pas à garantir le comportement sur chaque firmware : il faut vérifier l'enregistrement, la réception des callbacks, leur fréquence et la disponibilité des mesures sur Android 14 du TECNO CK6.

Approche candidate, non encore implémentée :
- vérifier `FEATURE_TELEPHONY_RADIO_ACCESS` ;
- effectuer une lecture initiale via `getSignalStrength()` ;
- si disponible, enregistrer `TelephonyCallback.SignalStrengthsListener` pendant une session de diagnostic explicite ;
- horodater chaque callback avec une horloge monotone ;
- conserver uniquement les métriques radio utiles et leur état de disponibilité ;
- désenregistrer le callback à la fin de la session ;
- ne pas ajouter de permission sensible sur la seule base d'une supposition.

**État :** faisabilité API documentée, mais disponibilité réelle sur le TECNO CK6 non vérifiée. Aucun changement de manifeste ni de code n'a été effectué. La validation appareil est obligatoire avant de décider d'implémenter ce collecteur.
