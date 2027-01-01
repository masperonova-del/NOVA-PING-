# NOVA PING — Validation physique du trajet TUN → HEV → SOCKS5

## Objectif

Vérifier sur un appareil Android réel que le trafic du jeu sélectionné traverse les frontières instrumentées du tunnel. Ce protocole ne cherche pas à identifier un serveur de match et ne prétend pas mesurer le RTT du match.

## Préconditions

- Utiliser une version de test issue de la branche `fix/gni-tunnel-data-path-evidence-v2`.
- Appareil de référence : TECNO CK6, Android 14.
- Vérifier que CODM est le jeu sélectionné et que le consentement VPN Android est actif.
- Garder le même accès réseau pendant tout l'essai (Wi-Fi ou données mobiles).
- Ne pas modifier les verrous réseau, le DNS, le routage, ni les réglages du tunnel pendant l'essai.
- L'observation d'endpoints reste facultative ; les compteurs de transfert n'en ont pas besoin.

## Séquence de test

1. Fermer puis relancer NOVA PING pour obtenir des compteurs SOCKS5 de processus faciles à comparer.
2. Ouvrir la chronologie GNI et relever les compteurs SOCKS5 initiaux.
3. Démarrer le tunnel du jeu et attendre l'état **HEV actif / prêt**.
4. Relever les compteurs natifs TUN/HEV initiaux et l'heure de début.
5. Ouvrir CODM, rester dans le lobby environ une minute, puis jouer une courte session normale sans changer de réseau.
6. Revenir au lobby, attendre quelques secondes, puis relever à nouveau :
   - compteurs TUN/HEV : lecture, écriture, blocages temporaires et erreurs ;
   - SOCKS5 TCP : connexions, octets copiés, erreurs de copie ;
   - SOCKS5 UDP : datagrammes admis, envois amont, réponses reçues et renvois au client.
7. Arrêter le tunnel normalement et vérifier que l'état final est **stopped** sans blocage de l'interface.
8. Conserver les valeurs avant/après et les éventuels messages d'erreur. Ne pas publier d'adresse IP, de port, de nom DNS ou de clé.

## Critères d'interprétation

- **Activité TUN/HEV :** au moins un compteur de lecture et/ou écriture augmente pendant la session. Une activité bidirectionnelle est attendue si le trafic de jeu est effectivement échangé.
- **Activité SOCKS5 :** les compteurs correspondant au transport utilisé par le jeu augmentent. Le jeu peut privilégier UDP ; l'absence de TCP n'est donc pas automatiquement un échec.
- **Chemin cohérent :** les deltas TUN/HEV et SOCKS5 évoluent pendant les mêmes phases de jeu. Cela renforce la preuve d'activité aux deux frontières, sans corrélation paquet par paquet.
- **Blocages/erreurs :** relever les deltas, ne pas les interpréter isolément comme une panne globale. Un compteur de blocages temporaires peut être transitoire ; des erreurs répétées nécessitent un diagnostic dédié.
- **Aucun delta :** vérifier d'abord que le tunnel est prêt, que CODM est bien l'application sélectionnée et que le test a réellement généré du trafic.

## Ce que ce test ne prouve pas

- La livraison d'un paquet jusqu'au serveur distant ou sa consommation par le jeu.
- L'identité d'un serveur de match CODM.
- Le RTT réel du match ou une amélioration du ping.
- Une supériorité du tunnel par rapport à la connexion directe.

Les compteurs TUN/HEV sont des compteurs natifs cumulatifs avec deltas par intervalle. Les compteurs SOCKS5 sont cumulatifs depuis le démarrage du processus Android. Comparer les deltas de la fenêtre de test, pas les totaux bruts entre deux processus.

## Rapport à transmettre

- Version NOVA PING et état final du tunnel.
- Type de réseau utilisé (Wi-Fi ou données mobiles), sans SSID ni identifiant.
- Valeurs initiales et finales de chaque groupe de compteurs.
- Heure approximative des phases lobby / partie / retour lobby.
- Tout message d'erreur observé.

Masquer toute adresse IP, tout port, tout nom DNS et toute information personnelle avant de partager une capture d'écran.
