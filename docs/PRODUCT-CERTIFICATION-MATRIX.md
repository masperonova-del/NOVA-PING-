# NOVA PING — Matrice de certification produit

Dernière revue du code : **26 décembre 2026**  
Branche examinée : `ui/premium-dashboard-compact-v1`  
Version Android déclarée : **1.23.0-dev** (versionCode 37)  
Protocole d'essais physiques : [DEVICE-NETWORK-CERTIFICATION-PROTOCOL.md](DEVICE-NETWORK-CERTIFICATION-PROTOCOL.md)

## Comment lire cette matrice

- **Présent dans le code** : une implémentation identifiable existe. Cela ne certifie pas son comportement sur appareil.
- **Couvert automatiquement** : des tests ou contrôles CI existent. Cela ne remplace pas une validation Android réelle.
- **Validation appareil requise** : le comportement dépend du système Android, du fabricant, du réseau, d'un jeu ou d'un serveur distant.
- **Non démontré** : le projet ne doit pas présenter cette capacité comme acquise.

## Mesure et intelligence réseau

| Capacité | Présence dans le code | Couverture automatisée | Validation / limite restante |
|---|---|---|---|
| Diagnostic HTTPS public | Implémenté | Tests statistiques et CI | Mesure de service de contrôle, pas ping de jeu. Tester les conditions réelles et les interruptions. |
| Statistiques médiane / P95 observé / variation | Implémentées | Tests unitaires | Le P95 dépend fortement de la taille d'échantillon ; afficher le nombre de tentatives et réussites. |
| Route Engine DNS / TCP / TLS / HTTP | Implémenté | Tests et CI | Mesure vers des hôtes de contrôle ; pas un traceroute complet ni un RTT de serveur de match. |
| Comparaison DIRECT / CANDIDATE | Capture et règles de comparaison implémentées | Tests de comparabilité | Exige trois paires, même réseau physique et mêmes destinations ; validation appareil et réseau nécessaire. |
| Registre de preuves Game Intelligence | Modèles et validation de provenance présents | Tests de modèle | Aucun serveur de match ne doit être déclaré vérifié sans preuve indépendante, datée et admissible. |
| Observation d'endpoints du jeu | Collecteur HEV de métadonnées présent, opt-in séparé et désactivé par défaut | Tests natifs/Kotlin et contrôles ABI dans CI | Vérifier l'isolation du package sélectionné et la continuité du tunnel sur appareil. Une observation n'identifie pas à elle seule un serveur de match. |
| RTT / perte de paquets du serveur de match | Non démontré par les observations actuelles | Sans objet | Nécessite une méthode de mesure distincte, autorisée et validée vers un endpoint de match confirmé. |

## Tunnel et réseau Android

| Capacité | Présence dans le code | Couverture automatisée | Validation / limite restante |
|---|---|---|---|
| VPN Android par application / HEV | Implémentation présente | Build natif, tests et CI | Essais réels requis sur Wi-Fi et données mobiles, avec jeux sélectionnés, interruptions et reprise. |
| Protection des sockets / cohérence underlay | Garde-fous présents | Tests ciblés à confirmer dans la suite CI courante | Vérifier les cas de bascule réseau, l'absence de boucle VPN et la restauration de connectivité sur appareils. |
| Wi-Fi Lock | Fonction et contrôles présents | Tests ciblés à confirmer | Vérifier identité du réseau, reconnexion au même Wi-Fi, changement de BSSID et comportement OEM. |
| Mobile Data Lock | Fonction et contrôles présents | Tests ciblés à confirmer | Vérifier permission, SIM/réseau actif, bascule Wi-Fi/mobile et comportement OEM. |
| WireGuard | Backend, identité client et écran de configuration présents | Compilation et tests disponibles dans le dépôt | Backend UP ne vaut pas handshake distant. Nécessite serveur pair configuré, handshake confirmé et test de trafic réel. |
| NOVA BOOST automatique | Non implémenté comme optimisation de routage active | Tests de la couche consultative | Le moteur actuel recommande/observe ; aucun gain de ping en jeu ne peut être revendiqué. |

## Expérience et publication

| Domaine | État observé | Critère de sortie |
|---|---|---|
| Interface principale | Refonte compacte en cours dans PR #94 | Revue sur l'écran réel, tailles différentes, contraste, textes longs et navigation complète. |
| Écrans techniques | Riches mais denses | États compréhensibles, détails experts accessibles, erreurs et actions avec retours explicites. |
| Documentation | Historique README ancien ; roadmap et documents spécialisés à réconcilier | README, roadmap et matrice décrivent la même version et le même état de preuve. |
| CI | Tests natifs/Kotlin, lint et builds présents | Déclencheurs push et pull_request couvrent les branches réellement utilisées ; PR vérifiée au vert. |
| APK Debug | Artefact de test CI | Installation et tests sur appareil ; ne pas présenter comme version publique. |
| Release publique | Non certifiée par cette revue | Signature de distribution, vérification du certificat, tests multi-appareils, confidentialité et procédure de publication. |

## Conditions minimales avant une annonce produit

1. Chaque métrique affiche son protocole, sa destination, son échantillon et ses limites.
2. Aucun checkpoint HTTPS n'est présenté comme ping de match.
3. Aucun endpoint observé n'est présenté comme serveur de match vérifié sans preuve indépendante.
4. Les parcours HEV, Wi-Fi Lock, Mobile Data Lock et WireGuard sont testés sur des appareils et réseaux documentés.
5. Les comparaisons DIRECT / CANDIDATE sont répétables et ne mélangent pas des réseaux physiques différents.
6. Les tests CI sont verts sur la PR cible et l'APK de distribution est signé avec le certificat prévu.
7. Les écrans principaux et les erreurs critiques sont validés sur appareil réel.

## Journal de certification

Aucune validation physique nouvelle n'est déclarée par cette revue de code. Ajouter pour chaque essai : date, modèle/appareil, version Android, version NOVA PING, transport, jeu, scénario, identifiant de session, résultat attendu, résultat observé et lien vers le rapport. Ne jamais remplacer un essai absent par une supposition issue du code ou de la CI.
