# NOVA PING WEB — checklist de mise en service

## 1. Supabase Auth

Créer un projet dédié NOVA PING et configurer :
- Auth par e-mail.
- Confirmation d'adresse e-mail.
- Clé de signature JWT asymétrique ES256 (ou RS256).
- Durée de vie courte des access tokens et rotation des refresh tokens.
- URL de redirection du site dans la liste des URL autorisées.

À récupérer :
- URL publique du projet Supabase.
- Clé publique `sb_publishable_...`.

Ne jamais copier la clé `secret` ou `service_role` dans le site, l'APK ou ce dépôt.

## 2. Cloudflare D1

Dans le compte Cloudflare du projet :
1. Créer une base dédiée nommée `nova-ping-db`.
2. Copier son identifiant UUID.
3. Remplacer `database_id` dans `web-api/wrangler.jsonc`.
4. Vérifier le compte et la région avant toute migration.
5. Appliquer `npm run db:migrate:remote` depuis `web-api/`.

Ne pas réutiliser les Workers d'autres projets.

## 3. Cloudflare Worker

Depuis `web-api/` :
1. Copier `.dev.vars.example` vers `.dev.vars` pour le test local.
2. Renseigner `SUPABASE_URL`.
3. Régler `ALLOWED_ORIGINS` sur l'origine exacte du site.
4. Exécuter `npm install`, `npm run check`, `npm test`.
5. Exécuter `npm run dev` et tester les routes localement.
6. Après validation, déployer avec `npm run deploy`.

## 4. Site web

Dans `web-prototype/config.js`, renseigner :
- `SUPABASE_URL`.
- `SUPABASE_PUBLISHABLE_KEY`.
- `API_BASE_URL`.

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
- Projet Supabase : non créé/configuré.
- D1 : non créé.
- Worker : non déployé.
- Site : non déployé.
- Synchronisation Android : à intégrer après audit de la version active.
