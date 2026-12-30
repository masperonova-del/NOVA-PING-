package com.novaping.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stores only parsed CODM HUD values and timestamps. Captured frames and crops
 * are never written to disk.
 */
object CodmPingObservationStore {
    private const val PREFS = "nova_codm_ping_observations"
    private const val KEY_SAMPLES = "samples"
    private const val KEY_RUNNING = "capture_running"
    private const val KEY_STATE = "capture_state"
    private const val KEY_LATEST_VALUE = "latest_value_ms"
    private const val KEY_LATEST_WALL = "latest_wall_ms"
    private const val KEY_DIAGNOSTIC = "capture_diagnostic"
    private const val MAX_SAMPLES = 300

    fun recordAccepted(
        context: Context,
        valueMs: Int,
        confidence: Float,
        wallTimeMs: Long,
        elapsedRealtimeMs: Long,
        sequence: Long
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val samples = runCatching {
            JSONArray(prefs.getString(KEY_SAMPLES, "[]") ?: "[]")
        }.getOrDefault(JSONArray())

        samples.put(JSONObject().apply {
            put("source", "GAME_SCREEN_OCR")
            put("measurementClass", "GAME_REPORTED_PING")
            put("valueMs", valueMs)
            put("ocrConfidence", confidence.toDouble())
            put("occurredAtEpochMs", wallTimeMs)
            put("receivedAtElapsedRealtimeMs", elapsedRealtimeMs)
            put("captureSequence", sequence)
            put("parserVersion", "codm-ping-parser-v1")
        })

        val bounded = JSONArray()
        val start = (samples.length() - MAX_SAMPLES).coerceAtLeast(0)
        for (index in start until samples.length()) bounded.put(samples.getJSONObject(index))

        prefs.edit()
            .putString(KEY_SAMPLES, bounded.toString())
            .putBoolean(KEY_RUNNING, true)
            .putString(KEY_STATE, "active")
            .putInt(KEY_LATEST_VALUE, valueMs)
            .putLong(KEY_LATEST_WALL, wallTimeMs)
            .apply()
    }

    fun markUnavailable(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_RUNNING, true)
            .putString(KEY_STATE, "unavailable")
            .remove(KEY_LATEST_VALUE)
            .remove(KEY_LATEST_WALL)
            .apply()
    }

    fun markStopped(context: Context, state: String = "stopped") {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_RUNNING, false)
            .putString(KEY_STATE, state)
            .remove(KEY_LATEST_VALUE)
            .remove(KEY_LATEST_WALL)
            .apply()
    }

    fun isRunning(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_RUNNING, false)

    fun statusText(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stateText = when (prefs.getString(KEY_STATE, "idle")) {
            "active" -> {
                val value = prefs.getInt(KEY_LATEST_VALUE, -1)
                if (value in 10..999) "Ping CODM détecté : ${value} ms"
                else "Capture active ; lecture du HUD en cours."
            }
            "unavailable" -> "Capture active ; ping absent ou illisible dans le HUD."
            "error" -> "Capture indisponible : ${prefs.getString("error", "erreur Android")}"
            else -> "Capture inactive. Aucune valeur de ping en cours."
        }
        val diagnostic = prefs.getString(KEY_DIAGNOSTIC, null)
        return if (!diagnostic.isNullOrBlank() && prefs.getBoolean(KEY_RUNNING, false)) {
            "$stateText\\nDiagnostic : $diagnostic"
        } else stateText
    }

    fun setDiagnostic(context: Context, message: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DIAGNOSTIC, message.take(220))
            .apply()
    }

    fun setError(context: Context, message: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_RUNNING, false)
            .putString(KEY_STATE, "error")
            .putString("error", message.take(180))
            .remove(KEY_LATEST_VALUE)
            .remove(KEY_LATEST_WALL)
            .apply()
    }
}
