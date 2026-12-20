# NOVA PING API — Cloudflare Worker + D1

## Statut vérifié

Le prototype backend et sa suite de tests sont présents sur cette branche.
Les ressources dédiées Supabase, Cloudflare D1 et Worker ont été créées.
Le Worker est déployé sur workers.dev et son architecture Cloudflare confirme
la liaison D1. Cela confirme le déploiement et la configuration, pas encore le
fonctionnement HTTP de bout en bout.

## Architecture

- Cloudflare Worker : frontière API HTTPS.
- Cloudflare D1 : stockage des sessions, isolé par l'identifiant Supabase vérifié.
- Supabase Auth : identité des utilisateurs web et Android.
- Dashboard web : authentification et accès aux seules sessions du compte.
- Android : synchronisation explicite uniquement ; l'historique local reste la source de vérité.

Les Workers d'autres projets Cloudflare ne sont pas réutilisés.

## Fournisseur d'identité

Le Worker vérifie les jetons Supabase Auth avec Web Crypto natif et les clés
asymétriques ES256 ou RS256 via JWKS. Le Worker n'a pas de dépendance runtime à
`jose` ; cette dépendance reste réservée aux tests et à la génération de jetons.

Variable Worker requise :
- `SUPABASE_URL` : URL du projet Supabase.

La clé active du projet a été vérifiée dans le tableau de bord Supabase :
ECC (P-256), correspondant à ES256. Une ancienne clé HS256 est toujours
marquée comme précédemment utilisée pour vérifier certains jetons non expirés.
Le Worker rejette volontairement les jetons HS256 hérités ; la présence et le
contenu public de la clé active dans JWKS restent à confirmer par un test HTTP.

Le secret JWT hérité a été affiché hors d'un coffre de secrets. Il doit être
considéré comme compromis : planifier sa rotation/révocation avant la mise en
production, après vérification des dépendances et des anciens jetons. Ne pas
révoquer une clé sans plan de transition. Au dernier contrôle, le projet
comptait 0 utilisateur Auth.

Ne jamais placer une clé Supabase `secret` ou `service_role` dans le navigateur
ou l'application Android.

Le Worker contrôle la signature, l'émetteur, l'audience, l'expiration,
l'algorithme et le rôle authentifié via le JWKS public. Le claim `sub` validé
devient l'identifiant propriétaire D1.

## Routes

- `GET /health` : état public du service.
- `POST /v1/sessions` : import authentifié et idempotent.
- `GET /v1/sessions?limit=10&cursor=...` : liste authentifiée et isolée par compte.
- `DELETE /v1/sessions/{sessionId}` : suppression authentifiée et isolée par compte.

Les routes privées exigent `Authorization: Bearer <Supabase access token>`.
CORS repose sur une liste explicite d'origines autorisées.

## Garanties de données

- Requêtes D1 préparées.
- Chaque lecture, écriture et suppression est limitée à l'identité vérifiée.
- Idempotence atomique sur le couple propriétaire/session.
- Même ID et même contenu : idempotent ; contenu différent : conflit 409.
- Corps HTTP limité à 32 Kio.
- Limitation de débit par utilisateur.
- Validation stricte du schéma et de l'interprétation des mesures.
- Aucun contenu de paquet, IP de serveur de match ou identifiant de compte de jeu.
- Un temps de réponse HTTPS n'est jamais présenté comme le ping en partie.

## Infrastructure créée et vérifications

- Supabase : projet dédié `nova-ping`, actif en région `eu-west-1`.
- Clé JWT active : ECC (P-256) / ES256 ; ancienne clé HS256 encore listée comme précédente.
- Cloudflare D1 : `nova-ping-db`, juridiction EU, région primaire EEUR.
- Worker : `https://nova-ping-api.novamaspero28.workers.dev`.
- Liaison Worker-D1 : binding `DB` confirmé par l'API Cloudflare.
- Variables Worker : `SUPABASE_URL` et `ALLOWED_ORIGINS` présentes ; aucune liaison de secret n'a été trouvée.
- CORS actuellement limité à `http://localhost:5173` tant que le domaine final n'est pas choisi.
- Observabilité activée ; persistance des logs/traces désactivée.
- Tables D1 : `sessions`, `api_rate_limits` et `d1_migrations`.
- Suivi des migrations : `0001_initial.sql` enregistré ; lecture distante vérifiée.
- Compteurs D1 lors du dernier contrôle : 0 session, 0 entrée de limitation de débit, 1 migration enregistrée.
- Utilisateurs Supabase Auth lors du dernier contrôle : 0.
- Le schéma initial avait été appliqué directement via l'API D1 ; la table de suivi a ensuite été réconciliée. La commande Wrangler `d1 migrations list` reste à confirmer depuis un environnement CLI.
- L'endpoint `/health`, le JWKS public réel et les routes privées n'ont pas encore été validés par un client HTTP externe.
- Le site statique n'est pas encore déployé.
- Web API CI réussie sur le dernier commit contrôlé ; Android CI échoue séparément sur des symboles Kotlin manquants.

## Développement local

1. Installer Node.js 20+.
2. Dans `web-api/`, exécuter `npm install`.
3. Copier `.dev.vars.example` vers `.dev.vars` et renseigner l'URL Supabase.
4. Vérifier la configuration Wrangler et la base cible avant toute migration distante.
5. Exécuter `npm test`.
6. Exécuter `npm run db:migrate:local`.
7. Exécuter `npm run dev`.

## Étapes restantes avant mise en service

1. Vérifier que le JWKS public contient la clé ES256 dont le `kid` correspond à la clé active Supabase.
2. Tester `/health`, puis les routes privées avec un client HTTP externe et un vrai jeton utilisateur.
3. Planifier la rotation/révocation du secret HS256 hérité exposé, après vérification des dépendances et des anciens jetons.
4. Confirmer l'état des migrations avec `wrangler d1 migrations list`.
5. Choisir le domaine final, puis configurer les URL de redirection Supabase et la liste CORS.
6. Déployer le site et tester inscription, confirmation, connexion, lecture et suppression cloisonnée.
7. Réauditer la version Android active avant d'ajouter une synchronisation explicite.

Aucune modification de `main` et aucune fusion de PR ne sont effectuées par ce travail.
