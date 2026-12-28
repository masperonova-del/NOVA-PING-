# NOVA PING — Game Traffic Observer
## Audit technique et critères de conception (v1)

**Base d'audit :** commit `6be4bd932d7c310a7ac47ce7a3954dff406bb1f7`  
**Branche :** `design/game-traffic-observer-audit-v1`  
**Statut :** conception uniquement — aucun service VPN ni moteur RTT ajouté.

## 1. Verdict de l'audit

Le dépôt contient des sondes HTTPS de contrôle, un pont SOCKS5 TCP, un relais SOCKS5 UDP et un résolveur DNS protégé. Il ne contient pas encore de service Android `VpnService`, de TUN actif, de capture des métadonnées des flux du jeu, d'identification vérifiée du serveur de match, ni de calcul RTT attribuable à CODM.

Le manifeste actuel déclare seulement `INTERNET` et `ACCESS_NETWORK_STATE`. Il ne déclare aucun service `android.net.VpnService`.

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
- Préserver le routage normal : pas de changement silencieux de DNS, de route, de VPN externe ou de réseau physique.
- Ne jamais démarrer le service automatiquement sans consentement.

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

### G0 — Faisabilité Android
- Vérifier le niveau SDK, les contraintes Android ciblées et le cycle de vie `VpnService`.
- Définir le traitement du TUN, les routes, DNS et exclusions avant toute implémentation.
- Démontrer qu'une session d'observation ne perturbe pas le VPN externe ni la connectivité normale.
- Critère : prototype de service autorisé, démarrable/arrêtable, sans fuite ni routage inattendu.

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

**Décision : audit et conception validés comme base de travail, implémentation bloquée jusqu'à validation G0.**

La priorité est de prouver qu'une capture Android consentie et non intrusive est réalisable sur les appareils cibles, tout en préservant les VPN/réseaux existants. Ensuite seulement, développer le classificateur et tester la corrélation RTT.

Aucun changement n'est apporté à `main`. Cette branche est basée sur le commit de la PR #111 afin de garder le contexte SOCKS5/DNS auditable ; elle ne fusionne ni ne modifie la PR #111.
