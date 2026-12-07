package com.novaping.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process

internal data class GameLaunchEvent(
    val packageName: String,
    val timestampMillis: Long
)

internal object GameLaunchEventSelector {
    fun selectMostRecentKnownGame(
        events: List<GameLaunchEvent>,
        nowMillis: Long,
        lookbackMillis: Long = 15 * 60 * 1000L
    ): String? = events
        .asSequence()
        .filter { it.timestampMillis in (nowMillis - lookbackMillis)..nowMillis }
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
        val launches = mutableListOf<GameLaunchEvent>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val isForegroundEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            if (isForegroundEvent) {
                val packageName = event.packageName ?: continue
                launches += GameLaunchEvent(packageName, event.timeStamp)
            }
        }
        return GameLaunchEventSelector.selectMostRecentKnownGame(launches, nowMillis)
    }
}
