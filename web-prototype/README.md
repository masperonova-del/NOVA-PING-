# NOVA PING Web Console

Console web responsive complémentaire à l'application Android NOVA PING.

## Fonctionnalités livrées dans cette branche

- Authentification e-mail/mot de passe via Supabase Auth.
- Création de compte, connexion et déconnexion.
- Session navigateur persistante gérée par le SDK Supabase.
- Chargement de l'historique privé depuis l'API Cloudflare Worker.
- Affichage des sessions réellement synchronisées, des checkpoints HTTPS, des médianes de cycle et du transport.
- Suppression d'une session cloud avec confirmation ; l'historique local Android n'est pas touché.
- États non connecté, configuration absente, chargement, vide et erreur.
- Les valeurs de démonstration ont été retirées des indicateurs principaux.

## Configuration

1. Ouvrir `config.js`.
2. Renseigner `SUPABASE_URL` avec l'URL publique du projet Supabase.
3. Renseigner `SUPABASE_PUBLISHABLE_KEY` avec la clé publique `sb_publishable_...`.
4. Renseigner `API_BASE_URL` avec l'URL HTTPS du Worker NOVA PING déployé.
5. Dans Supabase Auth, ajouter l'origine du site à la liste des URL autorisées et configurer l'URL de redirection.
6. Dans Wrangler, ajouter exactement l'origine du site à `ALLOWED_ORIGINS`.

Seules les valeurs publiques sont placées dans `config.js`. Ne jamais y mettre une clé Supabase `secret`, `service_role`, un token Cloudflare ou un secret partagé.

## Développement local

Servir le dossier avec un serveur HTTP local, par exemple :

```bash
python -m http.server 5173
```

Le fichier ouvert directement en `file://` ne fournit pas une origine fiable pour les redirections d'authentification. Le Worker local doit autoriser `http://localhost:5173`.

## Limites restantes

- Aucun projet Supabase n'a été créé pour ce dépôt : les valeurs de configuration sont des placeholders.
- Aucun Worker ni base D1 n'a été créé ou déployé sur Cloudflare.
- L'application Android n'a pas encore de bouton de synchronisation, d'identifiant UUID stable par session ni de flux de connexion Supabase.
- Le navigateur ne crée pas de mesures réseau et ne synchronise pas automatiquement les données.
- Le Decision Engine et Game Intelligence restent en lecture seule et ne fabriquent aucune preuve.
- Les temps affichés sont des réponses HTTPS de checkpoints, jamais le ping d'une partie.

## Règle de confidentialité

La synchronisation devra rester désactivée par défaut et être déclenchée explicitement depuis Android. La suppression cloud n'efface pas les données locales. Les sessions cloud sont isolées par l'identifiant utilisateur vérifié par le Worker.
