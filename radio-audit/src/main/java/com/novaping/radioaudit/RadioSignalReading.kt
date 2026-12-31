package com.novaping.radioaudit

data class RadioSignalReading(
    val level: Int?,
    val receivedAtElapsedMs: Long?,
    val availability: Availability
) {
    enum class Availability { AVAILABLE, AGE_UNKNOWN, UNAVAILABLE, STALE, INVALID }

    companion object {
        const val MIN_LEVEL = 0
        const val MAX_LEVEL = 4

        fun cached(level: Int?): RadioSignalReading = when {
            level == null -> RadioSignalReading(null, null, Availability.UNAVAILABLE)
            level !in MIN_LEVEL..MAX_LEVEL -> RadioSignalReading(null, null, Availability.INVALID)
            else -> RadioSignalReading(level, null, Availability.AGE_UNKNOWN)
        }

        fun callback(level: Int?, receivedAtElapsedMs: Long?): RadioSignalReading {
            if (level == null || receivedAtElapsedMs == null) {
                return RadioSignalReading(null, null, Availability.UNAVAILABLE)
            }
            if (level !in MIN_LEVEL..MAX_LEVEL || receivedAtElapsedMs < 0L) {
                return RadioSignalReading(null, receivedAtElapsedMs, Availability.INVALID)
            }
            return RadioSignalReading(level, receivedAtElapsedMs, Availability.AVAILABLE)
        }
    }
}
