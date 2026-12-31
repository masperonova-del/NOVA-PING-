package com.novaping.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Opt-in, foreground-session collector for Android's generic signal level.
 *
 * No location, cell identity, SIM identity, subscriber identity, or phone number
 * is requested or retained. Permission/security failures are reported as unavailable.
 */
class RadioSignalCollector(
    context: Context
) : AutoCloseable {

    sealed class StartResult {
        data object Started : StartResult()
        data object Unsupported : StartResult()
        data object PermissionDenied : StartResult()
        data class Failed(val reason: String) : StartResult()
    }

    private val appContext = context.applicationContext
    private val telephonyManager =
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var listener: TelephonyCallback? = null
    private var isStarted = false
    private var isClosed = false

    fun start(onReading: (RadioSignalReading) -> Unit): StartResult {
        if (isClosed) return StartResult.Failed("CollectorClosed")
        if (isStarted) return StartResult.Started
        if (!appContext.packageManager.hasSystemFeature(
                PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS
            )
        ) {
            onReading(unavailable())
            return StartResult.Unsupported
        }

        val manager = telephonyManager ?: run {
            onReading(unavailable())
            return StartResult.Unsupported
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Android documents this as the most recent cached modem reading.
                // Its actual age is unknown, so it must not be labelled fresh.
                onReading(RadioSignalReading.cached(manager.signalStrength?.level))
            } else {
                onReading(unavailable())
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val signalListener = object : TelephonyCallback(),
                    TelephonyCallback.SignalStrengthsListener {
                    override fun onSignalStrengthsChanged(signalStrength: android.telephony.SignalStrength) {
                        val now = SystemClock.elapsedRealtime()
                        onReading(
                            RadioSignalReading.from(
                                level = signalStrength.level,
                                observedAtElapsedMs = now,
                                nowElapsedMs = now,
                                maxAgeMs = MAX_SAMPLE_AGE_MS
                            )
                        )
                    }
                }
                listener = signalListener
                manager.registerTelephonyCallback(callbackExecutor, signalListener)
            }

            isStarted = true
            StartResult.Started
        } catch (_: SecurityException) {
            listener?.let { runCatching { manager.unregisterTelephonyCallback(it) } }
            listener = null
            onReading(unavailable())
            StartResult.PermissionDenied
        } catch (error: RuntimeException) {
            listener?.let { runCatching { manager.unregisterTelephonyCallback(it) } }
            listener = null
            onReading(unavailable())
            StartResult.Failed(error.javaClass.simpleName)
        }
    }

    override fun close() {
        if (isClosed) return
        val manager = telephonyManager
        val activeListener = listener
        if (manager != null && activeListener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { manager.unregisterTelephonyCallback(activeListener) }
        }
        listener = null
        isStarted = false
        isClosed = true
        callbackExecutor.shutdownNow()
    }

    private fun unavailable() = RadioSignalReading(
        level = null,
        observedAtElapsedMs = null,
        availability = RadioSignalReading.Availability.UNAVAILABLE
    )

    companion object {
        private const val MAX_SAMPLE_AGE_MS = 30_000L
    }
}
