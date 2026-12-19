# NOVA PING Web Prototype v0.1

Prototype web statique destiné à explorer une console de supervision complémentaire à l'application Android NOVA PING.

## Contenu

- Vue générale avec indicateurs de démonstration.
- Mesures réseau avec distinction explicite entre checkpoints HTTPS et ping des serveurs de match.
- Historique Direct / Candidate fictif.
- Espace Game Intelligence sans attribution non vérifiée.
- Présentation des conditions de preuve du Decision Engine.
- Navigation interactive et mise en page responsive mobile / ordinateur.

## Lancer localement

Ouvrir `index.html` dans un navigateur moderne. Aucun build, paquet ou serveur backend n'est requis pour cette maquette.

## Limites explicites

- Toutes les valeurs affichées sont fictives et servent uniquement à tester l'interface.
- Aucun test réseau n'est lancé par le navigateur.
- Aucun compte, stockage persistant, API, appareil Android ou serveur de match n'est connecté.
- Le score de confiance illustratif ne provient pas du moteur NOVA PING.
- Les données réelles ne devront être intégrées qu'après audit des contrats API, authentification, modèle de données et règles de confidentialité.

## Suite proposée

1. Auditer les interfaces et formats réellement disponibles dans l'application Android.
2. Consulter `docs/WEB-API-CONTRACT.md`, contrat proposé à partir des données réellement persistées dans Android. La v1 ne couvre que les comparaisons HTTPS locales.
3. Ajouter un adaptateur frontend typé avec états loading / empty / error / stale.
4. Tester les données réelles sans modifier le moteur réseau Android.
5. Ajouter authentification et contrôle d'accès avant toute exposition publique.

## Branche

`prototype/nova-ping-web-v0.1`

Cette branche ne modifie pas `main`.
