# NOVA PING — Game Traffic Observer
## Audit technique et critères de conception (v1)

**Base d'audit initiale :** commit `6be4bd932d7c310a7ac47ce7a3954dff406bb1f7`  
**Base de mise à jour :** `main` après intégration de la PR #111 (`1bccbf66e69921ddaae2dc119d719fbcd200e770`)  
**Statut :** documentation d'audit et de conception uniquement — aucun service VPN ni moteur RTT ajouté.

## 1. Verdict de l'audit

Le dépôt contient des sondes HTTPS de contrôle, un pont SOCKS5 TCP, un relais SOCKS5 UDP et un résolveur DNS protégé. Il ne contient pas encore de service Android `VpnService`, de TUN actif, de capture des métadonnées des flux du jeu, d'identification vérifiée du serveur de match, ni de calcul RTT attribuable à CODM.

Le manifeste actuel déclare seulement `INTERNET` et `ACCESS_NETWORK_STATE`. Il ne déclare aucun service `android.net.VpnService`.

### Résultat complémentaire G0 — inspection du projet et règle Android VPN

- `app/build.gradle.kts` : `minSdk 26`, `targetSdk 35`, `compileSdk 35`, Java/Kotlin JVM 17 ; le projet couvre donc Android 14 (API 34) au niveau de configuration.
- Plugin Android Gradle : `8.7.3` ; Kotlin Android : `2.0.21`.
- `MainActivity` observe actuellement les changements réseau avec `ConnectivityManager.NetworkCallback` et suspend cette surveillance dans `onStop()`. Ce mécanisme observe l'état des réseaux, pas les paquets ni les flux applicatifs.
- Aucun `VpnService` n'est déclaré dans le manifeste et aucun cycle de vie VPN n'est présent dans `MainActivity`.
- La documentation Android indique qu'un seul VPN peut être actif par utilisateur/profil ; démarrer le VPN d'une autre application arrête le service existant. `VpnService.prepare()` demande l'autorisation et peut révoquer celle d'une autre application VPN. Sources : [guide Android VPN](https://developer.android.com/develop/connectivity/vpn) et [référence VpnService.Builder](https://developer.android.com/reference/android/net/VpnService.Builder).
- `addAllowedApplication()` limite les applications dont le trafic entre dans le VPN NOVA PING ; les autres applications utilisent le réseau comme si ce VPN n'était pas actif. Cela ne permet pas de conserver un VPN externe distinct en parallèle.

**Conséquence ferme :** un mode d'observation par `VpnService` NOVA PING est incompatible avec le maintien simultané d'un VPN externe distinct comme tunnel Android actif. Le critère G0 initial « ne perturbe pas le VPN externe » n'est donc pas un critère réalisable pour cette architecture ; il est remplacé ci-dessous par une décision explicite de compatibilité et de non-interférence. Ne jamais lancer `prepare()` ou établir un TUN sans avertissement clair et consentement explicite, car cela peut arrêter le VPN actuellement actif.

Le catalogue CODM porte explicitement `ServerEvidence.NOT_VERIFIED`. Il ne faut donc pas afficher de ping serveur CODM aujourd'hui.

## 2. Ce que les composants actuels font réellement

| Composant | Fonction vérifiée | Ce qu'il ne prouve pas |
|---|---|---|
| `RouteProbe` | Mesure DNS, TCP, TLS et premier statut HTTP sur une URL HTTPS | RTT du serveur de match |
| `PingMetrics` | Médiane, P95, variation entre échantillons, échecs | Origine des échantillons |
| `LocalSocks5Bridge` | SOCKS5 TCP CONNECT et UDP ASSOCIATE | Capture globale du trafic Android |
| `LocalSocks5UdpRelay` | Relais UDP d'une association SOCKS5 | Identification du trafic CODM ou ping serveur |
| `ProtectedDnsResolver` | Requêtes DNS A/AAAA vers un résolveur numérique, via sockets protégées | Découverte certaine des serveurs de match |
| `GameCatalog` | Déclare les jeux et le niveau de preuve serveur | Liste validée d'IP de match |

Le relais UDP reçoit des datagrammes SOCKS5 qui lui sont explicitement envoyés. Il ne voit pas automatiquement les sockets UDP natives ouvertes par CODM. Il attend une réponse à un datagramme relayé, mais cette durée ne peut être présentée comme le ping CODM : le payload, le protocole et la sémantique de réponse ne sont pas validés comme un échange de mesure du jeu.

## 3. Architecture cible — sans présumer de la faisabilité du RTT

### A. Capture volontaire et isolée

- Ajouter un `VpnService` Android uniquement après conception et tests dédiés.
- Demander l'autorisation système explicite avec le flux Android prévu à cet effet.
- Afficher clairement quand l'observation est active et fournir un arrêt immédiat.
- Utiliser une liste d'applications autorisées pour limiter le périmètre à l'application de jeu sélectionnée, si l'environnement Android le permet.
- Définir explicitement le modèle de routage avant tout prototype : un VPN NOVA PING actif remplace le VPN Android externe ; il ne peut pas être présenté comme un observateur transparent qui coexiste avec lui.
- Si le maintien d'un VPN externe est une exigence, exclure le mode `VpnService` simultané et rechercher une méthode d'observation limitée aux API système disponibles, sans prétendre obtenir une capture de paquets.
- `addAllowedApplication()` peut limiter le VPN NOVA PING au package du jeu, mais ne résout pas la coexistence avec un autre VPN. Le trafic des autres applications contourne alors le VPN NOVA PING.
- Préserver le routage normal : pas de changement silencieux de DNS, de route ou de réseau physique.
- Ne jamais appeler `VpnService.prepare()` ni établir le service automatiquement ; afficher l'impact sur le VPN existant et demander une action explicite.

### B. Métadonnées minimales

Les données candidates sont limitées à :
- horodatage monotone de réception/envoi ;
- protocole, adresses et ports source/destination ;
- taille du paquet ;
- direction et compteurs ;
- état de perte/expiration uniquement si une règle de détection justifiée existe.

Ne pas collecter, décoder, stocker ou transmettre le contenu des paquets, les identifiants de session, les jetons, les conversations ou les données de compte. Pas de contournement du chiffrement ni d'inspection du contenu applicatif.

### C. Attribution du flux

Une destination ne sera qualifiée de « serveur de match CODM » qu'avec une preuve reproductible et datée. Une adresse observée pendant que le jeu tourne n'est pas suffisante : le flux peut appartenir à l'authentification, aux statistiques, à la publicité, au chat, à un CDN ou à un service auxiliaire.

Le système doit distinguer au minimum :
- flux du jeu candidat ;
- flux auxiliaire ;
- destination inconnue ;
- serveur de match vérifié.

Aucune IP ou plage ne doit être codée comme serveur CODM sans source fiable, validation en conditions de partie et date de vérification.

## 4. Règle de vérité sur le RTT

Une capture de paquets unidirectionnelle ne donne pas le RTT. Une durée entre deux paquets quelconques n'est pas un RTT.

Un RTT peut être annoncé comme mesuré seulement si :
1. l'aller et le retour sont associés au même échange avec une règle de corrélation démontrée ;
2. les deux horodatages sont pris sur la même horloge monotone ;
3. la destination et le rôle du flux sont établis avec un niveau de preuve explicite ;
4. les ambiguïtés (réémissions, paquets regroupés, réponses retardées, plusieurs flux concurrents) sont gérées ;
5. les tests indépendants confirment la mesure.

Pour UDP chiffré ou protocole propriétaire sans sémantique documentée, la corrélation peut être impossible ou seulement heuristique. Dans ce cas, afficher « activité réseau observée » ou « estimation expérimentale », jamais « ping réel CODM ».

Les ACK TCP peuvent éventuellement permettre une mesure RTT TCP avec une instrumentation adaptée, mais cette valeur ne doit pas être confondue avec le RTT de la simulation de match. Aucun résultat TCP ne doit être étiqueté ping CODM.

## 5. Architecture logique proposée

1. **Capture Adapter** — source de métadonnées autorisée, sans inspection de payload.
2. **Flow Classifier** — classification prudente avec étiquettes de confiance et possibilité « inconnu ».
3. **Exchange Correlator** — activé uniquement pour les protocoles dont la corrélation est démontrable.
4. **RTT Evidence Engine** — calcule les métriques uniquement sur les échantillons valides et attribués.
5. **Evidence Store** — historique minimal, rétention bornée, export explicite et effacement.
6. **UI Truth Layer** — affiche méthode, source, niveau de preuve, nombre d'échantillons et limites.

Ce module reste séparé de Route Engine et de NOUA BOOST. Aucune décision d'optimisation ne doit être prise à partir d'une mesure de faible confiance.

## 6. Jalons et portes de validation

### G0 — Faisabilité Android (audit documentaire : résultat partiel, porte non franchie)
- Configuration vérifiée : `minSdk 26`, `targetSdk 35`, `compileSdk 35`, Android 14/API 34 inclus.
- Cycle de vie actuel vérifié : callbacks `ConnectivityManager` limités au premier plan ; aucun `VpnService` ni TUN dans le manifeste ou l'activité.
- Contrainte système confirmée : un seul VPN Android actif par utilisateur/profil. Un `VpnService` NOVA PING ne peut donc pas coexister comme second VPN avec le VPN externe utilisé pour les essais CANDIDATE.
- **Décision d'architecture recommandée pour la version actuelle : option B.** NOVA PING conserve la compatibilité avec le VPN externe utilisé en mode CANDIDATE et n'active pas de second `VpnService`. En conséquence, aucune capture TUN ni observation paquet-par-paquet du trafic CODM ne sera annoncée dans cette configuration.
- Les API Android accessibles sans devenir le VPN actif ne remplacent pas une capture de paquets : `ConnectivityManager.NetworkCallback` informe des changements d'état/capacités réseau, pas des échanges du jeu. `NetworkStatsManager` fournit des statistiques d'usage agrégées par fenêtres/buckets ; l'accès aux statistiques d'autres applications nécessite l'accès spécial `PACKAGE_USAGE_STATS` accordé par l'utilisateur, et ne fournit ni horodatages de chaque paquet, ni destination/ports, ni RTT.
- Les sondes initiées par NOVA PING vers des endpoints contrôlés peuvent continuer à mesurer leurs propres temps de réponse. Elles doivent rester étiquetées comme mesures de ces endpoints, jamais comme RTT CODM.
- Une future option A (NOVA PING remplace temporairement le VPN externe) est une piste distincte, non retenue pour le flux actuel. Elle exigerait un tunnel complet et validé, un avertissement système clair, une autorisation explicite et des tests de routage/fuite avant tout usage. Ce n'est pas une simple fonction d'observation.
- **Critère de sortie G0 pour la version actuelle :** documenter la limite, conserver le VPN externe et les mesures applicatives existantes, ne pas développer de capture TUN concurrente. Une étude séparée d'un tunnel NOVA PING propriétaire nécessitera une décision produit et un plan de test dédiés. Aucun test CODM ne doit être présenté comme mesure RTT réelle sans preuve d'aller-retour et d'attribution.

### G1 — Observation sans payload
- Instrumenter uniquement les métadonnées et les horodatages.
- Tester avec des flux de laboratoire contrôlés, puis avec une application de test.
- Critère : compteurs et direction cohérents, aucune donnée de payload conservée.

### G2 — Classification
- Démontrer l'association de flux au package du jeu lorsque disponible.
- Séparer les flux auxiliaires et inconnus.
- Critère : aucune destination présentée comme serveur de match sans preuve reproductible.

### G3 — Validation RTT
- Commencer avec un endpoint de laboratoire dont le comportement de réponse est contrôlé.
- Vérifier corrélation, pertes, réordonnancement, réémissions et dérive d'horloge.
- Évaluer séparément la faisabilité sur les flux CODM observés.
- Critère : si la corrélation n'est pas démontrable, ne pas publier de ping serveur.

### G4 — Essai CODM réel
- Comparer les résultats à une référence indépendante disponible et documenter ses limites.
- Tester plusieurs parties, cartes, modes et sessions réseau.
- Critère : reproductibilité et attribution démontrées avant toute étiquette « ping réel ».

## 7. Non-objectifs et interdictions

- Ne pas déchiffrer, modifier ou forger le protocole de CODM.
- Ne pas injecter de paquets dans une partie pour provoquer une réponse.
- Ne pas contourner les protections du jeu ou d'Android.
- Ne pas utiliser des endpoints HTTPS publics comme substitut au serveur de match.
- Ne pas promettre une réduction de ping sur la base de la seule observation.
- Ne pas modifier le relais SOCKS5 existant pour lui attribuer artificiellement le rôle d'observateur global.

## 8. Décision

Références Android officielles consultées : [guide VPN Android](https://developer.android.com/develop/connectivity/vpn), [API VpnService](https://developer.android.com/reference/android/net/VpnService), [API NetworkStatsManager](https://developer.android.com/reference/android/app/usage/NetworkStatsManager), [API ConnectivityManager](https://developer.android.com/reference/android/net/ConnectivityManager).


**Décision : conserver le VPN externe comme priorité pour le flux actuel de NOVA PING.** L'option retenue est donc de ne pas lancer un second `VpnService` et de ne pas prétendre capturer le trafic CODM au niveau paquet lorsque le VPN externe est actif.

Les API système restantes permettent le suivi de l'état réseau et, sous accès spécial, des volumes d'usage agrégés ; elles ne donnent pas le RTT de match. Les sondes NOVA PING restent utiles pour caractériser les endpoints qu'elles interrogent, sans être renommées ping CODM.

Un tunnel NOVA PING remplaçant le VPN externe pourra être évalué ultérieurement comme un chantier séparé, uniquement après validation de son routage complet et consentement explicite. Aucun code de service VPN ni capture n'est autorisé dans ce jalon.

Cette version du document est publiée dans une branche dédiée créée depuis le `main` actualisé après la PR #111. Elle ne modifie aucun code applicatif, aucun écran et aucun workflow CI.


## 9. Capacités réellement observables sans TUN — audit complémentaire

Les fichiers applicatifs examinés sur cette branche confirment trois familles de mesures distinctes. Elles peuvent caractériser l'environnement réseau et les propres requêtes de NOVA PING, mais aucune ne constitue une lecture directe du trafic CODM.

### A. État réseau Android

| Source | Donnée réellement disponible | Limite |
|---|---|---|
| `NetworkStabilityTracker` + callbacks `ConnectivityManager` | Disponibilité Wi-Fi, validation Internet Android, changement du transport réseau par défaut, événements horodatés pendant la surveillance | Aucun paquet, aucune destination applicative, aucune latence de match |
| Synchronisation à la reprise au premier plan | État Wi-Fi et transport courant au moment de la reprise | L'heure d'un changement survenu en arrière-plan reste inconnue ; aucune durée de coupure ne doit être inventée |
| `NetworkContext` | Transport, Internet/validation, réseau mesuré, itinérance si déterminable, débits descendant/montant annoncés par Android | Les débits sont des capacités annoncées, pas un débit réellement mesuré ni une garantie de performance en jeu |

La surveillance de stabilité est enregistrée dans le cycle de vie de l'activité : inscription à `onStart()`, désinscription à `onStop()`. Il s'agit donc d'une observation au premier plan, pas d'un moniteur permanent en arrière-plan.

### B. Sondes initiées par NOVA PING

| Source | Mesure défendable | Libellé à conserver |
|---|---|---|
| `HttpsProbe` | Durée de la requête HTTPS jusqu'à la réception du code de réponse, et catégorie d'échec | Temps de réponse HTTPS de l'endpoint |
| `RouteProbe` | Résolution DNS, établissement TCP, négociation TLS, lecture de la première ligne de statut HTTP | Analyse des phases HTTPS vers l'endpoint |
| `PingMetrics` | Médiane, P95 observé, variation absolue moyenne entre échantillons réussis, nombre d'échecs/requêtes | Statistiques des requêtes de contrôle |
| `DiagnosticEngine` | Régularité/variabilité et proportion d'échecs des requêtes HTTPS | Régularité des mesures HTTPS |

**Point de vigilance :** `HttpsProbe` mesure une transaction HTTPS complète depuis l'appel de lecture du code de réponse ; sa durée peut inclure les étapes réseau et le comportement du serveur. `RouteProbe` sépare les phases mais n'est pas un traceroute. Les échecs comptés par `PingMetrics` sont des requêtes HTTPS sans réponse exploitable, pas des paquets IP perdus. Le P95 calculé sur un petit nombre d'échantillons reste descriptif.

### C. Ce qui reste indisponible dans la configuration actuelle

- RTT du serveur de match CODM.
- Perte de paquets du flux CODM.
- Jitter du flux CODM.
- IP/port du serveur de match vérifiés par une preuve reproductible.
- Débit réellement consommé par CODM en temps réel.
- Attribution d'une dégradation à un opérateur, au routeur, au répéteur ou au serveur de jeu.

Aucune donnée de ces catégories ne doit être extrapolée à partir d'une sonde HTTPS, du signalement Android « Internet validé », d'un débit annoncé ou d'un événement Wi-Fi.

### D. Proposition de présentation produit sans TUN

La version actuelle peut présenter un panneau **Observation de la connexion** composé de trois blocs clairement séparés :

1. **État réseau Android** — transport actif, Wi-Fi disponible, Internet validé/non validé, changements observés et périodes où la surveillance était suspendue.
2. **Qualité des endpoints de contrôle** — DNS/TCP/TLS/HTTP, temps de réponse HTTPS, médiane/P95/variation et taux d'échec des requêtes, toujours par destination.
3. **Données de partie CODM** — afficher « Non mesuré par NOVA PING » tant qu'une source de RTT de match fiable n'est pas disponible.

Ne pas fusionner ces trois blocs dans un score appelé « ping CODM ». Un éventuel indicateur synthétique doit être nommé « état de connexion observé » et exposer les sources qui le composent ; il ne doit pas prétendre prédire ou représenter le RTT du match.

### E. Décision de périmètre

Pour le jalon compatible avec un VPN externe, conserver les fonctions de diagnostic existantes et améliorer uniquement leur clarté, leur traçabilité et leur historique. Ne pas ajouter de capture de paquets, de faux compteur de perte CODM ni de calcul RTT supposé. Toute évolution UI ou code doit être proposée dans une branche dédiée et validée séparément avant implémentation.


## 10. Spécification de l'indicateur « État de connexion observé » (sans TUN)

### 10.1 Principe : pas de score universel 0–100

Ne pas calculer un score global prétendant représenter la qualité du réseau de jeu. Les mesures disponibles concernent des objets différents : état Android, transactions HTTPS vers des services déterminés et phases DNS/TCP/TLS/HTTP. Les additionner ou les pondérer donnerait une précision artificielle et pourrait masquer une destination défaillante derrière deux destinations rapides.

L'écran doit donc afficher un **état multidimensionnel**, avec un verdict séparé par source. Aucun de ces états ne doit être appelé « ping CODM », « perte CODM » ou « qualité du serveur de match ».

### 10.2 Ordre de décision de l'état général

L'état général est une synthèse de disponibilité et de suffisance des observations, pas une note de performance :

| Priorité | État affiché | Condition |
|---|---|---|
| 1 | **Réseau non prêt** | Android ne détecte pas de réseau actif, ne déclare pas la capacité Internet, ou ne valide pas l'accès Internet |
| 2 | **Mesure incomplète** | Les sondes n'ont pas assez d'échantillons exploitables ou ont été interrompues |
| 3 | **Anomalies observées** | Au moins une destination présente des échecs répétés, une réponse HTTP inattendue ou une variabilité classée élevée par les règles de diagnostic |
| 4 | **Observations régulières** | Les critères minimaux de réussite sont remplis pour les trois destinations et aucune anomalie définie par les règles courantes n'est observée |
| 5 | **Surveillance suspendue** | L'application est en arrière-plan ; l'état réseau et les événements de cette période ne sont pas observés en continu |

Règles :
- « Observations régulières » signifie uniquement que les contrôles exécutés ont été cohérents ; cela ne garantit pas une bonne expérience en jeu.
- L'état de partie reste explicitement **« RTT CODM non mesuré »** dans tous les cas.
- Une reprise au premier plan doit afficher l'heure de reprise et ne pas reconstruire des événements ou durées manquants.
- Si une destination échoue mais les autres répondent, afficher l'anomalie sur cette destination sans conclure automatiquement à une panne générale.

### 10.3 Fiche de qualité par destination

Pour chaque endpoint, afficher les éléments séparément :

1. **Disponibilité des requêtes** : nombre de réponses HTTP exploitables / nombre de requêtes tentées ; distinguer DNS, TCP, TLS, timeout et statut HTTP.
2. **Temps de réponse HTTPS** : médiane et P95 observé, avec le nombre d'échantillons.
3. **Variation observée** : variation absolue moyenne entre réponses réussies consécutives, en précisant qu'elle exclut les échecs.
4. **Phases de connexion** : médianes DNS, TCP, TLS et délai jusqu'à la ligne de statut HTTP, avec leurs effectifs respectifs.
5. **Contexte** : transport Android, état de validation, heure de mesure et présence éventuelle d'un VPN externe si le système peut l'identifier sans ambiguïté.

Ne jamais fusionner les durées de phases avec la durée totale HTTPS dans une même moyenne. Une phase absente doit être « indisponible », jamais zéro.

### 10.4 Qualité des données avant toute interprétation

- Moins de 6 réponses réussies sur 9 : **échantillon insuffisant** pour le verdict de régularité actuel.
- Une seule réponse réussie ou un seul cycle : ne pas calculer de stabilité inter-cycle.
- P95 calculé sur 9 observations : le libeller **P95 observé (9 échantillons)** ; rappeler qu'il correspond au maximum observé avec cette taille d'échantillon.
- Une requête échouée est un **échec de requête HTTPS**, jamais une perte de paquet IP.
- Les seuils actuels de variabilité et de délai sont des heuristiques internes. Ils doivent être étiquetés « indicatifs », versionnés et validés par des campagnes de mesures avant d'être utilisés pour des recommandations fortes.
- Les seuils DNS/TCP/TLS/HTTP de `DecisionEngine` (200/300/400/500 ms) ne constituent pas des normes universelles et ne permettent pas d'identifier à eux seuls la cause d'un ralentissement.

### 10.5 Règles de recommandation

Une recommandation doit contenir quatre champs visibles ou accessibles :
- **Observation** : ce qui a été effectivement mesuré, avec destination et effectif.
- **Interprétation limitée** : ce que cette observation permet de suspecter, sans désigner un responsable non prouvé.
- **Action de vérification** : test comparatif ou répétition contrôlée, sans changement automatique de DNS/VPN.
- **Confiance** : faible ou modérée selon répétition et cohérence ; aucune confiance élevée tant qu'il n'existe pas de validation indépendante.

Exemples de formulation :
- Correct : « Deux échecs DNS observés vers le point de contrôle Cloudflare ; répéter et comparer une autre destination. »
- Incorrect : « Votre opérateur perd des paquets CODM. »
- Correct : « Le délai HTTP après TLS est élevé sur cet endpoint ; le service distant peut contribuer au délai. »
- Incorrect : « Le serveur CODM est saturé. »

### 10.6 Contrat d'interface proposé

Ordre de lecture de l'écran :

1. **État de connexion observé** — un des états généraux du tableau 10.2.
2. **Réseau Android** — transport, validation Internet, événements récents et statut de surveillance.
3. **Points de contrôle** — trois cartes indépendantes, une par destination, contenant disponibilité, médiane, P95 observé, variation et phases.
4. **Recommandations** — uniquement celles soutenues par des observations répétées.
5. **Partie CODM** — mention fixe « RTT de match non mesuré par NOVA PING dans cette configuration ».

Ne pas afficher de barre de progression « qualité gaming » ou de feu vert global qui pourrait être compris comme une validation du ping en match.

### 10.7 Critères d'acceptation avant implémentation UI

- Chaque valeur affiche sa destination, son protocole, son unité et son nombre d'échantillons.
- Les échecs sont ventilés par cause ; aucune conversion en perte de paquets n'existe.
- Les données réseau Android et les sondes HTTPS restent visuellement distinctes.
- Les résultats incomplets ou interrompus ne peuvent pas produire le verdict « Observations régulières ».
- Les événements survenus en arrière-plan restent explicitement inconnus.
- Le libellé CODM demeure « RTT de match non mesuré ».
- Aucune action automatique ne change le VPN, le DNS ou le réseau actif.
- Les tests unitaires couvrent chaque branche d'état, les échantillons insuffisants, les échecs partiels et les réponses HTTP non-2xx.

**Statut :** spécification de conception uniquement. Aucun score ni composant UI n'est implémenté par cette mise à jour.
