package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurementQualityAssessorTest {
    private fun completed(host: String, totalMs: Long) = RouteProbeOutcome(
        host = host,
        dnsMs = 5L,
        tcpConnectMs = 10L,
        tlsHandshakeMs = 15L,
        httpStatusLineMs = 20L,
        httpStatus = 204,
        totalMs = totalMs
    )

    @Test fun identifiesAnExtremeValueWithoutDiscardingItFromTheSampleCount() {
        val report = MeasurementQualityAssessor.assess(
            listOf(100L, 101L, 99L, 100L, 900L).map { completed("control.example", it) }
        ).single()

        assertEquals(5, report.successfulSamples)
        assertEquals(100L, report.medianTotalMs)
        assertEquals(1, report.outlierCount)
        assertEquals(MeasurementRepeatability.VARIABLE, report.repeatability)
    }

    @Test fun classifiesTightlyGroupedSamplesAsStable() {
        val report = MeasurementQualityAssessor.assess(
            listOf(100L, 102L, 98L, 101L, 99L).map { completed("control.example", it) }
        ).single()

        assertEquals(0, report.outlierCount)
        assertEquals(MeasurementRepeatability.STABLE, report.repeatability)
    }

    @Test fun classifiesLargeRelativeDispersionAsVariable() {
        val report = MeasurementQualityAssessor.assess(
            listOf(50L, 200L, 500L, 800L, 1200L).map { completed("control.example", it) }
        ).single()

        assertTrue(report.relativeMadPercent!! > 50.0)
        assertEquals(MeasurementRepeatability.VARIABLE, report.repeatability)
    }

    @Test fun requiresFiveCompletedSamplesAndDoesNotCountFailedAttemptsAsLatency() {
        val outcomes = listOf(
            completed("control.example", 100L),
            completed("control.example", 101L),
            completed("control.example", 99L),
            completed("control.example", 100L),
            RouteProbeOutcome("control.example", failure = RouteProbeFailure.TIMEOUT, totalMs = 1800L)
        )
        val report = MeasurementQualityAssessor.assess(outcomes).single()

        assertEquals(4, report.successfulSamples)
        assertEquals(MeasurementRepeatability.INSUFFICIENT_DATA, report.repeatability)
    }

    @Test fun decisionEngineWarnsWhenMeasurementsContainAnOutlier() {
        val outcomes = listOf(100L, 101L, 99L, 100L, 900L)
            .map { completed("control.example", it) }
        val context = NetworkContext.from(
            NetworkTransport.WIFI, true, true, false, null, 50000, 10000
        )
        val result = DecisionEngine.recommend(
            context,
            listOf(RouteStatistics.aggregate(outcomes)),
            outcomes
        )

        assertTrue(result.any { it.title == "Mesures HTTPS peu répétables" })
        assertFalse(result.any { it.title.contains("Aucune anomalie majeure") })
    }
}
