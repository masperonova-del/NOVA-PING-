package com.novaping.app

/**
 * Separates raw attempts from a completed, stable HTTPS measurement cycle.
 * Partial attempts remain available to session history, but cannot contribute
 * a cycle median or regularity assessment.
 */
data class HttpsCycleSummary(
    val isComplete: Boolean,
    val medianMs: Long?
)

object HttpsCycleQuality {
    fun summarize(
        outcomes: List<ProbeOutcome>,
        traces: List<ProbeAttemptTrace>
    ): HttpsCycleSummary {
        val isComplete = outcomes.size == MeasurementPlan.HTTPS_REQUESTS_PER_CYCLE &&
            traces.size == MeasurementPlan.HTTPS_REQUESTS_PER_CYCLE &&
            traces.all { it.networkStable }

        if (!isComplete) return HttpsCycleSummary(isComplete = false, medianMs = null)

        val responseTimes = outcomes.mapNotNull { it.elapsedMs }
        val median = responseTimes.takeIf { it.isNotEmpty() }
            ?.let { PingMetrics.from(it, outcomes.size).medianMs }
        return HttpsCycleSummary(isComplete = true, medianMs = median)
    }
}
