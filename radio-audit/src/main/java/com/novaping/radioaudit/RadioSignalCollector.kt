package com.novaping.radioaudit

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.telephony.ServiceState
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class RadioSignalCollector(context: Context) : AutoCloseable {
    sealed class StartResult {
        data object Started : StartResult()
        data object Unsupported : StartResult()
        data object PermissionDenied : StartResult()
        data class Failed(val reason: String) : StartResult()
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var callback: TelephonyCallback? = null
    private var started = false
    private var closed = false

    fun start(
        onReading: (RadioSignalReading) -> Unit,
        onServiceState: (RadioServiceStateDiagnostics.State, Long) -> Unit = { _, _ -> }
    ): StartResult {
        if (closed) return StartResult.Failed("CollectorClosed")
        if (started) return StartResult.Started

        // Do not gate collection on FEATURE_TELEPHONY_RADIO_ACCESS.
        // Some OEM firmware omits or misreports this package feature even when
        // TelephonyManager and the cellular radio are available.
        val telephony = manager ?: run {
            onReading(RadioSignalReading.cached(null))
            return StartResult.Failed("TelephonyManagerUnavailable")
        }

        return try {
            val cachedLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                telephony.signalStrength?.level
            } else null
            onReading(RadioSignalReading.cached(cachedLevel))

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener, TelephonyCallback.ServiceStateListener {
                    override fun onSignalStrengthsChanged(signalStrength: android.telephony.SignalStrength) {
                        val receivedAt = SystemClock.elapsedRealtime()
                        onReading(RadioSignalReading.callback(signalStrength.level, receivedAt))
                    }

                    override fun onServiceStateChanged(serviceState: ServiceState) {
                        val receivedAt = SystemClock.elapsedRealtime()
                        val state = when (serviceState.state) {
                            ServiceState.STATE_IN_SERVICE -> RadioServiceStateDiagnostics.State.IN_SERVICE
                            ServiceState.STATE_OUT_OF_SERVICE -> RadioServiceStateDiagnostics.State.OUT_OF_SERVICE
                            ServiceState.STATE_EMERGENCY_ONLY -> RadioServiceStateDiagnostics.State.EMERGENCY_ONLY
                            ServiceState.STATE_POWER_OFF -> RadioServiceStateDiagnostics.State.POWER_OFF
                            else -> RadioServiceStateDiagnostics.State.UNKNOWN
                        }
                        onServiceState(state, receivedAt)
                    }
                }
                callback = listener
                telephony.registerTelephonyCallback(executor, listener)
            }
            started = true
            StartResult.Started
        } catch (_: SecurityException) {
            unregisterSafely()
            onReading(RadioSignalReading.cached(null))
            StartResult.PermissionDenied
        } catch (error: RuntimeException) {
            unregisterSafely()
            onReading(RadioSignalReading.cached(null))
            StartResult.Failed(error.javaClass.simpleName)
        }
    }

    override fun close() {
        if (closed) return
        unregisterSafely()
        started = false
        closed = true
        executor.shutdownNow()
    }

    private fun unregisterSafely() {
        val active = callback
        val telephony = manager
        if (active != null && telephony != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { telephony.unregisterTelephonyCallback(active) }
        }
        callback = null
    }
}
