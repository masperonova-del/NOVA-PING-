# NOVA PING WEB — checklist de mise en service

## 1. Supabase Auth

Projet dédié créé : `https://vhrmmtriijhaoxixaafp.supabase.co`.
Clé publique récupérée et configurée dans le prototype web.
À terminer dans Supabase Auth :
- Vérifier/activer la signature JWT asymétrique ES256 (recommandée) ou RS256.
- Vérifier que le JWKS contient la clé publique active.
- Auth par e-mail et confirmation d'adresse e-mail.
- Durée de vie courte des access tokens et rotation des refresh tokens.
- Ajouter l'URL de redirection du site dans la liste des URL autorisées.

À récupérer :
- URL publique du projet Supabase.
- Clé publique `sb_publishable_...`.

Ne jamais copier la clé `secret` ou `service_role` dans le site, l'APK ou ce dépôt.

## 2. Cloudflare D1

Base dédiée créée : `nova-ping-db`, région primaire EEUR, juridiction EU.
Identifiant : `d09e1405-770d-4708-9c3d-5d2d20c1378a`.
Le schéma initial (`sessions`, `api_rate_limits`) a été appliqué et vérifié via l'API D1.
La configuration Wrangler de la branche contient déjà le bon identifiant.
À terminer : réconcilier la table de suivi des migrations Wrangler avec le schéma appliqué directement via l'API, puis continuer avec des migrations versionnées.

Ne pas réutiliser les Workers d'autres projets.

## 3. Cloudflare Worker

Worker déployé : `https://nova-ping-api.novamaspero28.workers.dev`.
Bindings confirmés : D1 `DB`, `SUPABASE_URL`, `ALLOWED_ORIGINS`.
Observabilité activée, sans persistance des logs/traces.
CORS est temporairement limité à `http://localhost:5173`.
À terminer : valider les tests CI, vérifier l'authentification Supabase réelle et ajouter le domaine final du site à la liste CORS avant mise en service publique.

## 4. Site web

Dans `web-prototype/config.js`, renseigner :
- `SUPABASE_URL`.
- `SUPABASE_PUBLISHABLE_KEY`.
- `API_BASE_URL` (déjà configurée sur le Worker déployé).

Ajouter l'origine finale du site dans :
- Supabase Auth > URL Configuration.
- `ALLOWED_ORIGINS` du Worker.

Le site utilise uniquement la clé publique Supabase. Cette clé n'accorde pas d'accès administratif.

## 5. Android

L'intégration Android est une étape séparée :
- connexion utilisateur et gestion sécurisée de session ;
- UUID stable par session historique ;
- écran de consentement et bouton Synchroniser ;
- conversion stricte des champs du stockage local ;
- conservation de l'historique local si l'API échoue ;
- déconnexion et révocation ;
- tests de reprise réseau et de doublons.

Ne pas coder cette étape sur une base Android qui ne correspond pas à la version de développement active. Réauditer le bon commit avant de modifier MainActivity ou le stockage.

## État actuel

- Code Worker : présent.
- Auth JWT côté Worker : présent.
- Site : connexion, inscription, récupération du mot de passe, lecture et suppression de sessions cloud.
- Tests CI : présents.
- Projet Supabase : créé et actif ; configuration de la signature JWT asymétrique encore à confirmer.
- D1 : créée ; schéma initial appliqué.
- Worker : déployé sur workers.dev ; endpoint de santé et comportement authentifié restent à valider depuis un client HTTP externe.
- Site : non déployé ; domaine final et CORS à configurer.
- CI : exécution du commit courant en attente au dernier contrôle.
- Synchronisation Android : à intégrer après audit de la version active.
