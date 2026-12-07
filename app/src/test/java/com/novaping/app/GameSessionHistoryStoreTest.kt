package com.novaping.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSessionHistoryStoreTest {
    private fun record(id: String, game: String = "codm", start: Long = 100L) =
        GameSessionWindow(game, id, start, start + 50L, "Wi-Fi", 42L)

    @Test fun migratesLegacyCodmRecordsWithoutDuplicatingIds() {
        val generic = JSONArray().put(JSONObject()
            .put("gameId", "pubg")
            .put("sessionId", "already-there")
            .put("startedAtEpochMs", 100L)
            .put("endedAtEpochMs", 150L)
            .put("networkLabel", "Wi-Fi")
            .put("networkHandle", 42L)).toString()
        val legacy = JSONArray()
            .put(JSONObject().put("matchId", "already-there"))
            .put(JSONObject().put("matchId", "old-codm").put("startedAtEpochMs", 200L)
                .put("endedAtEpochMs", 250L).put("networkLabel", "Wi-Fi").put("networkHandle", 42L))
            .put(JSONObject().put("matchId", "old-codm"))
            .toString()

        val migrated = GameSessionHistoryStore.decode(
            GameSessionHistoryStore.mergeLegacy(generic, legacy)
        )

        assertEquals(2, migrated.size)
        assertEquals("pubg", migrated[0].gameId)
        assertEquals("codm", migrated[1].gameId)
        assertEquals("old-codm", migrated[1].sessionId)
    }

    @Test fun appendIsIdempotentAndRetainsNewestRecords() {
        var json = "[]"
        json = GameSessionHistoryStore.append(json, record("one"), maxRecords = 2)
        json = GameSessionHistoryStore.append(json, record("two", start = 200L), maxRecords = 2)
        json = GameSessionHistoryStore.append(json, record("one", start = 300L), maxRecords = 2)
        json = GameSessionHistoryStore.append(json, record("three", start = 400L), maxRecords = 2)

        val decoded = GameSessionHistoryStore.decode(json)
        assertEquals(2, decoded.size)
        assertEquals(listOf("two", "three"), decoded.map { it.sessionId })
    }

    @Test fun legacyExportContainsOnlyCodmSessions() {
        val json = GameSessionHistoryStore.append("[]", record("codm-1"))
        val withOther = GameSessionHistoryStore.append(json, record("pubg-1", "pubg", 200L))
        val legacy = JSONArray(GameSessionHistoryStore.encodeLegacyCodm(withOther))

        assertEquals(1, legacy.length())
        assertEquals("codm-1", legacy.getJSONObject(0).getString("matchId"))
    }

    @Test fun malformedJsonAndInvalidRowsAreIgnored() {
        assertTrue(GameSessionHistoryStore.decode("{broken").isEmpty())
        val invalid = JSONArray().put(JSONObject()
            .put("gameId", "codm").put("sessionId", "bad")
            .put("startedAtEpochMs", 0L).put("endedAtEpochMs", 5L)
            .put("networkLabel", "Wi-Fi").put("networkHandle", 42L)).toString()
        assertTrue(GameSessionHistoryStore.decode(invalid).isEmpty())
    }
}
