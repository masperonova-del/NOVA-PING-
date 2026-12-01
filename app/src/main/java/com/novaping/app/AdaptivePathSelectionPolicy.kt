package com.novaping.app

/**
 * Turns independently validated route-comparison experiments into a cautious
 * path recommendation. It never applies a route or changes Android networking.
 */
enum class PathSelectionAction {
    HOLD_CURRENT_PATH,
    COLLECT_MORE_EVIDENCE,
    REQUEST_USER_APPROVAL,
    KEEP_ALREADY_SELECTED_PATH,
    REJECT_CANDIDATE
}

data class PathExperimentEvidence(
    val experimentId: String,
    val candidateId: String,
    val completedAtEpochMs: Long,
    val result: RouteComparisonResult,
    val networkFingerprint: String,
    val transport: NetworkTransport,
    val measurementProfile: String,
    val targetFingerprint: String,
    val directProvenanceLevel: NetworkProvenanceLevel = NetworkProvenanceLevel.UNKNOWN,
    val candidateProvenanceLevel: NetworkProvenanceLevel = NetworkProvenanceLevel.UNKNOWN
)

data class PathSelectionDecision(
    val action: PathSelectionAction,
    val candidateId: String?,
    val qualifyingExperiments: Int,
    val requiredExperiments: Int,
    val explanation: String
)

object AdaptivePathSelectionPolicy {
    const val REQUIRED_INDEPENDENT_EXPERIMENTS = 3
    private const val MAX_EVIDENCE_AGE_MS = 24L * 60L * 60L * 1000L

    fun evaluate(
        currentPathId: String,
        evidence: List<PathExperimentEvidence>,
        nowMillis: Long,
        lastAcknowledgementAtEpochMs: Long? = null,
        cooldownMillis: Long = 5L * 60L * 1000L
    ): PathSelectionDecision {
        require(nowMillis > 0L)
        require(cooldownMillis >= 0L)

        val valid = evidence.filter {
            it.experimentId.isNotBlank() &&
                it.candidateId.isNotBlank() &&
                it.completedAtEpochMs in 1L..nowMillis &&
                nowMillis - it.completedAtEpochMs <= MAX_EVIDENCE_AGE_MS &&
                it.networkFingerprint.isNotBlank() &&
                it.measurementProfile.isNotBlank() &&
                it.targetFingerprint.isNotBlank() &&
                it.directProvenanceLevel != NetworkProvenanceLevel.UNKNOWN &&
                it.candidateProvenanceLevel != NetworkProvenanceLevel.UNKNOWN
        }.sortedByDescending { it.completedAtEpochMs }

        if (valid.isEmpty()) {
            return decision(PathSelectionAction.COLLECT_MORE_EVIDENCE, null, 0,
                "Aucune expérience récente et traçable ne permet de sélectionner un chemin.")
        }

        val candidateIds = valid.map { it.candidateId }.distinct()
        if (candidateIds.size != 1) {
            return decision(PathSelectionAction.HOLD_CURRENT_PATH, null, 0,
                "Les preuves concernent plusieurs candidats. Une comparaison séparée est nécessaire.")
        }

        val candidateId = candidateIds.single()
        val newest = valid.first()
        val sameMeasurementContext = valid.all {
            it.networkFingerprint == newest.networkFingerprint &&
                it.transport == newest.transport &&
                it.measurementProfile == newest.measurementProfile &&
                it.targetFingerprint == newest.targetFingerprint &&
                it.directProvenanceLevel == newest.directProvenanceLevel &&
                it.candidateProvenanceLevel == newest.candidateProvenanceLevel
        }
        if (!sameMeasurementContext) {
            return decision(PathSelectionAction.COLLECT_MORE_EVIDENCE, candidateId, 0,
                "Les expériences proviennent de contextes réseau, profils, destinations ou niveaux de provenance différents. Elles ne peuvent pas être cumulées ; une nouvelle série homogène est nécessaire.")
        }
        if (candidateId == currentPathId) {
            return decision(PathSelectionAction.KEEP_ALREADY_SELECTED_PATH, candidateId, 0,
                "Le candidat est déjà le chemin sélectionné ; aucun changement n'est nécessaire.")
        }

        if (valid.any { it.result.verdict == RouteComparisonVerdict.REGRESSION }) {
            return decision(PathSelectionAction.REJECT_CANDIDATE, candidateId, 0,
                "Au moins une expérience comparable révèle une régression. Le candidat est écarté.")
        }

        // Count only independent experiments. Duplicate experiment IDs cannot
        // inflate confidence; non-PROMISING outcomes break the evidence streak.
        val uniqueNewestFirst = valid.distinctBy { it.experimentId }
        val qualifying = uniqueNewestFirst.takeWhile {
            it.result.verdict == RouteComparisonVerdict.PROMISING &&
                it.result.validPairs >= 3
        }.size

        if (qualifying < REQUIRED_INDEPENDENT_EXPERIMENTS) {
            return decision(PathSelectionAction.COLLECT_MORE_EVIDENCE, candidateId, qualifying,
                "Preuves favorables insuffisantes : $qualifying/$REQUIRED_INDEPENDENT_EXPERIMENTS expériences indépendantes. Conserve le chemin actuel.")
        }

        if (lastAcknowledgementAtEpochMs != null &&
            lastAcknowledgementAtEpochMs in 1L..nowMillis &&
            nowMillis - lastAcknowledgementAtEpochMs < cooldownMillis
        ) {
            return decision(PathSelectionAction.HOLD_CURRENT_PATH, candidateId, qualifying,
                "Cette recommandation vient d'être confirmée. La période anti-répétition est active ; conserve le réseau actuel pendant ce délai.")
        }

        return decision(PathSelectionAction.REQUEST_USER_APPROVAL, candidateId, qualifying,
            "Trois expériences indépendantes sont favorables sur les points de contrôle HTTPS. L'identité du candidat repose toutefois sur le nom de profil et de serveur déclaré par l'utilisateur ; Android ne vérifie pas la destination VPN distante. Confirme que la configuration est strictement identique avant toute approbation. Cela ne prouve pas une amélioration du ping en partie CODM.")
    }

    private fun decision(
        action: PathSelectionAction,
        candidateId: String?,
        qualifying: Int,
        explanation: String
    ) = PathSelectionDecision(
        action = action,
        candidateId = candidateId,
        qualifyingExperiments = qualifying,
        requiredExperiments = REQUIRED_INDEPENDENT_EXPERIMENTS,
        explanation = explanation
    )
}
