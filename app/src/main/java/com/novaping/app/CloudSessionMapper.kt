package com.novaping.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale

/**
 * Converts one locally persisted HTTPS diagnostic into the v1 cloud contract.
 * This mapper deliberately excludes per-attempt traces and network identifiers.
 */
object CloudSessionMapper {
    const val METHOD = "HTTPS_CONTROL_ENDPOINT"
    const val INTERPRETATION = "CONTROL_ENDPOINT_RESPONSE_TIME_NOT_GAME_PING"

    sealed class MappingResult {
        data class Success(val payload: JSONObject) : MappingResult()
        data class Rejected(val reason: String) : MappingResult()
    }

    fun map(local: JSONObject): MappingResult = try {
        val sessionId = requiredString(local, "sessionId")
        require(UUID_PATTERN.matches(sessionId)) { "Identifiant de session invalide." }

        require(!local.optBoolean("networkChanged", false)) {
            "Session non synchronisable : le réseau a changé pendant le diagnostic."
        }

        val startedAt = local.optLong("startedAtEpochMs", 0L)
        require(startedAt > 0L) { "Date de début absente ou invalide." }

        val gameName = requiredString(local, "game")
        val gameId = stableId(gameName)
        require(gameId.isNotBlank()) { "Identifiant du jeu invalide." }

        val transport = transport(local.optString("network", ""))
        val localTargets = local.optJSONArray("targets")
            ?: throw IllegalArgumentException("Liste de destinations absente.")
        require(localTargets.length() in 1..8) { "Le nombre de destinations doit être compris entre 1 et 8." }

        val targets = JSONArray()
        for (index in 0 until localTargets.length()) {
            val target = localTargets.optJSONObject(index)
                ?: throw IllegalArgumentException("Destination $index invalide.")
            val name = requiredString(target, "name")
            val median = requiredNumber(target, "medianMs")
            val p95 = requiredNumber(target, "p95Ms")
            val variation = requiredNumber(target, "variationMs")
            val failed = requiredNumber(target, "lostRequests").toInt()
            val attempted = requiredNumber(target, "totalRequests").toInt()

            require(failed >= 0 && attempted >= 0 && failed <= attempted) {
                "Compteurs de requêtes invalides pour $name."
            }

            val cycles = target.optJSONArray("cycleMedians")
                ?: throw IllegalArgumentException("Médianes par cycle absentes pour $name.")
            val cycleMedians = JSONArray()
            for (cycleIndex in 0 until cycles.length()) {
                val value = cycles.opt(cycleIndex)
                require(value is Number && value.toDouble().isFinite() && value.toDouble() >= 0.0) {
                    "Médiane de cycle invalide pour $name."
                }
                cycleMedians.put(value)
            }
            require(cycleMedians.length() <= 20) { "Trop de cycles pour $name." }

            val categories = target.optJSONObject("failureCategories")
                ?: throw IllegalArgumentException("Catégories d'échec absentes pour $name.")
            val safeCategories = JSONObject()
            val keys = categories.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val count = categories.opt(key)
                require(key.isNotBlank() && key.length <= 60 &&
                    count is Number && count.toDouble() % 1.0 == 0.0 &&
                    count.toInt() in 0..1000
                ) { "Catégorie d'échec invalide pour $name." }
                safeCategories.put(key, count.toInt())
            }
            require(safeCategories.length() <= 20) { "Trop de catégories d'échec pour $name." }

            targets.put(JSONObject().apply {
                put("id", stableId(name).take(80))
                put("medianMs", median)
                put("p95ObservedMs", p95)
                put("meanAbsoluteVariationMs", variation)
                put("failedRequests", failed)
                put("attemptedRequests", attempted)
                put("cycleMediansMs", cycleMedians)
                put("failureCategories", safeCategories)
            })
        }

        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("sessionId", sessionId)
            put("capturedAt", Instant.ofEpochMilli(startedAt).toString())
            put("game", JSONObject().apply {
                put("id", gameId.take(80))
                put("displayName", gameName.take(120))
                put("serverEvidence", "NOT_VERIFIED")
            })
            put("network", JSONObject().put("transport", transport))
            put("measurement", JSONObject().apply {
                put("method", METHOD)
                put("interpretation", INTERPRETATION)
            })
            put("targets", targets)
        }
        MappingResult.Success(payload)
    } catch (error: Exception) {
        MappingResult.Rejected(error.message ?: "Session locale invalide.")
    }

    private fun requiredString(source: JSONObject, key: String): String {
        val value = source.optString(key, "").trim()
        require(value.isNotEmpty()) { "Champ obligatoire absent : $key." }
        return value
    }

    private fun requiredNumber(source: JSONObject, key: String): Double {
        val value = source.opt(key)
        require(value is Number && value.toDouble().isFinite() && value.toDouble() >= 0.0) {
            "Mesure obligatoire absente ou invalide : $key."
        }
        return value.toDouble()
    }

    private fun transport(value: String): String = when (value.trim().lowercase(Locale.ROOT)) {
        "wi-fi", "wifi", "wlan" -> "WIFI"
        "données mobiles", "donnees mobiles", "mobile", "cellular" -> "CELLULAR"
        "vpn" -> "VPN"
        "ethernet" -> "ETHERNET"
        "aucun", "none" -> "NONE"
        else -> "UNKNOWN"
    }

    private fun stableId(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

    private val UUID_PATTERN = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-5][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$"
    )
}
