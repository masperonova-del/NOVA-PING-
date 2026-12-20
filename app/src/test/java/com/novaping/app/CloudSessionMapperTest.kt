package com.novaping.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudSessionMapperTest {
    private fun validSession() = JSONObject().apply {
        put("sessionId", "550e8400-e29b-41d4-a716-446655440000")
        put("startedAtEpochMs", 1797763200000L)
        put("game", "Call of Duty Mobile")
        put("network", "Wi-Fi")
        put("networkChanged", false)
        put("targets", JSONArray().put(JSONObject().apply {
            put("name", "Google Connectivity")
            put("medianMs", 42.0)
            put("p95Ms", 58.0)
            put("variationMs", 3.0)
            put("lostRequests", 1)
            put("totalRequests", 9)
            put("cycleMedians", JSONArray().put(40).put(42).put(44))
            put("failureCategories", JSONObject().put("TIMEOUT", 1))
            put("attempts", JSONArray().put(JSONObject().put("networkBeforeId", "must-not-leak")))
        }))
    }

    @Test fun mapsValidSessionToCloudContractWithoutRawTraces() {
        val result = CloudSessionMapper.map(validSession())
        assertTrue(result is CloudSessionMapper.MappingResult.Success)
        val payload = (result as CloudSessionMapper.MappingResult.Success).payload
        assertEquals(1, payload.getInt("schemaVersion"))
        assertEquals("WIFI", payload.getJSONObject("network").getString("transport"))
        assertEquals("NOT_VERIFIED", payload.getJSONObject("game").getString("serverEvidence"))
        assertEquals(
            CloudSessionMapper.INTERPRETATION,
            payload.getJSONObject("measurement").getString("interpretation")
        )
        val target = payload.getJSONArray("targets").getJSONObject(0)
        assertEquals(58.0, target.getDouble("p95ObservedMs"), 0.0)
        assertFalse(target.has("attempts"))
        assertFalse(payload.toString().contains("must-not-leak"))
    }

    @Test fun rejectsMissingMetricsInsteadOfInventingZero() {
        val local = validSession()
        local.getJSONArray("targets").getJSONObject(0).put("p95Ms", JSONObject.NULL)
        val result = CloudSessionMapper.map(local)
        assertTrue(result is CloudSessionMapper.MappingResult.Rejected)
    }

    @Test fun rejectsSessionWhenNetworkChangedDuringMeasurement() {
        val local = validSession().put("networkChanged", true)
        assertTrue(CloudSessionMapper.map(local) is CloudSessionMapper.MappingResult.Rejected)
    }

    @Test fun rejectsInvalidRequestCounters() {
        val local = validSession()
        local.getJSONArray("targets").getJSONObject(0).put("lostRequests", 10)
        assertTrue(CloudSessionMapper.map(local) is CloudSessionMapper.MappingResult.Rejected)
    }

    @Test fun mapsCellularAndUnknownTransportsSafely() {
        val cellular = validSession().put("network", "Données mobiles")
        val mappedCellular = CloudSessionMapper.map(cellular) as CloudSessionMapper.MappingResult.Success
        assertEquals("CELLULAR", mappedCellular.payload.getJSONObject("network").getString("transport"))

        val unknown = validSession().put("network", "Réseau expérimental")
        val mappedUnknown = CloudSessionMapper.map(unknown) as CloudSessionMapper.MappingResult.Success
        assertEquals("UNKNOWN", mappedUnknown.payload.getJSONObject("network").getString("transport"))
    }
}
