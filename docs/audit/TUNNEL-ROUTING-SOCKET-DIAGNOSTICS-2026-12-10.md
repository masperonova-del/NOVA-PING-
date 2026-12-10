# Audit ciblé — tunnel, sockets et réseau sous-jacent

Date : 2026-12-10  
Base auditée : `fix/foreground-game-detection-v2` (HEAD `8856a4ce50392ca3770f740c2bcb15d79b05a37e`)  
Branche d'audit : `audit/tunnel-routing-socket-diagnostics-v1`

## Périmètre

Audit en lecture seule du rapport de tunnel communiqué pendant la session du 9 décembre, puis vérification du code Kotlin concerné. Aucun changement du moteur de routage, aucune modification de `main`, aucun démarrage automatique du VPN et aucune modification de la politique de conservation des endpoints.

## Constats tirés du rapport utilisateur

- HEV s'est terminé normalement (code 0) ; le TUN était établi et le pont SOCKS5 prêt.
- Autorisation VPN présente, aucun événement de révocation et aucun refus `protect()`.
- SOCKS5 TCP CONNECT : 252 connexions établies sur 670 demandes ; 418 échecs classés `connect_refused`.
- DNS SOCKS5 : 0 tentative, 0 succès, 0 échec.
- UDP : 1 077 associations démarrées, 53 085 datagrammes sortants, 48 995 entrants, 15 échecs d'envoi.
- Les sockets TCP/UDP ont été marqués `bypassed_per_app_allowlist` ; `Network.bindSocket()` était `not_requested`.
- HEV a comptabilisé séparément des paquets TCP/UDP ; ces compteurs ne sont pas censés être égaux aux compteurs SOCKS5, car ils mesurent des étapes différentes du chemin.

## Analyse du code

### 1. Absence de refus `protect()` : comportement attendu

`NovaVpnService.startTunnel()` construit une liste d'applications VPN contenant uniquement le package du jeu sélectionné. Le processus NOVA PING reste donc hors du TUN. Les sockets amont du pont SOCKS5 sont créés par NOVA PING ; dans cette configuration, ils n'ont pas à appeler `VpnService.protect()` pour éviter une boucle dans le VPN.

Le chemin `protectSocket()` enregistre alors `bypassed_per_app_allowlist`. Ce compteur n'est pas une erreur et ne signifie pas que les sockets ont été ignorés. Si un réseau précis est sélectionné, le même chemin doit toutefois appeler `Network.bindSocket()` avant la liaison locale/connexion.

### 2. `Network.bindSocket()` non demandé : mode réseau par défaut

Dans `NovaVpnService`, le verrou de réseau est activé seulement si :
- un handle de réseau a été mémorisé par NOVA PATH ; ou
- le Mobile Data Lock est activé.

Quand aucun de ces choix n'est actif, `bindToPreferredMobileNetwork()` enregistre `not_requested` et laisse Android utiliser le réseau par défaut du processus. Ce résultat n'est donc pas, à lui seul, une panne de routage.

En revanche, si l'utilisateur s'attend à ce que le candidat NOVA PATH mémorisé soit appliqué, le rapport indique que cette attente n'est pas démontrée pour cette session. Il faut vérifier que le handle est encore disponible au démarrage, qu'il est consommé une seule fois comme prévu, puis que les sockets amont sont liés au réseau choisi. Le code échoue déjà fermé si un handle explicitement choisi n'est plus disponible.

### 3. Les 418 `connect_refused` : connexions refusées, cause non déterminable

`LocalSocks5Bridge` incrémente le compteur avant `Socket.connect()`, puis classe une `java.net.ConnectException` sous `connect_refused`. Le refus se produit donc pendant la tentative de connexion TCP amont ; il ne s'agit pas d'un refus `protect()`.

Le rapport agrégé ne conserve ni destination ni port distant. Il ne permet donc pas de distinguer un port fermé/refusé par le serveur, un refus produit par le réseau/opérateur ou une destination non joignable. Il serait incorrect de conclure que les 418 refus sont tous des serveurs CODM ou une panne générale du relais. Les 252 succès montrent que des connexions TCP amont ont bien abouti.

### 4. DNS SOCKS5 à 0/0 : fonction non sollicitée pendant cet essai

`ProtectedDnsResolver` est appelé lorsque SOCKS5 reçoit une destination de type nom de domaine. Une destination déjà fournie sous forme d'adresse IP ne déclenche pas ce résolveur. Le compteur 0/0 signifie donc qu'aucune requête n'a été comptabilisée ; il ne démontre ni le succès ni l'échec du DNS.

Les tests unitaires existants couvrent la résolution de noms via un résolveur DNS local injecté pour TCP CONNECT et UDP ASSOCIATE. Une validation sur appareil reste à faire séparément si une requête DNS par nom de domaine est effectivement observée.

### 5. UDP : relais actif, quelques envois échoués

Les associations UDP ont démarré et des datagrammes ont été envoyés et reçus. Les 15 échecs d'envoi doivent être interprétés avec les compteurs de pertes et le contexte réseau d'une nouvelle session. Ils ne suffisent pas à établir un défaut général du relais. Le code protège ou lie le socket amont avant son bind local, et contrôle séparément l'adresse source via un socket de vérification.

## Conclusion

Le rapport ne montre pas de panne globale de HEV, de TUN ou d'authentification SOCKS5. Il met en évidence :
1. un volume important de connexions TCP refusées pendant `Socket.connect()`, sans destination conservée pour en déterminer la cause ;
2. l'absence d'activation démontrée d'un verrou réseau NOVA PATH pendant cette session ;
3. un chemin DNS non exercé par les requêtes observées ;
4. un relais UDP actif avec quelques échecs d'envoi.

Aucune modification de routage n'est justifiée sur la seule base de ce rapport. Changer la politique `protect()`, forcer `Network.bindSocket()` sans sélection explicite, ou traiter tous les `connect_refused` comme une panne serait risqué.

## Vérifications recommandées pour le prochain essai contrôlé

1. Avant démarrage, refaire une comparaison NOVA PATH et vérifier qu'un candidat admissible est bien mémorisé.
2. Démarrer le tunnel sans changer de réseau, puis contrôler que le rapport indique des sockets liés au réseau sélectionné (et non `not_requested`).
3. Vérifier le transport physique réellement sélectionné dans le statut du tunnel.
4. Pendant un essai de jeu normal, comparer les compteurs TCP/UDP avant et après, sans assimiler les endpoints observés à des serveurs de match confirmés.
5. Conserver uniquement les catégories agrégées d'erreurs ; ne pas ajouter de journalisation des IP, ports, domaines ou contenus de paquets.
6. Ne lancer un test DNS par nom de domaine que comme test technique distinct, explicitement identifié comme tel.

## Fichiers examinés

- `NovaVpnService.kt`
- `LocalSocks5Bridge.kt`
- `LocalSocks5UdpRelay.kt`
- `ProtectedDnsResolver.kt`
- `VpnRoutingPolicy.kt`
- `VpnDiagnostics.kt`
- `NovaPathIntelligence.kt`
- Tests unitaires du pont SOCKS5 TCP/UDP, du routage VPN et de NOVA PATH
