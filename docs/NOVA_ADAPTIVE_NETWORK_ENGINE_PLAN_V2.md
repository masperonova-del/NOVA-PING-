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
- `RouteProbe.kt` et les modèles associés : phases DNS, connexion TCP, TLS et HTTP sur des points de contrôle HTTPS.
- `RouteComparisonEngine.kt` : comparaison de lots HTTPS avec avertissement explicite que ces temps ne sont pas le ping d'un serveur de jeu.
- `RttProbeModels.kt` : types de mesure, tentatives horodatées en temps monotone, statistiques, provenance et lots.
- `AndroidIcmpEchoProbe.kt` : mesure ICMP Echo vers une destination de référence lorsque le système l'autorise ; elle ne mesure pas le serveur de match.
- `AndroidTcpConnectProbe.kt` : temps d'établissement TCP, à conserver comme métrique distincte.
- `NetworkEvidenceEngine.kt` et `NetworkEvidenceHistory.kt` : recoupement et historique des mesures de référence.
- `NovaPathIntelligence.kt` : découverte et comparaison de réseaux physiques Wi-Fi/cellulaire avec sélection candidate ; ses temps HTTPS ne prouvent pas une amélioration du ping du jeu.
- `DecisionEngine.kt` : recommandations explicables sur les anomalies DNS/TCP/TLS/HTTP ; c'est un diagnostic, pas encore un moteur d'action adaptative.
- `GameSessionEvidenceCorrelator.kt`, `GameEndpointObservationSession.kt` et adaptateurs multi-jeux : contexte de session explicitement marqué, sans inférer l'identité du serveur ni calculer un RTT de match à partir de métadonnées unidirectionnelles.
- `NovaVpnService.kt`, `VpnDiagnostics.kt`, pont SOCKS5/HEV et politiques de routage : cycle de vie VPN, sélection du réseau et diagnostic des sockets ; toute évolution doit préserver leurs invariants.

### 2.2 Travaux en cours à ne pas dupliquer

Les PR récentes sont ouvertes en brouillon et s'appuient sur des branches de base successives :

- #53 : diagnostic des étapes de démarrage VPN.
- #54 : garde-fou contre les comparaisons de réseaux différents.
- #55 : intégrité des cycles HTTPS interrompus et changements de réseau.
- #56 : conservation de l'historique partiel après erreur.
- #57 : exclusion des sessions incomplètes des classements et classifications.
- #48 : contrat de mesure RTT, ICMP/TCP de référence et corrélation de session.
- #49 : généralisation multi-jeux.
- #41–#43 : contrat de sécurité du relais distant, configuration WireGuard et cycle de vie exclusif.

Ces PR ne sont pas considérées comme intégrées à `main`. Leur ordre de dépendance doit être vérifié avant toute fusion. Le fait qu'une PR ait une CI verte ne signifie pas qu'elle est fusionnée ou validée sur appareil.

### 2.3 Point de vigilance tunnel

L'audit du 10 décembre dans `docs/audit/TUNNEL-ROUTING-SOCKET-DIAGNOSTICS-2026-12-10.md` indique notamment que :
- le TUN et HEV ont démarré lors de la session rapportée ;
- des connexions TCP SOCKS5 ont été refusées pendant `Socket.connect()`, sans destination conservée pour en déterminer la cause ;
- le verrouillage/bind au réseau sélectionné n'était pas démontré pour cette session (`Network.bindSocket()` indiqué `not_requested`) ;
- le chemin DNS SOCKS5 n'avait pas été sollicité ;
- le relais UDP avait échangé des datagrammes, avec quelques échecs d'envoi.

Ce rapport ne justifie pas à lui seul de changer `protect()`, de forcer un réseau ou de conclure à une panne générale. Une nouvelle expérience contrôlée est nécessaire.

### 2.4 Incertitudes à lever avant implémentation

- Auditer le contenu exact de la branche `feature/adaptive-optimization-engine-v1` et déterminer si elle contient déjà des modèles ou politiques réutilisables.
- Vérifier les HEAD, bases, conflits et CI de toutes les PR de la chaîne #41–#57.
- Confirmer sur appareil le chemin des sockets amont et le réseau Android réellement utilisé.
- Déterminer si une télémétrie autorisée fournit un RTT de match vérifiable. En son absence, le RTT CODM doit rester « indisponible » ; les mesures de référence restent distinctes.

## 3. Architecture cible

Le moteur doit rester une couche d'orchestration au-dessus des modules existants, et non un deuxième moteur réseau.

### 3.1 Composants logiques

1. **NetworkContextSnapshot**
   - transport et identité du réseau Android ;
   - état Internet validé ;
   - type de mesure et destination de référence ;
   - horodatage monotone, version de configuration et état du tunnel ;
   - état de premier plan/session de jeu, seulement si explicitement disponible.

2. **NetworkObserver**
   - collecte les métriques existantes ;
   - refuse de mélanger des lots de réseaux, cibles ou types de mesure différents ;
   - distingue ICMP Echo RTT, TCP connect time, HTTPS transaction time et télémétrie de jeu.

3. **RootCauseAnalyzer**
   - classe les observations : résolution DNS, accès TCP, TLS/HTTP, instabilité/pertes, congestion locale possible, changement de réseau, ou données insuffisantes ;
   - retourne une cause candidate, les preuves qui la soutiennent, les contre-indications et un niveau de confiance ;
   - ne prétend pas identifier un opérateur, un serveur ou une route Internet sans preuve.

4. **OptimizationPolicy**
   - associe chaque cause à zéro ou plusieurs actions permises ;
   - choisit `NO_OP` si la cause n'est pas actionnable ou si la confiance est insuffisante ;
   - impose un seuil de sécurité, une limite de fréquence et un mécanisme de retour arrière.

5. **OptimizationActionExecutor**
   - exécute uniquement des actions déjà supportées par Android et le code existant ;
   - chaque action déclare ses préconditions, effets attendus, durée, réversibilité et procédure de restauration ;
   - ne modifie pas silencieusement les routes, DNS système ou paramètres protégés.

6. **ResultValidator**
   - exécute le même plan de mesure avant/après ;
   - vérifie l'identité du réseau, la cible, le type de sonde, le nombre d'essais et la stabilité de la session ;
   - compare médiane, P95, jitter et pertes ;
   - retourne `IMPROVED`, `NO_MATERIAL_CHANGE`, `REGRESSED` ou `INCONCLUSIVE`.

7. **OptimizationHistory**
   - conserve la cause candidate, la décision, l'action, les préconditions, les mesures agrégées avant/après et le résultat ;
   - ne conserve ni contenu de paquets, ni secrets, ni IP/ports de jeu bruts ;
   - historique borné et suppression contrôlée par l'utilisateur.

### 3.2 Contrat de décision proposé

Une décision doit être pure et testable :

- entrée : snapshot, analyse, liste d'actions disponibles et politique ;
- sortie : action ou `NO_OP`, justification, confiance, préconditions, plan de mesure et stratégie de rollback.

Aucune action ne peut démarrer si le réseau a changé, si la preuve est incomplète, si le VPN n'a pas le consentement requis, ou si l'action n'est pas réversible et explicitement autorisée.

## 4. Catalogue initial d'actions — périmètre limité

### Phase initiale : actions à faible risque

- `NO_OP` : décision valide quand aucune amélioration n'est justifiée.
- Refaire une mesure dans des conditions cohérentes, sans modifier le réseau.
- Comparer Wi-Fi et cellulaire avec NOVA PATH, puis proposer le meilleur candidat à l'utilisateur ; ne pas basculer automatiquement au premier jalon.
- Vérifier la configuration DNS et comparer les temps de résolution ; ne changer le résolveur que dans le périmètre de l'application et seulement si l'expérience montre un bénéfice DNS reproductible.
- Réduire les activités de diagnostic non essentielles pendant une session de jeu, sans altérer ni intercepter le trafic du jeu.

### Actions exclues du premier jalon

- Promettre une baisse du RTT CODM à partir de mesures HTTPS ou ICMP publiques.
- Envoyer des sondes arbitraires vers des IP/ports observés du jeu, scanner des ports ou injecter/rejouer des paquets.
- Modifier les routes Android, forcer un réseau, changer des paramètres système ou contourner les règles de l'opérateur.
- Déployer un relais distant tant que le protocole chiffré/authentifié, la compatibilité avec l'unique cycle `VpnService`, UDP/TCP, le bind/protect des sockets et les tests de panne ne sont pas validés.
- Ajouter une deuxième implémentation concurrente de `NovaPathIntelligence`, `DecisionEngine`, `NetworkEvidenceEngine` ou `NovaVpnService`.

## 5. Plan d'implémentation par jalons

### M0 — Audit et assainissement des branches

Livrables :
- matrice PR #41–#57 : base/head, fichiers, dépendances, conflits, CI, état de fusion ;
- inventaire du code de `feature/adaptive-optimization-engine-v1` ;
- liste des modules réutilisables et des lacunes démontrées ;
- aucun changement de comportement réseau.

Sortie : audit validé et ordre d'intégration proposé. Ne pas fusionner automatiquement.

### M1 — Contrats de données et tests purs

Créer seulement les contrats manquants après l'audit :
- `NetworkContextSnapshot` ;
- `RootCauseAssessment` ;
- `OptimizationAction` / `OptimizationPreconditions` ;
- `OptimizationDecision` ;
- `OptimizationOutcome`.

Tests :
- réseau ou cible différents => comparaison refusée ;
- session interrompue => résultat inconclusif ;
- données insuffisantes => `NO_OP` ;
- confiance insuffisante => aucune action ;
- changement de réseau entre préconditions et exécution => annulation ;
- action non réversible/non autorisée => rejet.

### M2 — Analyse de cause racine

Réutiliser `DecisionEngine`, `RouteProbe`, `NetworkEvidenceEngine`, `RttProbeStatistics` et `NovaPathIntelligence`.
Ajouter uniquement les classifications manquantes. Chaque conclusion doit inclure ses observations sources et ses limites.

Tests :
- DNS lent isolé ne doit pas être appelé « ping de jeu élevé » ;
- ICMP indisponible + HTTPS valide ne signifie pas Internet indisponible ;
- TLS lent sur une destination seule ne prouve pas une panne générale ;
- perte/jitter ne sont calculés que sur des tentatives complètes et correctement ordonnées ;
- endpoint de jeu observé mais non vérifié => identité serveur non confirmée.

### M3 — Exécuteur en mode observation

Le moteur calcule la décision et l'action qu'il aurait choisie, mais n'applique aucune modification.
Comparer ses décisions à des sessions réelles et vérifier l'absence de faux positifs.

Sortie : rapport de décisions, taux de `NO_OP`, confiance et raisons de rejet.

### M4 — Première action réversible

N'activer qu'une action à la fois, choisie à partir des résultats de M3. Priorité : suggestion de sélection Wi-Fi/cellulaire par NOVA PATH, confirmée par l'utilisateur, sans bascule silencieuse.

Chaque essai :
1. mesure de référence ;
2. contrôle du même réseau et du même plan ;
3. action explicite ;
4. mesure identique ;
5. validation ;
6. conservation ou restauration.

### M5 — Validation physique

Tests sur le TECNO CK6 Android 14 :
- Wi-Fi stable ;
- Wi-Fi avec variation de qualité ;
- réseau cellulaire ;
- changement/perte de réseau pendant la mesure ;
- VPN désactivé puis activé, sans supposer que le tunnel est la cause ;
- jeu au premier plan et session marquée manuellement.

Aucune affirmation de gain en jeu sans télémétrie de jeu vérifiable ou protocole de mesure de match documenté et autorisé.

### M6 — Activation contrôlée et observabilité

Après CI et essais physiques :
- feature flag désactivé par défaut ;
- consentement explicite ;
- journal d'audit agrégé ;
- bouton d'arrêt/rollback ;
- aucune optimisation automatique si le niveau de confiance est insuffisant.

## 6. Protocole expérimental

- Comparer des lots appariés sur le même appareil, le même réseau physique, la même destination et le même type de sonde.
- Utiliser un ordre alterné (A/B puis B/A) pour limiter les biais temporels.
- Garder les mêmes nombres d'essais, timeouts et intervalles.
- Répéter sur plusieurs sessions et jours ; consigner les changements de réseau et événements externes.
- Séparer les mesures de référence publiques des données de ping affichées par le jeu.
- Rapporter médiane, P95 observé, jitter, pertes, nombre d'essais, échecs et intervalles d'incertitude lorsque disponibles.
- Ne pas supprimer les échecs du dénominateur.
- Conclure `INCONCLUSIVE` si les réseaux ou conditions ne sont pas comparables.

Le seuil de gain utile sera défini après collecte de la variabilité de base. Aucun pourcentage d'amélioration ne doit être choisi après coup pour rendre un essai positif.

## 7. Tests et critères d'acceptation

### Unitaires
- statistiques et lots ordonnés ;
- classification de causes et contre-indications ;
- politique de décision et seuils de confiance ;
- préconditions et rollback ;
- rejet des preuves partielles/incompatibles ;
- historique borné et absence de données sensibles.

### Intégration
- même réseau Android utilisé du début à la fin ;
- sockets de sonde hors du tunnel de manière explicite et vérifiable, ou dans le chemin prévu ; aucune ambiguïté de provenance ;
- cycle VPN start/stop/revoke/underlay change ;
- échec du relais => restauration de la connectivité normale ;
- aucune régression sur le routage des applications non sélectionnées.

### CI / livraison
- tests unitaires Android verts ;
- build debug reproductible ;
- aucune nouvelle permission sans justification ;
- aucune modification de `main` ;
- PR draft ciblée sur la branche de travail ;
- tests sur appareil documentés avant toute livraison APK présentée comme optimisée.

### Acceptation fonctionnelle
- 100 % des décisions ont une justification et des preuves traçables ;
- 0 action quand les données sont insuffisantes ou incompatibles ;
- 0 résultat partiel présenté comme un gain confirmé ;
- 0 changement réseau non consenti ;
- rollback vérifié sur toute action activée ;
- une amélioration n'est déclarée que si elle est reproductible sur des lots comparables et ne dégrade pas les métriques de stabilité/pertes au-delà des limites prédéfinies.

## 8. Garde-fous de dépôt et de livraison

- Toutes les modifications sur `plan/nova-adaptive-network-engine-v2` ou ses branches de travail dédiées.
- Ne jamais pousser sur `main`.
- Ne pas fusionner les PR en chaîne sans vérifier leurs bases et leurs dépendances.
- Une PR par jalon logique, petite et testable.
- Pas de changement de routage dans un commit de documentation ou de diagnostic.
- Pas d'APK dite optimisée avant validation du tunnel et mesures comparatives physiques.

## 9. Prochaine action immédiate

Terminer M0 : inspecter la branche `feature/adaptive-optimization-engine-v1`, vérifier les PR et leurs CI, puis produire une matrice de dépendances. Après cette inspection seulement, décider quels contrats manquent réellement et créer M1 sans doublonner le code existant.


## 10. M0 — audit approfondi du moteur adaptatif existant (12/12/2026)

### 10.1 Découverte : ne pas reconstruire le moteur

La branche `feature/adaptive-optimization-engine-v1` existe déjà et contient une implémentation substantielle, issue de la PR #25 (`feat: add adaptive network optimization decisions`). La PR #25 est ouverte en brouillon et indique comme base `feature/measurement-repeatability-v1`. La comparaison GitHub entre ces deux références indique 59 commits d'avance sur la branche adaptative, sans retard par rapport à sa base déclarée. La PR #41 (porte de préparation du relais distant) est explicitement empilée sur `feature/adaptive-optimization-engine-v1`.

Fichiers examinés directement sur la branche adaptative :
- `AdaptiveOptimizationEngine.kt`
- `AdaptivePathSelectionPolicy.kt`
- `RouteExperimentGuard.kt`
- `RouteComparisonRepository.kt`
- `RouteComparisonEngine.kt`
- `NovaBoostEngine.kt`
- `MainActivity.kt`
- `VpnUnderlayConsistency.kt`
- tests de l'engine, de la policy, du repository et du guard.

### 10.2 Capacités déjà présentes et à réutiliser

- Décision conservatrice fondée sur l'état Android et les transitions récentes : absence de réseau, connectivité non validée, VPN dont le réseau physique n'est pas établi, instabilité récente ou conservation du réseau.
- Politique de sélection de chemin séparant observation, collecte de preuves, rejet d'un candidat et demande d'approbation humaine.
- Seuil de trois expériences distinctes favorables avant une recommandation ; les identifiants d'expérience dupliqués ne comptent pas plusieurs fois.
- Refus de cumuler des expériences qui diffèrent par candidat, fingerprint réseau, transport, profil de mesure ou fingerprint de destinations.
- Rejet d'un candidat lorsqu'une régression est présente dans la séquence de preuves retenue.
- Comparaison DIRECT/CANDIDATE avec lots complets, provenance, identité de réseau, profil, destinations et chronologie contrôlés.
- Guard d'expérience qui interrompt une comparaison si le réseau physique, le transport, l'état VPN ou le réseau Android utilisé pour les sondes change.
- Historique local borné à 30 éléments ; les lots bruts de comparaison sont distincts de l'historique agrégé. Les tests vérifient notamment la persistance, le rejet des preuves incomplètes et la reconnaissance d'expériences indépendantes.
- L'intégration dans NOVA BOOST reste consultative : aucune route Android n'est appliquée automatiquement et les mesures HTTPS ne sont pas assimilées au ping de partie.

### 10.3 Limites et points à vérifier avant toute extension

1. La décision adaptative générale est principalement une classification de l'état du réseau et de ses transitions ; elle ne constitue pas, à elle seule, une analyse causale du goulot d'étranglement applicatif ou du chemin de jeu.
2. Le moteur de comparaison mesure des points de contrôle HTTPS. Il ne démontre ni le RTT du serveur de match, ni une amélioration du ping CODM.
3. L'identité du candidat VPN/relais est une étiquette déclarée dans le flux de comparaison ; elle ne prouve pas à elle seule l'identité cryptographique d'un serveur distant.
4. Le mécanisme de demande d'approbation est une recommandation d'interface, pas la preuve qu'un chemin a été appliqué ou qu'un tunnel fonctionne.
5. Les critères de reproductibilité statistique, de dispersion et de stabilité doivent être revus avec les mesures brutes et les seuils constants de `RouteComparisonEngine` avant de faire évoluer la policy.
6. La validation sur appareil réel reste indispensable ; les tests unitaires ne démontrent pas le comportement effectif des sockets Android, du VPN ou du trafic d'un jeu.

### 10.4 Dépendances et statut CI

- PR #25 : ouverte, brouillon, base déclarée `feature/measurement-repeatability-v1`.
- PR #41 : ouverte, brouillon, empilée sur `feature/adaptive-optimization-engine-v1`; elle ajoute une porte de préparation du relais distant, pas un relais opérationnel.
- PR #48 et PR #49 appartiennent à d'autres lignes de travail et ne doivent pas être fusionnées implicitement dans la branche adaptative.
- PR #52 à #57 forment une ligne récente de diagnostics et d'intégrité des mesures ; PR #58 est le présent document, empilé sur la branche de PR #57. Ces lignes ne doivent pas être combinées sans comparaison explicite des bases, des commits et des tests.
- La recherche de workflows pour le commit du document PR #58 n'a retourné aucun workflow. Le statut CI de la tête actuelle de la PR #25 n'a pas pu être confirmé par les informations récupérées pendant cet audit. Aucun statut vert ne doit être présumé.

### 10.5 Décision M0

**M0 partiellement terminé :** le moteur adaptatif existant et ses tests ont été localisés et inspectés. Il n'est pas justifié de créer un second moteur.

**M0 reste bloquant avant M1 :**
- confirmer le SHA exact de tête et les résultats CI de la PR #25 ;
- vérifier l'intégralité de la chaîne de branches et les PR qui en dépendent ;
- exécuter les tests Android sur la tête exacte destinée à servir de base ;
- établir une branche d'intégration propre qui conserve les modifications validées sans fusionner de PR brouillon par supposition.

Aucun fichier applicatif n'a été modifié pendant cet audit. `main` reste intacte.


### 10.6 Revue complémentaire des règles de comparaison et de l'intégration

- `RouteComparisonEngine` exige trois paires DIRECT/CANDIDATE dans une expérience. La policy exige ensuite trois expériences indépendantes favorables. Le seuil effectif est donc de **9 paires comparables**, soit 18 lots de mesure (9 DIRECT + 9 CANDIDATE), avant une demande d'approbation. Ce coût de mesure doit être rendu visible dans l'interface et ne doit pas être présenté comme une action instantanée.
- Le verdict PROMISING exige une amélioration médiane matérielle (seuil central défini dans `MeasurementPlan`), sans détérioration du P95 observé, de la variation et de la fiabilité des échantillons. Les destinations restent des points de contrôle HTTPS. Le code rappelle explicitement qu'il ne mesure pas le ping de match.
- Le repository recalcule le verdict depuis les lots archivés avant d'accepter une preuve, limite l'historique à 30 preuves et ne cumule que la séquence la plus récente d'un même candidat et d'un même contexte de mesure. C'est une protection utile contre les preuves anciennes ou mélangées.
- La policy et le repository forment ensemble la barrière de sélection ; la policy seule ne remplace pas la validation de provenance du repository. Tout futur appel direct à la policy devra conserver cette précondition.
- Point de correction mineur identifié dans `AdaptiveOptimizationEngine.decide` : l'argument `windowMillis` est configurable, mais l'explication affichée annonce toujours « les cinq dernières minutes ». Le texte devra refléter la fenêtre réellement appliquée ou le paramètre devra être rendu privé/fixe. Ce point ne justifie pas une refonte du moteur.
- Le workflow Android CI déclare un déclenchement `push` sur `feature/adaptive-optimization-engine-v1` et un déclenchement `pull_request` vers `feature/measurement-repeatability-v1`. La PR #25 est bien configurée sur cette base. Toutefois, l'identifiant SHA de tête de PR et l'exécution CI correspondante ne sont pas exposés par les résultats disponibles dans cet audit ; le statut demeure donc **non vérifié**, et non vert ou rouge.

### 10.7 Décision après revue complémentaire

Ne pas démarrer M1 tant que la tête exacte de PR #25 et son résultat CI ne sont pas confirmés. Une fois ce verrou levé, M1 doit être une extension ciblée des contrats et tests existants, pas une nouvelle architecture parallèle. La première correction candidate est l'alignement du texte de fenêtre de stabilité avec le paramètre effectif, accompagné d'un test dédié.
