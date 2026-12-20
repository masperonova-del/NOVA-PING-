# NOVA PING WEB — checklist de mise en service

## 1. Supabase Auth

Projet dédié créé et actif : `https://vhrmmtriijhaoxixaafp.supabase.co`.
Clé publique publishable configurée dans le prototype web.

Clé de signature JWT active vérifiée dans le tableau de bord :
- Type : ECC (P-256), correspondant à ES256.
- Une ancienne clé HS256 reste listée comme précédemment utilisée pour vérifier certains jetons non expirés.
- Présence de la clé publique ES256 et correspondance du `kid` dans le JWKS : test HTTP restant.

Le secret JWT hérité a été affiché hors d'un coffre de secrets et doit être considéré comme compromis. Préparer sa rotation/révocation avant la mise en production, après vérification des dépendances et des anciens jetons. Ne pas révoquer sans plan de transition. Dernier contrôle : 0 utilisateur Auth dans le projet.

Ne jamais copier une clé `secret` ou `service_role` dans le site, l'APK ou le dépôt.

À terminer :
- Vérifier le JWKS public et le `kid` de la clé active.
- Tester inscription, confirmation d'adresse et connexion.
- Vérifier la durée de vie des access tokens et la rotation des refresh tokens.
- Configurer l'URL de redirection du site dans les URL autorisées.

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
La dernière lecture de configuration Cloudflare confirme :
- Déploiement actif à 100 %.
- Liaison D1 `DB`.
- Variables `SUPABASE_URL` et `ALLOWED_ORIGINS` présentes.
- Aucune liaison de type secret détectée.
- CORS limité à `http://localhost:5173`.

Observabilité activée, persistance des logs/traces désactivée.

À terminer :
- Tester `GET /health` depuis un client HTTP externe.
- Vérifier le JWKS public Supabase et son `kid`.
- Tester les routes authentifiées avec un vrai access token Supabase.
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
- Supabase : projet actif ; clé active ES256 confirmée ; JWKS réel et flux utilisateur restent à tester.
- D1 : schéma présent ; suivi de migration réconcilié ; confirmation Wrangler CLI restante.
- Worker : déploiement actif et liaison D1 confirmés ; test HTTP externe restant.
- Secret HS256 hérité : exposé, à traiter comme compromis et à révoquer de façon coordonnée avant la mise en production.
- Site : non déployé ; domaine final et CORS à configurer.
- Android : aucune synchronisation cloud intégrée.
- Android CI : échec indépendant dans des symboles Kotlin manquants ; à traiter séparément.
- PR #79 : ouverte, en brouillon et non fusionnée.
- Branche `main` : non modifiée.
