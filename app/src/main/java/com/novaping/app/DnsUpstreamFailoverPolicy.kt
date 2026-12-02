package com.novaping.app

import android.os.SystemClock
import java.net.InetAddress

/**
 * Keeps network-advertised DNS servers only. The network primary remains preferred
 * until another advertised server has repeatable, materially better observations.
 * Cooldown deadlines use Android's monotonic elapsed-realtime clock, including deep sleep.
 */
internal class DnsUpstreamFailoverPolicy(
    private val primary: InetAddress,
    advertisedFallbacks: List<InetAddress>,
    private val clockMillis: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private data class Health(
        var ewmaMillis: Double? = null,
        var successfulSamples: Int = 0,
        var consecutiveFailures: Int = 0,
        var cooldownUntilMillis: Long = 0L
    )

    private val servers = (listOf(primary) + advertisedFallbacks).distinct()
    private val health = servers.associateWith { Health() }
    private var selectionCount = 0L

    init {
        require(servers.isNotEmpty())
    }

    @Synchronized
    fun ordered(): List<InetAddress> {
        val now = clockMillis()
        selectionCount++
        val primaryHealth = health.getValue(primary)
        val primaryLatency = primaryHealth.ewmaMillis
        val eligible = servers.filter { health.getValue(it).cooldownUntilMillis <= now }
        // Never append a cooling-down upstream while another server is eligible.
        // If every server is cooling down, probe only the one whose cooldown expires first.
        val candidates = eligible.ifEmpty {
            listOf(servers.minByOrNull { health.getValue(it).cooldownUntilMillis } ?: primary)
        }

        val measuredAlternative = candidates
            .asSequence()
            .filter { it != primary }
            .map { it to health.getValue(it) }
            .filter { (_, state) ->
                state.successfulSamples >= MIN_SAMPLES &&
                    state.ewmaMillis != null &&
                    primaryLatency != null &&
                    state.ewmaMillis!! <= primaryLatency * (1.0 - MIN_IMPROVEMENT)
            }
            .minByOrNull { it.second.ewmaMillis!! }
            ?.first

        val exploratoryAlternative = if (
            primary in candidates && measuredAlternative == null &&
            candidates.size > 1 && selectionCount % EXPLORATION_INTERVAL == 0L
        ) {
            candidates.asSequence()
                .filter { it != primary }
                .minByOrNull { health.getValue(it).successfulSamples }
        } else null

        val preferred = when {
            primary !in candidates -> candidates.minByOrNull { health.getValue(it).ewmaMillis ?: Double.MAX_VALUE } ?: primary
            measuredAlternative != null -> measuredAlternative
            exploratoryAlternative != null -> exploratoryAlternative
            else -> primary
        }

        return listOf(preferred) + candidates.filter { it != preferred }.sortedWith(
            compareBy<InetAddress> { health.getValue(it).cooldownUntilMillis > now }
                .thenBy { if (it == primary) 0 else 1 }
                .thenBy { health.getValue(it).ewmaMillis ?: Double.MAX_VALUE }
        )
    }

    @Synchronized
    fun recordSuccess(server: InetAddress, elapsedMillis: Long) {
        val state = health[server] ?: return
        val sample = elapsedMillis.coerceAtLeast(1L).toDouble()
        state.ewmaMillis = state.ewmaMillis?.let { it * EWMA_OLD_WEIGHT + sample * (1.0 - EWMA_OLD_WEIGHT) }
            ?: sample
        state.successfulSamples++
        state.consecutiveFailures = 0
        state.cooldownUntilMillis = 0L
    }

    @Synchronized
    fun recordFailure(server: InetAddress) {
        val state = health[server] ?: return
        state.consecutiveFailures++
        if (state.consecutiveFailures >= FAILURE_THRESHOLD) {
            val cooldown = if (state.consecutiveFailures >= 3) LONG_COOLDOWN_MILLIS else SHORT_COOLDOWN_MILLIS
            state.cooldownUntilMillis = clockMillis() + cooldown
        }
    }


    /** Privacy-safe health view; resolver addresses are never exposed. */
    @Synchronized
    fun diagnosticsSnapshot(): List<DnsUpstreamHealth> {
        val now = clockMillis()
        return servers.mapIndexed { index, server ->
            val state = health.getValue(server)
            DnsUpstreamHealth(
                label = if (index == 0) "Primaire" else "Secours $index",
                ewmaMillis = state.ewmaMillis?.toLong(),
                successfulSamples = state.successfulSamples,
                consecutiveFailures = state.consecutiveFailures,
                cooldownRemainingMillis = (state.cooldownUntilMillis - now).coerceAtLeast(0L)
            )
        }
    }

    private companion object {
        const val MIN_SAMPLES = 3
        const val EXPLORATION_INTERVAL = 10L
        const val MIN_IMPROVEMENT = 0.20
        const val EWMA_OLD_WEIGHT = 0.70
        const val FAILURE_THRESHOLD = 2
        const val SHORT_COOLDOWN_MILLIS = 15_000L
        const val LONG_COOLDOWN_MILLIS = 60_000L
    }
}

/** Aggregate DNS upstream health without exposing resolver addresses. */
internal data class DnsUpstreamHealth(
    val label: String,
    val ewmaMillis: Long?,
    val successfulSamples: Int,
    val consecutiveFailures: Int,
    val cooldownRemainingMillis: Long
)
