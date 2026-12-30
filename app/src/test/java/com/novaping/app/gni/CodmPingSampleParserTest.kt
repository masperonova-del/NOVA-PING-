package com.novaping.app.gni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodmPingSampleParserTest {
    @Test
    fun acceptsTwoDigitPing() {
        val result = CodmPingSampleParser.parse("86ms", 0.99f)
        assertTrue(result is CodmPingSampleParser.Result.Accepted)
        assertEquals(86, (result as CodmPingSampleParser.Result.Accepted).valueMs)
    }

    @Test
    fun acceptsThreeDigitPing() {
        val result = CodmPingSampleParser.parse("125ms", 0.95f)
        assertEquals(125, (result as CodmPingSampleParser.Result.Accepted).valueMs)
    }

    @Test
    fun normalizesWhitespaceAndUnitCase() {
        val result = CodmPingSampleParser.parse(" 108 MS ", 0.95f)
        assertEquals("108ms", (result as CodmPingSampleParser.Result.Accepted).normalizedText)
    }

    @Test
    fun rejectsMissingUnitAndExtraCharacters() {
        assertEquals(
            CodmPingSampleParser.RejectionReason.INVALID_FORMAT,
            (CodmPingSampleParser.parse("86", 0.99f) as CodmPingSampleParser.Result.Rejected).reason
        )
        assertEquals(
            CodmPingSampleParser.RejectionReason.INVALID_FORMAT,
            (CodmPingSampleParser.parse("ping 86ms", 0.99f) as CodmPingSampleParser.Result.Rejected).reason
        )
    }

    @Test
    fun rejectsOutOfRangeValues() {
        assertEquals(
            CodmPingSampleParser.RejectionReason.OUT_OF_RANGE,
            (CodmPingSampleParser.parse("09ms", 0.99f) as CodmPingSampleParser.Result.Rejected).reason
        )
    }

    @Test
    fun rejectsLowConfidenceAndAcceptsThresholdBoundary() {
        assertEquals(
            CodmPingSampleParser.RejectionReason.LOW_CONFIDENCE,
            (CodmPingSampleParser.parse("86ms", 0.899f) as CodmPingSampleParser.Result.Rejected).reason
        )
        assertTrue(CodmPingSampleParser.parse("86ms", 0.90f) is CodmPingSampleParser.Result.Accepted)
    }

    @Test
    fun rejectsInvalidConfidence() {
        assertEquals(
            CodmPingSampleParser.RejectionReason.INVALID_CONFIDENCE,
            (CodmPingSampleParser.parse("86ms", Float.NaN) as CodmPingSampleParser.Result.Rejected).reason
        )
        assertEquals(
            CodmPingSampleParser.RejectionReason.INVALID_CONFIDENCE,
            (CodmPingSampleParser.parse("86ms", 0.99f, Float.POSITIVE_INFINITY) as CodmPingSampleParser.Result.Rejected).reason
        )
    }

    @Test
    fun rejectsEmptyText() {
        assertEquals(
            CodmPingSampleParser.RejectionReason.EMPTY_TEXT,
            (CodmPingSampleParser.parse("  ", 0.99f) as CodmPingSampleParser.Result.Rejected).reason
        )
    }
}
