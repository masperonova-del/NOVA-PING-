package com.novaping.app

/** Debug-only ICMP diagnostic. Each probe sends one small echo datagram and closes its socket. */
object RouteProbeCapabilityNative {
    data class Result(
        val socketOpened: Boolean,
        val socketErrno: Int?,
        val errorQueueEnabled: Boolean,
        val errorQueueErrno: Int?
    )

    data class ProbeResult(val code: Int, val errno: Int, val rttMs: Long, val responderIpv4: Long)

    @Volatile private var loaded = false

    @Synchronized private fun load() {
        if (!loaded) {
            System.loadLibrary("nova-route-probe-capability")
            loaded = true
        }
    }

    @Synchronized fun check(): Result {
        load()
        val values = nativeCheck() ?: error("Native capability check returned no result")
        require(values.size == 4) { "Unexpected native result length" }
        return Result(values[0] == 1L, if (values[0] == -1L) values[1].toInt() else null,
            values[2] == 1L, if (values[2] == -1L) values[3].toInt() else null)
    }

    @Synchronized fun probe(ttl: Int): ProbeResult {
        require(ttl in 1..3) { "TTL outside the approved diagnostic range" }
        load()
        val values = nativeProbe(ttl) ?: error("Native probe returned no result")
        require(values.size == 5) { "Unexpected native probe result length" }
        return ProbeResult(values[0].toInt(), values[1].toInt(), values[2], values[3])
    }

    private external fun nativeCheck(): LongArray?
    private external fun nativeProbe(ttl: Int): LongArray?
}
