package com.novaping.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process

internal data class GameForegroundEvent(
    val packageName: String,
    val timestampMillis: Long,
    val isForeground: Boolean
)

internal object GameForegroundEventSelector {
    /**
     * Returns the most recently resumed known game in the lookback window.
     *
     * The caller is NOVA PING itself, so its own foreground event will usually
     * be newer than the game's event. Filter to known game resume events before
     * selecting the newest one. This identifies recent game use, not proof that
     * the game is still foreground while NOVA PING is open.
     */
    fun selectMostRecentlyUsedKnownGame(
        events: List<GameForegroundEvent>,
        nowMillis: Long,
        lookbackMillis: Long = 15 * 60 * 1000L
    ): String? = events
        .asSequence()
        .filter { it.timestampMillis in (nowMillis - lookbackMillis)..nowMillis }
        .filter { it.isForeground }
        .filter { GameAdapterRegistry.findByPackageName(it.packageName) != null }
        .maxByOrNull { it.timestampMillis }
        ?.packageName
}

internal object ForegroundGameUsageAccess {
    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        return appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        ) == AppOpsManager.MODE_ALLOWED
    }

    fun findMostRecentlyUsedKnownGame(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): String? {
        if (!hasUsageAccess(context)) return null
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val events = manager.queryEvents(nowMillis - 15 * 60 * 1000L, nowMillis)
        val foregroundEvents = mutableListOf<GameForegroundEvent>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val isForegroundEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> true
                    UsageEvents.Event.ACTIVITY_PAUSED -> false
                    else -> null
                }
            } else {
                @Suppress("DEPRECATION")
                when (event.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> true
                    UsageEvents.Event.MOVE_TO_BACKGROUND -> false
                    else -> null
                }
            } ?: continue
            val packageName = event.packageName ?: continue
            foregroundEvents += GameForegroundEvent(
                packageName = packageName,
                timestampMillis = event.timeStamp,
                isForeground = isForegroundEvent
            )
        }
        return GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            foregroundEvents,
            nowMillis
        )
    }
}
