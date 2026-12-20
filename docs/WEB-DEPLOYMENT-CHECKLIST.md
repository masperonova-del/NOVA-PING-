# NOVA PING WEB — checklist de mise en service

## 1. Supabase Auth

Projet dédié créé et actif : `https://vhrmmtriijhaoxixaafp.supabase.co`.
Clé publique publishable configurée dans le prototype web.

À confirmer dans Supabase Auth :
- Algorithme de la clé JWT active : ES256 ou RS256.
- Présence de la clé publique active dans JWKS.
- Authentification e-mail et confirmation d'adresse.
- Durée de vie adaptée des access tokens et rotation des refresh tokens.
- URL de redirection du site dans les URL autorisées.

Ne jamais copier une clé `secret` ou `service_role` dans le site, l'APK ou le dépôt.

## 2. Cloudflare D1

Base dédiée créée : `nova-ping-db`, région primaire EEUR, juridiction EU.
Le schéma `sessions` et `api_rate_limits` a été appliqué et vérifié.
La table `d1_migrations` existe et contient `0001_initial.sql`.
Dernière lecture distante : 1 migration enregistrée, 0 session, 0 entrée de limitation de débit.

À confirmer depuis un environnement CLI : `wrangler d1 migrations list`.
Ne pas relancer une migration non idempotente ni modifier le schéma sans vérifier
l'état distant et la base cible.

## 3. Cloudflare Worker

Worker déployé : `https://nova-ping-api.novamaspero28.workers.dev`.
Liaison D1 `DB` et variables `SUPABASE_URL`, `ALLOWED_ORIGINS` configurées.
Le diagramme Cloudflare confirme le déploiement actif, le sous-domaine workers.dev
et la liaison à D1. Cela ne remplace pas un test HTTP fonctionnel.
Observabilité activée, persistance des logs/traces désactivée.
CORS limité à `http://localhost:5173`.

À terminer :
- Tester `GET /health` depuis un client HTTP externe.
- Tester les routes authentifiées avec un vrai access token Supabase.
- Confirmer l'algorithme JWT actif avant de déclarer l'authentification opérationnelle.
- Ajouter le domaine final à la liste CORS après son choix.

## 4. Site web

Le fichier `web-prototype/config.js` contient déjà :
- URL du projet Supabase.
- Clé publique publishable uniquement.
- URL du Worker déployé.

Le site statique n'est pas encore déployé.
Ajouter l'origine finale du site dans Supabase Auth > URL Configuration
et dans `ALLOWED_ORIGINS` du Worker.
La clé publishable ne confère pas d'accès administratif.

## 5. Android

L'intégration Android reste une étape séparée :
- connexion utilisateur et gestion sécurisée de session ;
- UUID stable par session historique ;
- consentement explicite et bouton Synchroniser ;
- conversion stricte des champs réellement persistés ;
- conservation de l'historique local si l'API échoue ;
- déconnexion et révocation ;
- tests de reprise réseau et de doublons.

Réauditer la version Android active avant toute modification de MainActivity ou du stockage.
Ne pas intégrer la synchronisation tant que l'API et l'identité n'ont pas été validées.

## État de validation

- Code Worker et tests : présents dans la branche de prototype.
- Web API CI : réussi sur le dernier commit contrôlé.
- Supabase : projet dédié actif ; algorithme JWT actif encore à confirmer.
- D1 : schéma présent ; suivi de migration réconcilié ; confirmation Wrangler CLI restante.
- Worker : déploiement et liaison D1 confirmés par Cloudflare ; test HTTP externe restant.
- Site : non déployé ; domaine final et CORS à configurer.
- Android : aucune synchronisation cloud intégrée.
- Android CI : échec indépendant dans des symboles Kotlin manquants ; à traiter séparément.
- PR #79 : ouverte, en brouillon et non fusionnée.
- Branche `main` : non modifiée.
