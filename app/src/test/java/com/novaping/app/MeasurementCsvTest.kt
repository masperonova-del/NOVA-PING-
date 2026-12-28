package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurementCsvTest {
    @Test
    fun writesHeaderAndRawMeasurementFields() {
        val csv = MeasurementCsv.toCsv(listOf(
            MeasurementCsvRow(
                dataset = "HTTPS",
                timestamp = "2026-11-08 18:08:01",
                target = "Google Connectivity",
                cycle = "1",
                attempt = "2",
                phase = "HTTPS",
                elapsedMs = "125",
                httpStatus = "204",
                failure = null
            )
        ))
        val lines = csv.trimEnd().lines()
        assertEquals("dataset,timestamp,destination,cycle,attempt,phase,elapsed_ms,http_status,failure,tcp_attempt_count", lines[0])
        assertEquals("HTTPS,2026-11-08 18:08:01,Google Connectivity,1,2,HTTPS,125,204,,", lines[1])
    }

    @Test
    fun escapesCommasQuotesAndLineBreaks() {
        val csv = MeasurementCsv.toCsv(listOf(
            MeasurementCsvRow("HTTPS", "now", "Cloudflare, Inc.", "1", "1", "HTTPS", null, null, "TLS \"alert\"\nfailed")
        ))
        assertTrue(csv.contains("\"Cloudflare, Inc.\""))
        assertTrue(csv.contains("\"TLS \"\"alert\"\"\nfailed\""))
    }    
    @Test
    fun exportsTcpAttemptCountAsAnExplicitField() {
        val csv = MeasurementCsv.toCsv(listOf(
            MeasurementCsvRow(
                dataset = "ROUTE_PHASE",
                timestamp = "2026-12-28 14:36:38",
                target = "Google Connectivity",
                cycle = "1",
                attempt = "1",
                phase = "TCP_ADDRESS_ATTEMPTS_TOTAL",
                elapsedMs = "240",
                httpStatus = null,
                failure = null,
                tcpAttemptCount = "2"
            )
        ))
        val lines = csv.trimEnd().lines()
        assertEquals(
            "dataset,timestamp,destination,cycle,attempt,phase,elapsed_ms,http_status,failure,tcp_attempt_count",
            lines[0]
        )
        assertEquals(
            "ROUTE_PHASE,2026-12-28 14:36:38,Google Connectivity,1,1,TCP_ADDRESS_ATTEMPTS_TOTAL,240,,,2",
            lines[1]
        )
    }

}
