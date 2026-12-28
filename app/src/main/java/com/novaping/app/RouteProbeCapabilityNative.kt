package com.novaping.app

/** Debug-only capability check. It opens and closes one unprivileged ICMP datagram socket. */
object RouteProbeCapabilityNative {
    data class Result(
        val socketOpened: Boolean,
        val socketErrno: Int?,
        val errorQueueEnabled: Boolean,
        val errorQueueErrno: Int?
    )

    @Volatile private var loaded = false

    @Synchronized
    fun check(): Result {
        if (!loaded) {
            System.loadLibrary("nova-route-probe-capability")
            loaded = true
        }
        val values = nativeCheck() ?: error("Native capability check returned no result")
        require(values.size == 4) { "Unexpected native result length" }
        return Result(
            socketOpened = values[0] == 1L,
            socketErrno = if (values[0] == -1L) values[1].toInt() else null,
            errorQueueEnabled = values[2] == 1L,
            errorQueueErrno = if (values[2] == -1L) values[3].toInt() else null
        )
    }

    private external fun nativeCheck(): LongArray?
}
