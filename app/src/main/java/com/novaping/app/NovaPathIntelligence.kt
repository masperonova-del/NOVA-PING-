package com.novaping.app

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** Compares available physical Android networks using identical HTTPS control probes. */
enum class PathTransport { WIFI, CELLULAR }

data class PhysicalPathCandidate(
    val network: Network,
    val transport: PathTransport,
    val networkHandle: Long
)

data class PhysicalPathScore(
    val candidate: PhysicalPathCandidate,
    val completedSamples: Int,
    val attemptedSamples: Int,
    val medianHttpsTotalMs: Long?,
    val medianAbsoluteDeviationMs: Long?,
    val score: Long?,
    val eligible: Boolean,
    val explanation: String
)

data class PhysicalPathComparison(
    val scores: List<PhysicalPathScore>,
    val recommendedNetworkHandle: Long?,
    val explanation: String
)

/**
 * First-stage NOVA PATH INTELLIGENCE engine.
 * Diagnostic recommendation only: this class does not change Android routing
 * and its HTTPS timings are not CODM server RTT.
 *
 * compare() performs blocking I/O and must be called from a worker thread.
 */
internal data class PathProbeTask(val candidateIndex: Int, val endpoint: String)

object NovaPathIntelligence {
    private const val PATH_PREFERENCES = "nova_path_intelligence"
    private const val KEY_SELECTED_NETWORK_HANDLE = "selected_network_handle"

    fun saveSelectedNetwork(context: android.content.Context, networkHandle: Long) {
        require(networkHandle > 0L) { "Identifiant de réseau invalide" }
        context.getSharedPreferences(PATH_PREFERENCES, android.content.Context.MODE_PRIVATE)
            .edit().putLong(KEY_SELECTED_NETWORK_HANDLE, networkHandle).apply()
    }

    fun readSelectedNetworkHandle(context: android.content.Context): Long? {
        val value = context.getSharedPreferences(PATH_PREFERENCES, android.content.Context.MODE_PRIVATE)
            .getLong(KEY_SELECTED_NETWORK_HANDLE, 0L)
        return value.takeIf { it > 0L }
    }

    fun clearSelectedNetwork(context: android.content.Context) {
        context.getSharedPreferences(PATH_PREFERENCES, android.content.Context.MODE_PRIVATE)
            .edit().remove(KEY_SELECTED_NETWORK_HANDLE).apply()
    }

    private const val DEFAULT_ROUNDS = 3
    private const val MIN_COMPLETED_SAMPLES = 3
    private const val FAILURE_PENALTY_MS = 1_500L

    fun discoverCandidates(connectivityManager: ConnectivityManager): List<PhysicalPathCandidate> {
        return connectivityManager.allNetworks.mapNotNull { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return@mapNotNull null

            val transport = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PathTransport.WIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PathTransport.CELLULAR
                else -> null
            } ?: return@mapNotNull null

            PhysicalPathCandidate(network, transport, network.networkHandle)
        }.distinctBy { it.networkHandle }
    }

    /** Uses the same endpoint list and number of rounds for every candidate network. */
    fun compare(
        candidates: List<PhysicalPathCandidate>,
        endpoints: List<String>,
        rounds: Int = DEFAULT_ROUNDS,
        timeoutMs: Int = 1_800
    ): PhysicalPathComparison {
        require(endpoints.isNotEmpty()) { "At least one HTTPS checkpoint is required" }
        require(rounds > 0) { "rounds must be positive" }
        require(timeoutMs > 0) { "timeoutMs must be positive" }

        // Interleave candidates for each endpoint and round. This reduces the
        // time-order bias caused by measuring all Wi-Fi rounds before cellular
        // (or vice versa), while keeping identical probes and sample counts.
        val samplesByCandidate = List(candidates.size) { mutableListOf<RouteProbeOutcome>() }
        val schedule = buildProbeSchedule(candidates.size, endpoints, rounds)
        schedule.forEach { task ->
            val candidate = candidates[task.candidateIndex]
            samplesByCandidate[task.candidateIndex] +=
                RouteProbe.measure(task.endpoint, timeoutMs, candidate.network)
        }
        val scores = candidates.mapIndexed { index, candidate ->
            score(candidate, samplesByCandidate[index])
        }

        val recommendedHandle = chooseRecommendedNetworkHandle(scores)
        val best = scores.firstOrNull { it.candidate.networkHandle == recommendedHandle }
        val explanation = when {
            candidates.isEmpty() ->
                "Aucun réseau Wi-Fi ou mobile validé n'est disponible pour la comparaison."
            best == null ->
                "Mesures HTTPS insuffisantes. Aucune sélection n'est recommandée."
            else ->
                "Le réseau " + best.candidate.transport.name +
                    " est le meilleur candidat selon les mesures HTTPS. Cela ne prouve pas une baisse du ping CODM."
        }
        return PhysicalPathComparison(scores, recommendedHandle, explanation)
    }

    /** Builds a fair, deterministic schedule: each endpoint is probed on every
     * candidate before moving to the next endpoint and round.
     */
    internal fun buildProbeSchedule(
        candidateCount: Int,
        endpoints: List<String>,
        rounds: Int
    ): List<PathProbeTask> {
        require(candidateCount >= 0) { "candidateCount cannot be negative" }
        require(endpoints.isNotEmpty()) { "At least one HTTPS checkpoint is required" }
        require(rounds > 0) { "rounds must be positive" }
        return buildList {
            repeat(rounds) {
                endpoints.forEach { endpoint ->
                    repeat(candidateCount) { candidateIndex ->
                        add(PathProbeTask(candidateIndex, endpoint))
                    }
                }
            }
        }
    }

    /** Selects only an eligible candidate with a complete score. */
    internal fun chooseRecommendedIndex(scores: List<PathScoreMetrics>): Int? =
        scores.indices
            .filter { scores[it].eligible && scores[it].score != null }
            .minByOrNull { scores[it].score!! }

    internal fun chooseRecommendedNetworkHandle(scores: List<PhysicalPathScore>): Long? {
        val metrics = scores.map {
            PathScoreMetrics(
                it.completedSamples, it.attemptedSamples, it.medianHttpsTotalMs,
                it.medianAbsoluteDeviationMs, it.score, it.eligible, it.explanation
            )
        }
        return chooseRecommendedIndex(metrics)?.let { scores[it].candidate.networkHandle }
    }

    /** Accept only a verified source address, or an explicitly unrequested check. */
    internal fun isSocketSourceAddressAccepted(outcome: String): Boolean =
        outcome == "matched" || outcome == "not_requested"

    /** Fail-closed lifecycle rule: never silently move a locked tunnel to another transport. */
    internal fun shouldStopAfterSelectedNetworkLoss(
        isSelectedNetwork: Boolean,
        selectionLockEnabled: Boolean,
        tunnelEstablished: Boolean
    ): Boolean = isSelectedNetwork && selectionLockEnabled && tunnelEstablished

    internal data class PathScoreMetrics(
        val completedSamples: Int,
        val attemptedSamples: Int,
        val medianHttpsTotalMs: Long?,
        val medianAbsoluteDeviationMs: Long?,
        val score: Long?,
        val eligible: Boolean,
        val explanation: String
    )

    internal fun scoreSamples(samples: List<RouteProbeOutcome>): PathScoreMetrics {
        val completed = samples.filter { it.completed }
        val timings = completed.map { it.totalMs }.sorted()
        val medianValue = median(timings)
        val deviations = medianValue?.let { center -> timings.map { kotlin.math.abs(it - center) }.sorted() }
        val mad = deviations?.let(::median)
        val attempted = samples.size
        val failures = attempted - completed.size
        val eligible = completed.size >= MIN_COMPLETED_SAMPLES && medianValue != null
        val failurePenalty = if (attempted == 0) FAILURE_PENALTY_MS else
            (failures.toLong() * FAILURE_PENALTY_MS) / attempted
        val scoreValue = if (eligible) medianValue!! + (mad ?: 0L) * 2L + failurePenalty else null
        val explanation = when {
            attempted == 0 -> "Aucune mesure réalisée."
            !eligible -> "Mesures insuffisantes : au moins " + MIN_COMPLETED_SAMPLES + " réponses HTTPS complètes sont requises."
            failures == 0 -> "Mesures HTTPS complètes ; stabilité estimée par médiane et dispersion."
            else -> failures.toString() + " échec(s) sur " + attempted + " mesure(s) ; pénalité appliquée."
        }
        return PathScoreMetrics(completed.size, attempted, medianValue, mad, scoreValue, eligible, explanation)
    }

    internal fun score(
        candidate: PhysicalPathCandidate,
        samples: List<RouteProbeOutcome>
    ): PhysicalPathScore {
        val metrics = scoreSamples(samples)
        return PhysicalPathScore(
            candidate, metrics.completedSamples, metrics.attemptedSamples,
            metrics.medianHttpsTotalMs, metrics.medianAbsoluteDeviationMs,
            metrics.score, metrics.eligible, metrics.explanation
        )
    }

    private fun median(sortedValues: List<Long>): Long? {
        if (sortedValues.isEmpty()) return null
        val middle = sortedValues.size / 2
        return if (sortedValues.size % 2 == 1) sortedValues[middle]
        else (sortedValues[middle - 1] + sortedValues[middle]) / 2L
    }
}
