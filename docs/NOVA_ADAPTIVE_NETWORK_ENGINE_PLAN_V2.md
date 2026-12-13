# NOVA PING — Plan d'implémentation Adaptive Network Engine v2

Date : 2026-12-12  
Branche de travail : `plan/nova-adaptive-network-engine-v2`  
Base : `fix/partial-diagnostic-evidence-labels-v1` (PR #57, commit `be14a62c9f5a6cd8ad0013000f8d0a10c93e3bb2`)  
Statut : plan d'architecture et d'audit — aucune modification de `main`.

## 1. Objectif

Faire évoluer NOVA PING vers une optimisation adaptative fondée sur des preuves. Le moteur doit :
1. observer un contexte réseau cohérent ;
2. identifier une cause probable sans surinterpréter les mesures ;
3. sélectionner uniquement une action autorisée, réversible et pertinente ;
4. mesurer le résultat dans des conditions comparables ;
5. conserver l'action seulement si un gain reproductible est démontré ;
6. revenir à l'état précédent ou ne rien faire si le résultat est neutre, négatif ou incertain.

Principe central : **diagnostiquer avant d'agir ; mesurer après l'action ; ne jamais annoncer un gain sans preuve.**

## 2. Audit de l'existant — constats vérifiés

### 2.1 Composants déjà présents à réutiliser
- `PingMetrics.kt` : médiane, P95 observé, variation entre échantillons et pertes.
- `RouteProbe.kt` et modèles associés : phases DNS, connexion TCP, TLS et HTTP sur points de contrôle HTTPS.
- `RouteComparisonEngine.kt` : comparaison de lots HTTPS, sans les assimiler au ping d'un serveur de jeu.
- `RttProbeModels.kt` : types de mesure, tentatives horodatées en temps monotone, statistiques, provenance et lots.
- `AndroidIcmpEchoProbe.kt` : ICMP Echo vers une destination de référence lorsque permis ; ne mesure pas le serveur de match.
- `AndroidTcpConnectProbe.kt` : temps d'établissement TCP, métrique distincte.
- `NetworkEvidenceEngine.kt` et `NetworkEvidenceHistory.kt` : recoupement et historique des mesures de référence.
- `NovaPathIntelligence.kt` : découverte et comparaison de réseaux physiques Wi-Fi/cellulaire avec sélection candidate ; HTTPS ne prouve pas le ping du jeu.
- `DecisionEngine.kt` : recommandations explicables sur anomalies DNS/TCP/TLS/HTTP ; diagnostic, pas moteur d'action adaptative.
- `GameSessionEvidenceCorrelator.kt`, `GameEndpointObservationSession.kt` et adaptateurs multi-jeux : contexte explicite, sans inférer l'identité du serveur ni un RTT de match depuis des métadonnées unidirectionnelles.
- `NovaVpnService.kt`, `VpnDiagnostics.kt`, pont SOCKS5/HEV et politiques de routage : cycle de vie VPN, sélection réseau et diagnostic des sockets ; préserver leurs invariants.

### 2.2 Travaux en cours à ne pas dupliquer
Les PR #53 à #57 portent sur le diagnostic VPN, les comparaisons réseau, l'intégrité des cycles, l'historique partiel et l'exclusion des sessions incomplètes. Les PR #48/#49 portent sur le contrat RTT et le multi-jeux. Les PR #41–#43 portent sur le relais distant/WireGuard. Elles restent distinctes de `main` tant qu'elles ne sont pas fusionnées. Une CI verte n'est ni une fusion ni une validation sur appareil.

### 2.3 Point de vigilance tunnel
L'audit du 10 décembre dans `docs/audit/TUNNEL-ROUTING-SOCKET-DIAGNOSTICS-2026-12-10.md` rapporte un démarrage TUN/HEV, des refus TCP SOCKS5 pendant `Socket.connect()`, un bind réseau non demandé, un chemin DNS SOCKS5 non sollicité et quelques échecs d'envoi UDP. Cela ne justifie pas à lui seul de changer `protect()`, de forcer un réseau ou de conclure à une panne générale. Une expérience contrôlée reste nécessaire.

### 2.4 Incertitudes à lever
- Auditer les modèles et politiques de la branche `feature/adaptive-optimization-engine-v1`.
- Vérifier HEAD, bases, conflits et CI des PR de la chaîne #41–#57.
- Confirmer sur appareil le chemin des sockets amont et le réseau Android réellement utilisé.
- En l'absence de télémétrie autorisée donnant un RTT de match vérifiable, afficher le RTT CODM comme indisponible.

## 3. Architecture cible

Le moteur doit être une couche d'orchestration au-dessus des modules existants, pas un deuxième moteur réseau.

### 3.1 Composants logiques
1. **NetworkContextSnapshot** : transport et identité réseau Android, Internet validé, type de mesure et destination, horodatage monotone, version de configuration, état tunnel et session de jeu explicitement disponible.
2. **NetworkObserver** : collecte les métriques existantes et refuse de mélanger réseaux, cibles ou types de mesure ; distingue ICMP RTT, TCP connect, HTTPS transaction et télémétrie de jeu.
3. **RootCauseAnalyzer** : classe DNS, TCP, TLS/HTTP, instabilité/pertes, congestion locale possible, changement réseau ou données insuffisantes ; fournit preuves, contre-indications et confiance.
4. **OptimizationPolicy** : associe une cause à zéro ou plusieurs actions permises ; choisit `NO_OP` si non actionnable ou confiance insuffisante ; impose seuils, fréquence et rollback.
5. **OptimizationActionExecutor** : exécute seulement les actions déjà supportées ; déclare préconditions, effets attendus, durée, réversibilité et restauration.
6. **ResultValidator** : répète le même plan avant/après, contrôle réseau/cible/sonde/essais/session et retourne `IMPROVED`, `NO_MATERIAL_CHANGE`, `REGRESSED` ou `INCONCLUSIVE`.
7. **OptimizationHistory** : conserve cause, décision, action, préconditions, mesures agrégées et résultat ; aucun contenu de paquets, secret ou IP/port brut de jeu ; historique borné et suppression contrôlée.

### 3.2 Contrat de décision
Entrée : snapshot, analyse, actions disponibles et politique. Sortie : action ou `NO_OP`, justification, confiance, préconditions, plan de mesure et rollback. Aucune action si réseau changé, preuve incomplète, consentement VPN absent ou action non réversible/non autorisée.

## 4. Catalogue initial d'actions

### Actions à faible risque
- `NO_OP` lorsque rien n'est justifié.
- Refaire une mesure cohérente sans modifier le réseau.
- Comparer Wi-Fi et cellulaire avec NOVA PATH puis proposer le candidat à l'utilisateur, sans bascule automatique au premier jalon.
- Vérifier la configuration DNS et comparer la résolution ; changer le résolveur uniquement dans le périmètre de l'application si un bénéfice reproductible est établi.
- Réduire les diagnostics non essentiels pendant le jeu sans altérer ni intercepter le trafic du jeu.

### Actions exclues du premier jalon
- Promettre une baisse du RTT CODM depuis HTTPS ou ICMP public.
- Sondes arbitraires vers IP/ports observés du jeu, scans, injection ou rejeu de paquets.
- Modification silencieuse des routes Android, DNS système, paramètres protégés ou contournement opérateur.
- Déploiement de relais distant avant validation protocole chiffré/authentifié, cycle VPN unique, UDP/TCP, bind/protect et tests de panne.
- Deuxième implémentation concurrente de `NovaPathIntelligence`, `DecisionEngine`, `NetworkEvidenceEngine` ou `NovaVpnService`.

## 5. Jalons

### M0 — Audit et assainissement
Livrables : matrice PR #41–#57 (base/head, fichiers, dépendances, conflits, CI, fusion), inventaire du moteur adaptatif, modules réutilisables et lacunes démontrées. Aucun changement de comportement réseau. Ne pas fusionner automatiquement.

### M1 — Contrats de données et tests purs
Créer uniquement les contrats réellement absents après audit : `NetworkContextSnapshot`, `RootCauseAssessment`, `OptimizationAction`/`OptimizationPreconditions`, `OptimizationDecision`, `OptimizationOutcome`.
Tests : réseaux/cibles différents refusés ; session interrompue inconclusive ; données ou confiance insuffisantes => `NO_OP` ; changement réseau => annulation ; action non réversible/non autorisée => rejet.

### M2 — Analyse de cause racine
Réutiliser `DecisionEngine`, `RouteProbe`, `NetworkEvidenceEngine`, `RttProbeStatistics` et `NovaPathIntelligence`. Tests pour ne pas confondre DNS lent et ping de jeu, ICMP indisponible et Internet indisponible, TLS lent sur une seule destination et panne générale, ni endpoint observé et serveur vérifié.

### M3 — Exécuteur en mode observation
Calculer la décision et l'action hypothétique sans appliquer de modification ; mesurer les faux positifs, les décisions `NO_OP`, la confiance et les raisons de rejet.

### M4 — Première action réversible
Une seule action à la fois, d'abord suggestion Wi-Fi/cellulaire NOVA PATH confirmée par l'utilisateur. Mesure de référence, contrôle du contexte, action explicite, mesure identique, validation, conservation ou restauration.

### M5 — Validation physique
TECNO CK6 Android 14 : Wi-Fi stable/variable, cellulaire, changement/perte réseau, VPN désactivé puis activé, jeu au premier plan avec session marquée. Aucun gain en jeu sans télémétrie vérifiable ou protocole documenté et autorisé.

### M6 — Activation contrôlée
Feature flag désactivé par défaut, consentement explicite, journal agrégé, arrêt/rollback, aucune optimisation automatique si confiance insuffisante.

## 6. Protocole expérimental
Lots appariés sur même appareil, réseau, destination et sonde ; ordre alterné A/B puis B/A ; mêmes essais, timeouts et intervalles ; répétition sur plusieurs sessions/jours ; échecs conservés au dénominateur ; séparation des références publiques et du ping affiché par le jeu ; médiane, P95, jitter, pertes, nombre d'essais et incertitude rapportés. Verdict `INCONCLUSIVE` si conditions non comparables. Définir le seuil utile avant les essais, pas après.

## 7. Critères d'acceptation
- Tests unitaires Android verts et build debug reproductible.
- Aucune permission nouvelle sans justification.
- 100 % des décisions justifiées et traçables.
- Zéro action si preuves insuffisantes/incompatibles.
- Zéro mesure partielle présentée comme gain confirmé.
- Zéro changement réseau non consenti.
- Rollback vérifié pour toute action activée.
- Validation physique avant APK présenté comme optimisé.

## 8. Garde-fous
Toutes les modifications sur branches dédiées ; ne jamais pousser sur `main`. Pas de fusion en chaîne sans vérifier bases/dépendances. Une PR par jalon. Pas de changement de routage dans un commit documentaire. Pas d'APK dite optimisée avant validation tunnel et comparaisons physiques.

## 9. Prochaine action
Terminer M0 : inspecter la branche adaptative, vérifier les PR/CI et produire une matrice de dépendances. Ensuite seulement, créer M1 sans doublonner les modèles existants.

## 10. Audit approfondi du moteur adaptatif existant — 12/12/2026

### 10.1 Code déjà présent
La PR #25 sur `feature/adaptive-optimization-engine-v1` contient `AdaptiveOptimizationEngine.kt`, `AdaptivePathSelectionPolicy.kt`, `RouteExperimentGuard.kt`, `RouteComparisonRepository.kt`, `RouteComparisonEngine.kt`, `NovaBoostEngine.kt`, `MainActivity.kt`, `VpnUnderlayConsistency.kt` et leurs tests.

### 10.2 Capacités à réutiliser
- Décision conservatrice selon état Android et transitions récentes.
- Politique de sélection séparant observation, preuves, rejet candidat et approbation humaine.
- Trois expériences indépendantes favorables avant recommandation ; doublons exclus.
- Refus de cumuler des expériences de candidats, réseaux, transports, profils ou destinations différents.
- Rejet en présence de régression dans les preuves retenues.
- Comparaison DIRECT/CANDIDATE avec lots complets, provenance, réseau, profil, destinations et chronologie contrôlés.
- Guard interrompant la comparaison si réseau physique, transport, VPN ou réseau Android des sondes change.
- Historique local borné à 30 éléments ; tests de persistance et rejet des preuves incomplètes.
- Intégration consultative : aucune route Android appliquée automatiquement ; HTTPS n'est pas assimilé au ping de match.

### 10.3 Limites confirmées
La décision actuelle classe surtout l'état réseau et les transitions ; elle n'est pas une analyse causale du goulot applicatif ou du chemin de jeu. Les mesures HTTPS ne démontrent pas le RTT du match. L'étiquette candidate ne prouve pas l'identité cryptographique du relais. Une demande d'approbation UI ne prouve pas qu'un chemin est appliqué. La validation physique des sockets, VPN et trafic de jeu reste indispensable.

### 10.4 Seuil expérimental
Le `RouteComparisonEngine` exige trois paires DIRECT/CANDIDATE par expérience et la policy exige trois expériences indépendantes favorables : neuf paires comparables, soit 18 lots de mesure, avant demande d'approbation. Le repository recalcule le verdict depuis les lots archivés, limite l'historique à 30 preuves et ne cumule que la séquence récente d'un même contexte. Les mesures sont des checkpoints HTTPS, pas le ping du match.

### 10.5 Dépendances et CI vérifiées
- PR #25 : tête `6ba8a0fb3a58827afe4dae0143e867c644b77576`, CI #902 push et #903 pull_request : success.
- PR #41 : base #25, CI #999 pull_request : success.
- PR #42 : base #41, CI #1006 pull_request : success.
- PR #43 : base #42, CI #1020 push : success ; aucun run pull_request retrouvé ; GitHub a précédemment indiqué `mergeable=false`.
- PR #48/#49 : CI push #1114/#1135 : success ; aucun run pull_request retrouvé. La tête #57 descend de leur historique, sans que cela signifie fusion à main.
- PR #52/#53 : aucun run push/pull_request retrouvé sur les têtes précédemment auditées.
- PR #54 : CI push #1141 success ; aucun run pull_request retrouvé.
- PR #55 : CI pull_request #1143 success.
- PR #56 : aucun run push/pull_request retrouvé sur la tête précédemment interrogée.
- PR #56 et #57 sont des branches sœurs issues de la même base, pas une séquence d'intégration automatique.
- La liste des branches déclencheuses doit être présente sur la branche de base du workflow.

### 10.6 Correction de la fenêtre adaptative
PR #59 et #60 fermées sans fusion après choix de bases inadaptées. PR #61 ouverte en brouillon, base `feature/adaptive-optimization-engine-v1`, tête `1b241ff664cfb584260f2ee7eccc25037490fa49`. Elle corrige l'explication de `windowMillis` et ajoute deux tests ; aucun changement réseau. Au contrôle du 12/12, aucun run CI push ou pull_request n'était visible pour cette tête.

### 10.7 Décision M0 au contrôle initial
M0 partiellement terminé : moteur adaptatif inspecté, modules réutilisables identifiés et dépendances principales relevées. Les CI manquantes, divergences de branches et validations physiques empêchent de clore M0. Aucun deuxième moteur n'est justifié.

### 10.8 Mise à jour de vérification — 12/12/2026, 21:38
- PR #57 est toujours ouverte, en brouillon, non fusionnée ; tête confirmée `be14a62c9f5a6cd8ad0013000f8d0a10c93e3bb2`, base `fix/diagnostic-network-interruption-cycle-integrity-v1`, base SHA `84b3387c86e025617360abe2b7a0d36bda82247d`.
- Android CI #1147 (`push`) et #1148 (`pull_request`) sur la tête exacte #57 : `success`.
- PR #61 est toujours ouverte, en brouillon, non fusionnée ; GitHub la signale `mergeable=true`. Sa tête exacte est `1b241ff664cfb584260f2ee7eccc25037490fa49`.
- Aucun run `push` ni `pull_request` n'a été retrouvé pour la tête #61 lors de ce contrôle. Le statut CI est donc absent/non vérifié, et non vert.
- M0 progresse mais reste partiel : la validation CI de #57 est maintenant acquise ; la CI de #61, la matrice complète des dépendances, les autres têtes sans CI et la validation physique restent des points ouverts.
- Ne pas lancer M1 tant que la correction #61 n'est pas validée et que les contrats présents sur les branches de base n'ont pas été comparés pour éviter les doublons.
- Aucune fusion et aucune modification de `main`.


### 10.9 Cause exacte de l'absence de CI PR #61 — 12/12/2026
Lecture directe de `.github/workflows/android-ci.yml` sur la base de PR #61 (`feature/adaptive-optimization-engine-v1`, blob SHA `8e909a078e869e23428fcbc0fb869c0d634ecfbb`) :
- Le filtre `push.branches` contient `feature/adaptive-optimization-engine-v1`.
- Le filtre `pull_request.branches` ne contient pas `feature/adaptive-optimization-engine-v1`.
- Le workflow déclare `workflow_dispatch`, mais aucun outil d'exécution manuelle de workflow n'est disponible dans la connexion GitHub utilisée pour cet audit.
- Cette configuration explique pourquoi aucun run `pull_request` n'est déclenché pour #61 ; l'absence de run ne doit pas être interprétée comme un échec des tests.
- Ne pas modifier directement la branche de base pour contourner le filtre. Préparer une correction de déclencheur isolée, puis obtenir une exécution CI sur le SHA exact de la correction #61 avant de la déclarer validée.
- La CI de #57 reste confirmée verte : #1147 push et #1148 pull_request. PR #57 demeure ouverte et non fusionnée.


### 10.10 Correction isolée du déclencheur CI — PR #62
- Cause confirmée : sur la base de #61, `.github/workflows/android-ci.yml` ne listait pas `feature/adaptive-optimization-engine-v1` dans `on.pull_request.branches`, bien que la branche soit présente dans `on.push.branches`.
- Branche de correction : `fix/enable-adaptive-base-pull-request-ci-v1`.
- PR #62 : https://github.com/masperonova-del/NOVA-PING-/pull/62
- Tête : `ddf42b1cb97647248c138e2cc406353ad7fdd70c`; base : `feature/adaptive-optimization-engine-v1`.
- Diff vérifié : un seul fichier, `.github/workflows/android-ci.yml`, une ligne ajoutée et une ligne remplacée. Le filtre PR inclut maintenant la branche adaptative.
- Comparaison Git : #62 est en avance d'un commit, sans retard sur sa base ; GitHub indique `mergeable=true` au dernier contrôle.
- #62 reste ouverte, en brouillon et non fusionnée. Son propre événement PR ne peut pas être déclenché par le filtre qu'elle cherche à ajouter avant intégration de cette modification dans la branche de base.
- Étape après intégration autorisée de #62 : mettre à jour la tête de #61 pour provoquer un nouvel événement de synchronisation, puis vérifier une exécution Android CI `pull_request` sur le SHA exact de #61. Ne pas assimiler un run `push` sur la branche de base à la validation de #61.
- Aucune modification de `main`, du code Kotlin, du routage ou du VPN.

### 10.11 Mise à jour après correction du déclencheur CI — 12/12/2026
Cette section remplace les statuts opérationnels précédents des sections 10.6, 10.8, 10.9 et 10.10 lorsque ceux-ci sont désormais dépassés ; les constats historiques restent conservés comme trace d'audit.

- PR #62 a été marquée prête puis fusionnée par squash dans `feature/adaptive-optimization-engine-v1`.
- Commit de fusion : `06ea80b6d91229775cdc5a1abf0377de52049722`.
- La modification reste limitée à `.github/workflows/android-ci.yml` : ajout de `feature/adaptive-optimization-engine-v1` au filtre `pull_request.branches`. Aucun changement Kotlin, VPN ou routage.
- La tête de PR #61 a été synchronisée avec un commit vide de déclenchement, sans modification du contenu fonctionnel. Nouveau SHA exact : `9cb89d05943045abf669e1d47107a00c734fab87`.
- Android CI #1152, événement `pull_request`, sur ce SHA exact : `success`. Le job `build` est terminé avec succès ; compilation debug/release, tests natifs, tests métriques et Android Lint sont verts. Les étapes de signature persistante et d'upload APK installable ont été ignorées par le workflow.
- PR #61 reste ouverte, en brouillon et non fusionnée ; GitHub indique `mergeable=true` au dernier contrôle.
- PR #25 reste ouverte, en brouillon et non fusionnée. Son CI #903 (`pull_request`) sur la tête `6ba8a0fb3a58827afe4dae0143e867c644b77576` est vert.
- PR #57 reste ouverte et non fusionnée ; son CI #1148 (`pull_request`) sur la tête `be14a62c9f5a6cd8ad0013000f8d0a10c93e3bb2` est vert.
- Comparaison des branches : `feature/adaptive-optimization-engine-v1` est descendante de `feature/measurement-repeatability-v1` (60 commits en avance, aucun en retard au contrôle). En revanche, la comparaison avec `fix/diagnostic-network-interruption-cycle-integrity-v1` est divergente : ne pas supposer que la chaîne des PR #41–#57 est intégrée dans l'une ou l'autre branche.
- Le CI vert valide la compilation et les tests automatisés de cette tête, pas le comportement réseau sur appareil, l'identité d'un relais ni le ping réel en match.
- M0 reste partiel : compléter la matrice des branches/PR divergentes et les contrats existants avant M1. Aucune nouvelle architecture parallèle ne doit être créée. Aucune modification de `main` ; aucune validation physique déclarée.

### 10.12 Matrice M0 actualisée — dépendances et contrats — 12/12/2026, 23:17

#### État des PR et CI sur les têtes contrôlées

| PR | Base → tête | SHA tête contrôlé | État GitHub | CI pull_request |
|---|---|---|---|---|
| #25 | measurement-repeatability → adaptive engine | `06ea80b6d91229775cdc5a1abf0377de52049722` | ouverte, brouillon, non fusionnée | run 49024729475 : success |
| #41 | adaptive engine → relay contract | `b365aa055220ba452f061203fc8c353a83f1db9f` | ouverte, brouillon, mergeable=false | run 46909916606 : success |
| #42 | relay contract → WireGuard config | `db63326e65c2ee9fae4f4d37b34489b78c7ebee8` | ouverte, brouillon, mergeable=true | run 46915587965 : success |
| #43 | WireGuard config → exclusive lifecycle | `3c9104a62c664914cf1df2fda657ab03d8781efc` | ouverte, brouillon, mergeable=false | aucun run pull_request retrouvé |
| #57 | diagnostic interruption → diagnostic evidence | `be14a62c9f5a6cd8ad0013000f8d0a10c93e3bb2` | ouverte, brouillon, non fusionnée | run 48987107327 : success |
| #58 | diagnostic evidence → plan documentaire | `6923c91d107a6d8a27297e621d6c84fb101fefb3` | ouverte, brouillon, non fusionnée | aucun run pull_request retrouvé |
| #61 | adaptive engine → fenêtre adaptative | `9cb89d05943045abf669e1d47107a00c734fab87` | ouverte, brouillon, mergeable=true | run 49024755105 : success |

Les runs ci-dessus ont été retrouvés sur les SHA exacts indiqués. Une CI absente n'est ni un succès ni un échec. Les statuts GitHub mergeable sont des instantanés au moment du contrôle.

#### Divergences confirmées

- `feature/nova-relay-contract-v1` → `feature/wireguard-relay-config-v1` : 6 commits en avance, 0 en retard.
- `feature/wireguard-relay-config-v1` → `feature/wireguard-exclusive-lifecycle-v1` : 21 commits en avance, 1 en retard ; statut divergent.
- `feature/adaptive-optimization-engine-v1` → `fix/partial-diagnostic-evidence-labels-v1` : 191 commits en avance, 1 en retard ; statut divergent.
- #41 et #43 sont signalées non fusionnables par GitHub au contrôle. Ne pas fusionner la chaîne #41–#43 sans réconciliation explicite des bases et réexécution des CI sur les têtes finales.

#### Inventaire des contrats déjà repérés sur la branche adaptative

| Besoin conceptuel | Élément existant repéré | Conclusion M0 |
|---|---|---|
| Contexte réseau | `NetworkContext` dans `NetworkContext.kt` | Réutiliser ; ce n'est pas un `NetworkContextSnapshot` horodaté complet. |
| Décision adaptative | `AdaptiveDecision` et `AdaptiveAction` dans `AdaptiveOptimizationEngine.kt` | Éviter un second couple décision/action concurrent. |
| Sélection de chemin | `PathExperimentEvidence`, `PathSelectionDecision`, `PathSelectionAction` dans `AdaptivePathSelectionPolicy.kt` | Réutiliser la politique existante ; clarifier son périmètre avant extension. |
| Comparaison mesurée | `RouteComparisonBatch`, `RouteComparisonResult`, `RouteComparisonVerdict` dans `RouteComparisonEngine.kt` | Réutiliser comme contrat d'expérience DIRECT/CANDIDATE. |
| Instantané réseau de comparaison | `ComparisonNetworkSnapshot` déclaré dans `MainActivity.kt` et consommé par `RouteExperimentGuard` | À extraire éventuellement vers un fichier de modèle pur lors d'un changement ciblé ; ne pas le redéfinir. |
| Recommandation diagnostique | `NetworkRecommendation` et `DecisionEngine` dans `DecisionEngine.kt` ; `BoostAssessment` dans `NovaBoostEngine.kt` | Vérifier le chevauchement avant de créer un `RootCauseAssessment`. |
| Résultat d'action | Aucun contrat générique `OptimizationOutcome` identifié dans les fichiers examinés | Absence non encore prouvée à l'échelle de tout le dépôt ; recherche ciblée nécessaire. |

Les identifiants exacts `NetworkContextSnapshot`, `RootCauseAssessment`, `OptimizationAction`, `OptimizationDecision` et `OptimizationOutcome` n'ont pas été retrouvés dans les fichiers inspectés de la branche adaptative. Cela ne prouve pas leur absence dans toutes les branches ou tous les modules. `NetworkStabilityEvent` est consommé par le moteur, mais sa déclaration n'a pas encore été localisée dans cet inventaire ciblé.

#### Décision M0 révisée

- Les contrats de comparaison et de décision sont déjà largement présents ; ne pas créer un deuxième moteur ni des types concurrents avant l'inventaire complet.
- Le point de dette le plus concret est le placement de `ComparisonNetworkSnapshot` dans `MainActivity.kt`, alors qu'il est consommé par une garde de mesure indépendante de l'interface.
- La branche diagnostic #57 apporte des modules supplémentaires, mais sa relation avec la branche adaptative reste divergente. Ne pas importer sa chaîne entière par fusion aveugle.
- M0 reste **partiel**. Prochaine tâche : localiser la déclaration de `NetworkStabilityEvent`, inventorier les modèles de la branche diagnostic sans les fusionner, puis produire une matrice de correspondance fichier par fichier. M1 ne commence qu'après cette vérification.
- Aucun code Kotlin, routage, VPN, APK ou branche `main` n'a été modifié pendant cet audit.

### 10.13 Inventaire ciblé des modèles de la branche diagnostic #57 — 12/12/2026

Inspection en lecture seule de `fix/partial-diagnostic-evidence-labels-v1`, sans fusion de branche :

| Fichier | Types existants repérés | Sens fonctionnel / limite |
|---|---|---|
| `RttProbeModels.kt` | `RttMeasurementKind`, `RttProbeAttempt`, `RttProbeStatistics`, `RttProbeBatch` | Contrats de mesure RTT/probe, tentatives, statistiques et lots. Ne prouvent pas à eux seuls le RTT d'un match. |
| `NetworkSessionTracking.kt` | `NetworkObservation`, `NetworkSessionIssue`, `ProbeAttemptTrace` | Observation de session réseau et traçabilité des tentatives. |
| `NetworkEvidenceEngine.kt` | `NetworkEvidenceVerdict`, `NetworkEvidenceAssessment` | Évalue la cohérence des preuves ICMP/HTTPS ; ce n'est pas une cause racine applicative. |
| `NetworkEvidenceHistory.kt` | `NetworkEvidenceHistoryEndpoint`, `NetworkEvidenceHistoryEntry`, `NetworkEvidenceEndpointDelta`, `NetworkEvidenceHistoryComparison` | Historique et comparaison des preuves réseau. |
| `DiagnosticEngine.kt` | `StabilityAssessment` | Diagnostic de stabilité fondé sur les mesures disponibles ; pas un contrat générique d'action exécutée. |
| `NovaPathIntelligence.kt` | `PhysicalPathCandidate`, `PhysicalPathScore`, `PhysicalPathComparison` | Compare des chemins physiques Wi-Fi/cellulaire ; ne constitue pas un moteur de routage automatique. |
| `GameSessionEvidenceEngine.kt` | `GameEndpointPhaseObservation`, `GameEndpointEvidence`, `GameEndpointEvidenceLevel` | Corrélation d'observations par phase ; niveau d'évidence, pas garantie de ping serveur réel. |
| `GameSessionEvidenceCorrelator.kt` | `GameSessionWindow`, `GameSessionEvidenceCorrelation`, `GameSessionCorrelationStatus` | Corrélation temporelle des observations de session de jeu. |

#### Correspondance pour M1

- Un futur `RootCauseAssessment` ne doit pas être une simple copie de `NetworkEvidenceAssessment` ou `StabilityAssessment`. Il faudrait démontrer une attribution causale, avec source, confiance, fenêtre et limites explicites.
- Un futur `OptimizationAction` doit être distingué des recommandations textuelles déjà présentes (`NetworkRecommendation`, `AdaptiveAction`, `PathSelectionAction)). Une recommandation n'est pas une action exécutée.
- Un futur `OptimizationOutcome` devrait représenter un résultat mesuré après action, avec état avant/après, contexte comparable, provenance et verdict ; aucun type générique équivalent n'a été identifié dans les fichiers examinés.
- `NetworkContextSnapshot` ne doit pas être ajouté comme doublon sans d'abord décider si `NetworkContext` et `ComparisonNetworkSnapshot` peuvent être consolidés ou adaptés par composition.
- `NetworkStabilityEvent` et `NetworkStabilityEventType` sont consommés par le moteur et le service de surveillance, mais leur déclaration n'a pas été localisée dans les fichiers consultés. Cette localisation reste une tâche M0.

La branche diagnostic contient donc des contrats de mesure, d'évidence, de stabilité, de chemin et de session de jeu réutilisables. Elle ne justifie pas une fusion globale dans la branche adaptative : les branches restent divergentes (191 commits en avance, 1 en retard au contrôle précédent). L'intégration éventuelle devra être sélective, fichier par fichier, avec vérification des dépendances et des tests.

### 10.14 Localisation du tracker et matrice de dépendances finale M0 — 13/12/2026

#### Déclaration de NetworkStabilityEvent retrouvée

- Fichier exact : `app/src/main/java/com/novaping/app/NetworkStabilityTracker.kt`.
- Déclarations : `NetworkStabilityEventType`, `NetworkStabilityEvent`, `NetworkStabilityTracker`.
- SHA du fichier sur `feature/adaptive-optimization-engine-v1` : `24b4624c390e10be35d1ae12517a50d9688d1467`.
- SHA identique sur `fix/partial-diagnostic-evidence-labels-v1` : `24b4624c390e10be35d1ae12517a50d9688d1467`.
- Conclusion : ce contrat est déjà commun aux deux branches ; aucune copie, extraction ou fusion de ce fichier n'est requise.

#### Matrice des dépendances par PR

| PR | Base | Fichiers fonctionnels principaux | Dépendance / risque |
|---|---|---|---|
| #25 | `feature/measurement-repeatability-v1` | `AdaptiveOptimizationEngine`, `AdaptivePathSelectionPolicy`, `RouteComparisonRepository`, `RouteExperimentGuard`, `NovaBoostEngine`, tests | Socle adaptatif ; PR encore ouverte et non fusionnée. |
| #41 | `feature/adaptive-optimization-engine-v1` | `RelayActivationGate.kt`, test associé | Contrat d'activation ; GitHub indique non fusionnable au dernier contrôle. |
| #42 | `feature/nova-relay-contract-v1` | `WireGuardConfigFactory.kt`, test associé | Dépend du contrat #41 ; comparaison de branches en avance de 6 commits, sans retard. |
| #43 | `feature/wireguard-relay-config-v1` | `NovaVpnService.kt`, `WireGuardEngine.kt`, manifeste, politique de démarrage et tests | Branche divergente : 21 commits en avance, 1 en retard ; GitHub indique non fusionnable ; aucun run PR retrouvé sur la tête contrôlée. |
| #57 | `fix/diagnostic-network-interruption-cycle-integrity-v1` | `DiagnosticEngine.kt`, `MainActivity.kt`, tests | Couche de diagnostic, distincte du socle adaptatif ; PR CI précédemment vérifiée verte. |
| #61 | `feature/adaptive-optimization-engine-v1` | `AdaptiveOptimizationEngine.kt` et tests de fenêtre | Correction ciblée ; CI #1152 verte sur sa tête exacte, PR toujours ouverte et en brouillon. |
| #63 | `feature/adaptive-optimization-engine-v1` | Nouveau `ComparisonNetworkSnapshot.kt`, retrait de sa déclaration de `MainActivity.kt` | Extraction structurelle M1 ; aucune modification de comportement. |

#### Cartographie des branches

- #41 est en divergence par rapport à sa base : 4 commits en avance, 1 en retard au contrôle de comparaison.
- #42 est une suite linéaire de #41 : 6 commits en avance, 0 en retard.
- #43 diverge de #42 : 21 commits en avance, 1 en retard.
- #57 est une branche de diagnostic distincte ; sa tête est 5 commits en avance sur sa base.
- `fix/partial-diagnostic-evidence-labels-v1` et `feature/adaptive-optimization-engine-v1` restent divergentes : 191 commits en avance, 1 en retard au contrôle.
- Aucune de ces relations ne signifie que les PR sont fusionnées à `main`. Pas de fusion en chaîne.

#### Démarrage M1 — extraction du contrat de snapshot

PR #63 : https://github.com/masperonova-del/NOVA-PING-/pull/63

- Branche : `feature/adaptive-m1-comparison-snapshot-contract-v1`.
- Base : `feature/adaptive-optimization-engine-v1`, SHA `06ea80b6d91229775cdc5a1abf0377de52049722`.
- Tête : `2946a96b914a2fd8d4cf28d22293fbc60b61a5e4`.
- Diff vérifié : exactement deux fichiers ; nouveau `ComparisonNetworkSnapshot.kt` (17 lignes) et retrait de 8 lignes de déclaration de `MainActivity.kt`.
- Les champs, types et valeurs par défaut du contrat sont conservés. Le type reste un contexte de mesure ; il n'applique ni ne sélectionne de réseau.
- Android CI pull_request #49061014584 a été déclenchée et était en cours au contrôle initial ; ne pas la déclarer verte avant conclusion finale.
- PR #63 ouverte, brouillon, non fusionnée. Aucun changement de `main`.

#### Décision de jalon

L'inventaire M0 des modèles et des dépendances ciblés est désormais effectué. Le contrat de transition réseau est localisé et partagé ; le premier point de couplage UI/modèle est extrait dans une PR M1 dédiée.

Les contrats génériques `OptimizationAction`, `OptimizationDecision` et `RootCauseAssessment` ne sont pas créés : les types existants couvrent déjà des responsabilités proches, avec des périmètres distincts. Ne pas ajouter de façades génériques sans consommateur concret.

Aucun `OptimizationOutcome` générique n'a été identifié dans les fichiers examinés. Sa création est reportée jusqu'à ce qu'un exécuteur d'action réel existe et qu'on puisse définir précisément les états d'exécution, d'échec et de rollback sans prétendre qu'une simple recommandation a été appliquée.

M0 est clôturé pour l'inventaire ciblé et la cartographie des dépendances. Les blocages d'intégration #41/#43 restent des risques d'intégration séparés ; ils ne justifient pas une fusion aveugle. M1 continue par petites PR vérifiables, sans deuxième moteur adaptatif.
