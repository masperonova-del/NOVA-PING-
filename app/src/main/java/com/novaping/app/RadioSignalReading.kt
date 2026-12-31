package com.novaping.app

/**
 * Permission-free domain model for a generic Android radio signal level.
 * It deliberately contains no cell, SIM, subscriber, carrier, or location identifiers.
 */
data class RadioSignalReading(
    val level: Int?,
    val observedAtElapsedMs: Long?,
    val availability: Availability
) {
    enum class Availability {
        AVAILABLE,
        UNAVAILABLE,
        STALE,
        INVALID
    }

    companion object {
        const val MIN_LEVEL = 0
        const val MAX_LEVEL = 4

        fun from(
            level: Int?,
            observedAtElapsedMs: Long?,
            nowElapsedMs: Long,
            maxAgeMs: Long
        ): RadioSignalReading {
            if (level == null || observedAtElapsedMs == null) {
                return RadioSignalReading(null, null, Availability.UNAVAILABLE)
            }
            if (level !in MIN_LEVEL..MAX_LEVEL || observedAtElapsedMs < 0L ||
                nowElapsedMs < observedAtElapsedMs || maxAgeMs < 0L
            ) {
                return RadioSignalReading(null, observedAtElapsedMs, Availability.INVALID)
            }
            val ageMs = nowElapsedMs - observedAtElapsedMs
            return RadioSignalReading(
                level,
                observedAtElapsedMs,
                if (ageMs <= maxAgeMs) Availability.AVAILABLE else Availability.STALE
            )
        }
    }
}
