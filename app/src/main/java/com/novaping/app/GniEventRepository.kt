package com.novaping.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Local bounded persistence for the GNI timeline. All writers in the app process
 * share this lock and timeline so the two existing services append to one sequence.
 *
 * Persistence is deliberately kept outside the repository lock: UI snapshots must
 * not wait for JSON encoding or SharedPreferences disk I/O. Pending snapshots are
 * coalesced so a burst of events cannot create an unbounded persistence queue.
 */
internal object GniEventRepository {
    private const val PREFERENCES_NAME = "nova_gni_timeline"
    private const val KEY_EVENTS = "events"
    private const val KEY_DROPPED = "dropped_events"
    private const val KEY_NETWORK_GENERATION = "network_generation"
    private const val KEY_LAST_SEQUENCE = "last_sequence"

    private val lock = Any()
    private var loadedPackageName: String? = null
    private var timeline: GameNetworkIntelligenceTimeline? = null

    private val persistenceExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NovaGniPersistence").apply { isDaemon = true }
    }
    private val persistenceScheduled = AtomicBoolean(false)
    private val pendingSnapshot = AtomicReference<GniTimelineSnapshot?>(null)
    private val pendingContext = AtomicReference<Context?>(null)

    fun record(context: Context, event: GniEventEnvelope): Boolean {
        val appContext = context.applicationContext
        return synchronized(lock) {
            val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            val activeTimeline = getOrLoadTimeline(appContext, preferences)
            if (activeTimeline.append(event) == null) return@synchronized false

            // Keep snapshot creation and enqueue ordered under the repository lock.
            // Otherwise concurrent producers could enqueue an older snapshot after
            // a newer one and regress the persisted timeline.
            enqueuePersistence(appContext, activeTimeline.snapshot())
            true
        }
    }

    fun snapshot(context: Context): GniTimelineSnapshot = synchronized(lock) {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        getOrLoadTimeline(appContext, preferences).snapshot()
    }

    private fun enqueuePersistence(context: Context, snapshot: GniTimelineSnapshot) {
        pendingContext.set(context.applicationContext)
        pendingSnapshot.set(snapshot)
        schedulePersistenceDrain()
    }

    private fun schedulePersistenceDrain() {
        if (!persistenceScheduled.compareAndSet(false, true)) return
        persistenceExecutor.execute {
            while (true) {
                val snapshot = pendingSnapshot.getAndSet(null)
                val context = pendingContext.get()
                if (snapshot != null && context != null) {
                    runCatching { persistSnapshot(context, snapshot) }
                        .onFailure {
                            android.util.Log.w("GniEventRepository", "GNI timeline persistence failed", it)
                        }
                }

                persistenceScheduled.set(false)
                // Close the race where a producer publishes after getAndSet(null)
                // but before the scheduled flag is cleared.
                if (pendingSnapshot.get() == null ||
                    !persistenceScheduled.compareAndSet(false, true)
                ) {
                    break
                }
            }
        }
    }

    private fun persistSnapshot(context: Context, snapshot: GniTimelineSnapshot) {
        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val encodedEvents = JSONArray()
        snapshot.events.forEach { encodedEvents.put(encode(it)) }
        preferences.edit()
            .putString(KEY_EVENTS, encodedEvents.toString())
            .putLong(KEY_DROPPED, snapshot.droppedEvents)
            .putLong(KEY_NETWORK_GENERATION, snapshot.networkGeneration)
            .putLong(KEY_LAST_SEQUENCE, snapshot.lastSequence)
            .apply()
    }

    private fun getOrLoadTimeline(
        context: Context,
        preferences: SharedPreferences
    ): GameNetworkIntelligenceTimeline {
        if (loadedPackageName == context.packageName && timeline != null) {
            return timeline!!
        }

        val storedEvents = runCatching {
            val array = JSONArray(preferences.getString(KEY_EVENTS, "[]"))
            buildList {
                for (index in 0 until array.length()) {
                    runCatching { decode(array.getJSONObject(index)) }.getOrNull()?.let(::add)
                }
            }
        }.getOrDefault(emptyList())

        return GameNetworkIntelligenceTimeline(
            initialEvents = storedEvents,
            initialDroppedEvents = preferences.getLong(KEY_DROPPED, 0L),
            initialNetworkGeneration = preferences.getLong(KEY_NETWORK_GENERATION, 0L),
            initialSequence = preferences.getLong(KEY_LAST_SEQUENCE, 0L)
        ).also {
            loadedPackageName = context.packageName
            timeline = it
        }
    }

    private fun encode(event: GniEventEnvelope): JSONObject = JSONObject().apply {
        put("event_id", event.eventId)
        put("session_id", event.sessionId ?: JSONObject.NULL)
        put("source", event.source.name)
        put("type", event.type.name)
        put("occurred_at_epoch_ms", event.occurredAtEpochMs)
        put("received_at_elapsed_realtime_ms", event.receivedAtElapsedRealtimeMs)
        put("sequence", event.sequence)
        put("network_generation", event.networkGeneration)
        put("payload", JSONObject().apply {
            event.payload.toSortedMap().forEach { (key, value) -> put(key, value) }
        })
    }

    private fun decode(json: JSONObject): GniEventEnvelope {
        val payloadJson = json.optJSONObject("payload") ?: JSONObject()
        val payload = buildMap {
            val keys = payloadJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, payloadJson.optString(key, ""))
            }
        }
        val sessionId = if (json.isNull("session_id")) null else json.optString("session_id")
        return GniEventEnvelope(
            eventId = json.getString("event_id"),
            sessionId = sessionId,
            source = GniEventSource.valueOf(json.getString("source")),
            type = GniEventType.valueOf(json.getString("type")),
            occurredAtEpochMs = json.getLong("occurred_at_epoch_ms"),
            receivedAtElapsedRealtimeMs = json.getLong("received_at_elapsed_realtime_ms"),
            payload = payload,
            sequence = json.optLong("sequence", 0L),
            networkGeneration = json.optLong("network_generation", 0L)
        )
    }
}
