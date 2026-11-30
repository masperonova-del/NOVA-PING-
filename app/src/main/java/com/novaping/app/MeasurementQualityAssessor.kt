package com.novaping.app

import kotlin.math.abs

enum class MeasurementRepeatability {
    INSUFFICIENT_DATA,
    STABLE,
    MODERATE,
    VARIABLE
}

data class TargetMeasurementQuality(
    val host: String,
    val successfulSamples: Int,
    val medianTotalMs: Long?,
    val medianAbsoluteDeviationMs: Long?,
    val relativeMadPercent: Double?,
    val outlierCount: Int,
    val repeatability: MeasurementRepeatability
)

/**
 * Evaluates repeatability from completed HTTPS control-probe durations.
 *
 * Outliers use the modified-z-score rule (3.5) based on MAD. When MAD is zero,
 * Tukey's 1.5-IQR fences are used so a single distant value is not hidden by
 * an otherwise identical sample set. This is descriptive quality metadata,
 * not a game-server RTT or a diagnosis of the cause of a delay.
 */
object MeasurementQualityAssessor {
    const val MIN_SAMPLES = 5
    private const val MODIFIED_Z_THRESHOLD = 3.5
    private const val STABLE_RELATIVE_MAD = 0.15
    private const val VARIABLE_RELATIVE_MAD = 0.50

    fun assess(outcomes: List<RouteProbeOutcome>): List<TargetMeasurementQuality> =
        outcomes.groupBy { it.host.lowercase() }
            .toSortedMap()
            .map { (_, hostOutcomes) -> assessHost(hostOutcomes.first().host, hostOutcomes) }

    private fun assessHost(
        host: String,
        outcomes: List<RouteProbeOutcome>
    ): TargetMeasurementQuality {
        val samples = outcomes.filter { it.completed }
            .map { it.totalMs }
            .filter { it >= 0L }
            .sorted()

        if (samples.size < MIN_SAMPLES) {
            return TargetMeasurementQuality(
                host = host,
                successfulSamples = samples.size,
                medianTotalMs = samples.takeIf { it.isNotEmpty() }?.let(::median),
                medianAbsoluteDeviationMs = null,
                relativeMadPercent = null,
                outlierCount = 0,
                repeatability = MeasurementRepeatability.INSUFFICIENT_DATA
            )
        }

        val center = median(samples)
        val deviations = samples.map { abs(it - center) }.sorted()
        val mad = median(deviations)
        val outliers = if (mad > 0L) {
            samples.count { sample ->
                (0.67448975 * abs(sample - center).toDouble() / mad.toDouble()) >
                    MODIFIED_Z_THRESHOLD
            }
        } else {
            countIqrOutliers(samples)
        }
        val relativeMad = if (center == 0L) {
            if (mad == 0L) 0.0 else Double.POSITIVE_INFINITY
        } else {
            mad.toDouble() / center.toDouble()
        }
        val repeatability = when {
            outliers > 0 || relativeMad > VARIABLE_RELATIVE_MAD ->
                MeasurementRepeatability.VARIABLE
            relativeMad <= STABLE_RELATIVE_MAD ->
                MeasurementRepeatability.STABLE
            else -> MeasurementRepeatability.MODERATE
        }

        return TargetMeasurementQuality(
            host = host,
            successfulSamples = samples.size,
            medianTotalMs = center,
            medianAbsoluteDeviationMs = mad,
            relativeMadPercent = relativeMad * 100.0,
            outlierCount = outliers,
            repeatability = repeatability
        )
    }

    private fun countIqrOutliers(sorted: List<Long>): Int {
        val q1 = quantile(sorted, 0.25)
        val q3 = quantile(sorted, 0.75)
        val iqr = q3 - q1
        val lowerFence = q1 - 1.5 * iqr
        val upperFence = q3 + 1.5 * iqr
        return sorted.count { it.toDouble() < lowerFence || it.toDouble() > upperFence }
    }

    private fun quantile(sorted: List<Long>, probability: Double): Double {
        val position = (sorted.size - 1) * probability
        val lowerIndex = position.toInt()
        val upperIndex = (lowerIndex + 1).coerceAtMost(sorted.lastIndex)
        val fraction = position - lowerIndex
        return sorted[lowerIndex] + (sorted[upperIndex] - sorted[lowerIndex]) * fraction
    }

    private fun median(sorted: List<Long>): Long {
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            val lower = sorted[middle - 1]
            val upper = sorted[middle]
            lower + (upper - lower) / 2L
        } else {
            sorted[middle]
        }
    }
}
