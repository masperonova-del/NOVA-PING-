# NOVA PING Web API — contrat proposé v1

## Statut

Contrat de conception uniquement. Aucun serveur API n'est actuellement déclaré ou déployé dans le dépôt. Le navigateur ne doit pas appeler une URL supposée. L'intégration reste désactivée tant que l'API, l'authentification et l'envoi volontaire Android ne sont pas implémentés et testés.

## Constat d'audit de la base Android

- L'application utilise actuellement les permissions Android INTERNET et ACCESS_NETWORK_STATE.
- Les comparaisons HTTPS terminées sont enregistrées dans SharedPreferences, clé nova_ping_history/sessions.
- Le stockage local conserve au maximum dix comparaisons.
- Chaque session stockée contient timestamp, game, network et targets.
- Chaque cible stocke name, medianMs, p95Ms, variationMs, lostRequests, totalRequests, cycleMedians et failureCategories.
- Les résultats du Route Engine sont affichés à l'écran mais ne sont pas inclus dans l'historique persisté inspecté.
- Les événements du moniteur Wi-Fi sont temporaires et limités à la session d'activité.
- Le catalogue de jeux indique NOT_VERIFIED pour les destinations de match.
- Aucun flux d'authentification, de compte ou de synchronisation web n'a été trouvé dans le manifeste ou les fichiers audités.

## Principes obligatoires

1. Synchronisation désactivée par défaut ; l'utilisateur l'active explicitement.
2. Envoi déclenché par une action visible de l'utilisateur, jamais en arrière-plan silencieux.
3. TLS obligatoire ; jetons d'accès courts ; aucun secret intégré dans le frontend.
4. Isolation stricte des données par compte côté serveur.
5. Identifiant de session idempotent généré côté Android avant l'envoi.
6. Limites de taille, validation stricte des champs et limitation de débit.
7. Possibilité de révoquer la connexion et de supprimer les données cloud.
8. Ne pas collecter les contenus de paquets, identifiants de compte de jeu, adresses IP de serveurs de match ou données personnelles non nécessaires.
9. Les valeurs restent étiquetées comme temps de réponse HTTPS vers des points de contrôle, jamais comme ping de partie.
10. Ne pas envoyer les événements temporaires du moniteur Wi-Fi ni les phases Route Engine avant que leur stockage, leur format et leur consentement soient conçus séparément.

## Endpoints proposés

### POST /v1/sessions

Importe une session de comparaison locale explicitement sélectionnée par l'utilisateur.

Headers:
- Authorization: Bearer <access_token>
- Content-Type: application/json
- Idempotency-Key: <session_id>

Corps proposé:

```json
{
  "schemaVersion": 1,
  "sessionId": "uuid",
  "capturedAt": "2026-12-19T14:00:00Z",
  "game": {
    "id": "codm",
    "displayName": "Call of Duty: Mobile",
    "serverEvidence": "NOT_VERIFIED"
  },
  "network": {
    "transport": "WIFI"
  },
  "measurement": {
    "method": "HTTPS_CONTROL_ENDPOINT",
    "interpretation": "CONTROL_ENDPOINT_RESPONSE_TIME_NOT_GAME_PING"
  },
  "targets": [
    {
      "id": "google_connectivity",
      "medianMs": 42,
      "p95ObservedMs": 61,
      "meanAbsoluteVariationMs": 5,
      "failedRequests": 0,
      "attemptedRequests": 9,
      "cycleMediansMs": [40, 43, 42],
      "failureCategories": {}
    }
  ]
}
```

Les valeurs de cet exemple sont illustratives. Le client Android doit convertir les valeurs réellement présentes dans son historique ; il ne doit pas fabriquer les champs absents. Les noms de cibles sont convertis vers des identifiants stables côté client, sans URL complète ni paramètres de requête.

Réponse attendue: 201 Created pour une nouvelle session, 200 OK si la même clé idempotente a déjà été acceptée. Une répétition avec le même sessionId et un contenu différent doit être rejetée.

### GET /v1/sessions?limit=10&cursor=<opaque>

Retourne uniquement les sessions du compte authentifié. Maximum recommandé: 10 par page au départ.

### DELETE /v1/sessions/{sessionId}

Supprime une session cloud appartenant au compte authentifié. Retourne 404 pour une ressource inexistante ou non accessible, sans révéler son propriétaire.

## Modèle de données

- Les dates sont normalisées en UTC ISO 8601.
- transport est l'une des valeurs WIFI, CELLULAR, VPN, ETHERNET, OTHER, NONE ou UNKNOWN.
- failedRequests est un compte d'échecs de requêtes HTTPS, pas une perte de paquets IP.
- p95ObservedMs est un percentile observé selon l'algorithme Android existant ; avec neuf échantillons, il peut être le maximum observé.
- meanAbsoluteVariationMs conserve la définition actuelle de variation moyenne des différences absolues successives.
- Les phases DNS/TCP/TLS/HTTP ne sont pas incluses dans v1 tant qu'elles ne sont pas persistées dans Android.
- Les verdicts de comparaison Direct/Candidate ne sont pas inclus : le stockage audité ne contient pas ce modèle de session.

## États UI requis

- Non connecté : aucun appel réseau.
- Connexion en cours : chargement explicite.
- Connecté, aucune session : état vide.
- Synchronisation en cours : progression et possibilité d'annuler avant envoi.
- Synchronisé : date et nombre de sessions envoyées.
- Erreur : message exploitable, aucune perte de l'historique local.
- Accès révoqué : arrêt de toute synchronisation.

## Critères d'acceptation

- Sans jeton valide, aucune session privée n'est lisible.
- Un compte ne peut jamais lire, modifier ou supprimer les sessions d'un autre compte.
- Le rejeu d'une même session ne crée pas de doublon.
- Les valeurs absentes restent nulles ou absentes ; elles ne sont pas remplacées par zéro.
- L'échec d'une synchronisation ne modifie pas l'historique local.
- La suppression cloud n'efface pas l'historique local sans action distincte de l'utilisateur.
- Les tests couvrent authentification, autorisation, validation, idempotence, limites, pagination et révocation.

## Étapes avant activation

1. Choisir et déployer le backend (par exemple Cloudflare Workers avec une base persistante).
2. Implémenter l'authentification et l'isolation des comptes.
3. Ajouter dans Android un écran de consentement et un export/sync explicite.
4. Ajouter un identifiant UUID stable à chaque session locale.
5. Tester les migrations et les anciens historiques sans casser les versions déjà installées.
6. Remplacer les données de démonstration du dashboard par les états réels de l'API, sans valeur de repli fictive.
