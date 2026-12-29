package com.novaping.app.gni

/**
 * Parses text already returned by an OCR engine.
 *
 * This class does not capture the screen and does not perform OCR. Its output is
 * a GAME_REPORTED_PING candidate only; it is never an independently measured RTT.
 */
object CodmPingSampleParser {
    const val DEFAULT_MIN_CONFIDENCE = 0.90f
    private val pingPattern = Regex("^([0-9]{2,3})\\s*ms$", RegexOption.IGNORE_CASE)

    enum class RejectionReason {
        EMPTY_TEXT,
        INVALID_FORMAT,
        OUT_OF_RANGE,
        INVALID_CONFIDENCE,
        LOW_CONFIDENCE
    }

    sealed class Result {
        data class Accepted(
            val valueMs: Int,
            val normalizedText: String,
            val confidence: Float,
            val measurementClass: String = "GAME_REPORTED_PING",
            val source: String = "GAME_SCREEN_OCR"
        ) : Result()

        data class Rejected(val reason: RejectionReason) : Result()
    }

    /**
     * @param rawText OCR text for the cropped HUD region.
     * @param confidence OCR engine confidence in [0, 1].
     * @param minimumConfidence calibrated threshold; 0.90 is provisional.
     */
    fun parse(
        rawText: String?,
        confidence: Float,
        minimumConfidence: Float = DEFAULT_MIN_CONFIDENCE
    ): Result {
        if (!confidence.isFinite() || confidence !in 0f..1f ||
            !minimumConfidence.isFinite() || minimumConfidence !in 0f..1f
        ) {
            return Result.Rejected(RejectionReason.INVALID_CONFIDENCE)
        }
        if (confidence < minimumConfidence) {
            return Result.Rejected(RejectionReason.LOW_CONFIDENCE)
        }

        val normalized = rawText.orEmpty().trim()
        if (normalized.isEmpty()) return Result.Rejected(RejectionReason.EMPTY_TEXT)

        val match = pingPattern.matchEntire(normalized)
            ?: return Result.Rejected(RejectionReason.INVALID_FORMAT)
        val value = match.groupValues[1].toIntOrNull()
            ?: return Result.Rejected(RejectionReason.INVALID_FORMAT)

        // Parser guard only. This is not a claim about CODM's full latency range.
        if (value !in 10..999) return Result.Rejected(RejectionReason.OUT_OF_RANGE)

        return Result.Accepted(
            valueMs = value,
            normalizedText = "${value}ms",
            confidence = confidence
        )
    }
}
