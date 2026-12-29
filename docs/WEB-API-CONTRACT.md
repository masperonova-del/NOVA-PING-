# NOVA PING Web API — contrat v1 implémenté

## Statut

Le Worker API, le schéma D1, l'authentification Supabase JWT, les contrôles de validation,
le contrôle de débit et les tests sont présents dans la branche
`prototype/nova-ping-web-v0.1`.

Aucune ressource Cloudflare n'a été créée et aucun service n'a été déployé. Les paramètres
Supabase et l'identifiant D1 sont encore des placeholders. La synchronisation Android
n'est pas encore intégrée.

## Source de vérité Android

Audit de la base Android présente sur la branche :
- Les comparaisons HTTPS sont stockées localement dans SharedPreferences.
- Le stockage local conserve au maximum dix comparaisons.
- Une session contient timestamp, game, network et targets.
- Une cible contient name, medianMs, p95Ms, variationMs, lostRequests, totalRequests,
  cycleMedians et failureCategories.
- Les résultats Route Engine détaillés ne sont pas persistés dans l'historique inspecté.
- Les événements Wi-Fi restent temporaires.
- Les destinations de match sont marquées NOT_VERIFIED.
- Aucun flux de compte ni de synchronisation cloud n'est présent dans ce modèle.

Le client Android devra générer un UUID stable pour chaque session avant son envoi et
convertir uniquement les champs réellement disponibles. Les champs absents ne doivent
jamais être remplacés par zéro ou par des valeurs inventées.

## Authentification

- Fournisseur : Supabase Auth.
- JWT acceptés : signatures asymétriques ES256 ou RS256.
- Vérification côté Worker via le JWKS public du projet.
- Claims contrôlés : signature, issuer, audience `authenticated`, expiration, algorithme,
  rôle `authenticated` et sujet `sub`.
- `sub` devient l'identifiant propriétaire côté D1.
- Aucun identifiant de propriétaire fourni par le client n'est accepté.
- Les clés partagées HS256 héritées ne sont pas acceptées.
- Les clés de service et secrets Supabase ne sont jamais exposés au navigateur ou à Android.

La rotation/révocation d'une clé de signature suit le délai de rafraîchissement du JWKS ;
les tokens doivent avoir une durée de vie courte.

## Endpoints

### GET /health

Retourne l'état public du service et sa version API. N'expose aucune donnée utilisateur.

### POST /v1/sessions

Importe une session choisie explicitement par l'utilisateur.

Headers :
- `Authorization: Bearer <Supabase access token>`
- `Content-Type: application/json`
- `Idempotency-Key: <sessionId>`

Comportement :
- 201 : nouvelle session créée.
- 200 : même session et même contenu déjà importés.
- 400 : JSON ou clé idempotente invalide.
- 401 : jeton absent ou invalide.
- 409 : conflit si un même identifiant arrive avec un contenu différent.
- 413 : corps supérieur à 32 Ko.
- 422 : structure ou interprétation de mesure invalide.
- 429 : limite de 60 requêtes/minute/compte dépassée.
- 503 : configuration de stockage ou d'identité absente.

### GET /v1/sessions?limit=10&cursor=<opaque>

Retourne uniquement les sessions du compte authentifié. Pagination limitée à dix
sessions par page. Le curseur est validé côté serveur.

### DELETE /v1/sessions/{sessionId}

Supprime uniquement une session appartenant au compte authentifié. Une ressource
absente ou appartenant à un autre compte retourne 404.

## Modèle et interprétation

- `capturedAt` : date ISO 8601.
- `network.transport` : WIFI, CELLULAR, VPN, ETHERNET, OTHER, NONE ou UNKNOWN.
- `measurement.method` : HTTPS_CONTROL_ENDPOINT.
- `measurement.interpretation` : CONTROL_ENDPOINT_RESPONSE_TIME_NOT_GAME_PING.
- `failedRequests` compte les échecs de requêtes HTTPS ; ce n'est pas une perte de paquets IP.
- `p95ObservedMs` conserve la définition du P95 observé par Android.
- Les phases DNS/TCP/TLS/HTTP, verdicts Direct/Candidate et données de serveurs de match
  ne sont pas ajoutés tant qu'ils ne sont pas réellement persistés et vérifiés côté Android.

## Sécurité

- Requêtes D1 préparées.
- Isolation par `owner_id` dérivé du JWT vérifié.
- Idempotence atomique sur (owner_id, session_id).
- Limite du corps en lecture streaming : 32 Ko.
- Limitation de débit : 60 requêtes/minute/compte.
- CORS par liste blanche exacte.
- En-têtes no-store et nosniff.
- Aucun contenu de paquets, IP de serveur de match ou identifiant de compte de jeu.
- Suppression cloud indépendante de l'historique local.

## États du site

- Configuration absente : aucun accès cloud et aucun chiffre fictif présenté comme réel.
- Non connecté : aucune donnée privée affichée.
- Connecté : chargement des sessions du compte.
- Vide : aucun historique cloud.
- Erreur API : message exploitable.
- Suppression : confirmation explicite avant l'action.

## Tests CI

Le workflow `.github/workflows/web-api-ci.yml` exécute :
- contrôle syntaxique du Worker, des tests et du client web ;
- tests JWT et rejet des tokens invalides ;
- vérification du rôle et de l'audience ;
- isolation entre deux comptes ;
- idempotence et conflits ;
- validation de l'interprétation HTTPS ;
- CORS et suppression cloisonnée ;
- pagination invalide.

## Avant mise en production

1. Créer/configurer le projet Supabase et ses clés asymétriques.
2. Créer une base D1 dédiée NOVA PING et remplacer le placeholder Wrangler.
3. Configurer les variables d'environnement et les origines autorisées.
4. Appliquer la migration distante après vérification du compte et de la base cible.
5. Déployer Worker et site après tests et validation.
6. Intégrer la connexion et la synchronisation explicite dans la version Android active.
7. Tester la migration d'anciens historiques et vérifier que l'échec cloud ne modifie jamais
   l'historique local.

Aucun déploiement ni changement de `main` n'est autorisé par cette branche.
