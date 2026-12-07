package com.novaping.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON persistence boundary for cross-game session history.
 * Keeps legacy CODM data readable while making migration deterministic and idempotent.
 */
object GameSessionHistoryStore {
    fun mergeLegacy(
        genericJson: String?,
        legacyCodmJson: String?,
        maxRecords: Int = 30
    ): String {
        require(maxRecords > 0)
        val history = parseArray(genericJson)
        val knownIds = (0 until history.length()).mapNotNull { index ->
            history.optJSONObject(index)?.optString("sessionId")?.takeIf { it.isNotBlank() }
        }.toMutableSet()
        val legacy = parseArray(legacyCodmJson)

        for (index in 0 until legacy.length()) {
            val item = legacy.optJSONObject(index) ?: continue
            val id = item.optString("matchId", "legacy-$index").takeIf { it.isNotBlank() }
                ?: continue
            if (!knownIds.add(id)) continue
            history.put(JSONObject()
                .put("gameId", "codm")
                .put("sessionId", id)
                .put("startedAtEpochMs", item.optLong("startedAtEpochMs"))
                .put("endedAtEpochMs", item.optLong("endedAtEpochMs"))
                .put("networkLabel", item.optString("networkLabel", "Inconnu"))
                .put("networkHandle", item.optLong("networkHandle")))
        }
        trimOldest(history, maxRecords)
        return history.toString()
    }

    fun append(
        genericJson: String?,
        window: GameSessionWindow,
        maxRecords: Int = 30
    ): String {
        require(maxRecords > 0)
        val history = parseArray(genericJson)
        val duplicate = (0 until history.length()).any { index ->
            history.optJSONObject(index)?.optString("sessionId") == window.sessionId
        }
        if (!duplicate) {
            history.put(JSONObject()
                .put("gameId", window.gameId)
                .put("sessionId", window.sessionId)
                .put("startedAtEpochMs", window.startedAtEpochMs)
                .put("endedAtEpochMs", window.endedAtEpochMs)
                .put("networkLabel", window.networkLabel)
                .put("networkHandle", window.networkHandle))
        }
        trimOldest(history, maxRecords)
        return history.toString()
    }

    fun decode(genericJson: String?): List<GameSessionWindow> {
        val history = parseArray(genericJson)
        return buildList {
            for (index in 0 until history.length()) {
                val item = history.optJSONObject(index) ?: continue
                val started = item.optLong("startedAtEpochMs", 0L)
                val ended = item.optLong("endedAtEpochMs", 0L)
                val handle = item.optLong("networkHandle", 0L)
                val label = item.optString("networkLabel", "")
                val gameId = item.optString("gameId", "codm").ifBlank { "other" }
                val sessionId = item.optString("sessionId", "session-$index")
                if (started <= 0L || ended < started || handle == 0L || label.isBlank()) continue
                runCatching {
                    GameSessionWindow(gameId, sessionId, started, ended, label, handle)
                }.getOrNull()?.let(::add)
            }
        }
    }

    fun encodeLegacyCodm(genericJson: String?): String {
        val history = parseArray(genericJson)
        val legacy = JSONArray()
        for (index in 0 until history.length()) {
            val item = history.optJSONObject(index) ?: continue
            if (item.optString("gameId") != "codm") continue
            legacy.put(JSONObject()
                .put("matchId", item.optString("sessionId"))
                .put("startedAtEpochMs", item.optLong("startedAtEpochMs"))
                .put("endedAtEpochMs", item.optLong("endedAtEpochMs"))
                .put("networkLabel", item.optString("networkLabel"))
                .put("networkHandle", item.optLong("networkHandle")))
        }
        return legacy.toString()
    }

    private fun parseArray(json: String?): JSONArray =
        runCatching { JSONArray(json ?: "[]") }.getOrElse { JSONArray() }

    private fun trimOldest(history: JSONArray, maxRecords: Int) {
        while (history.length() > maxRecords) history.remove(0)
    }
}
