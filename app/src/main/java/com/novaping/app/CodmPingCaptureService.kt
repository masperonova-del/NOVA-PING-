package com.novaping.app

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import com.novaping.app.gni.CodmPingSampleParser
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Explicitly user-consented CODM HUD capture.
 *
 * Only a small landscape HUD crop is sent to on-device OCR. Frames and crops
 * remain in memory and are discarded after processing; no screen media is saved
 * or uploaded. This service does not inspect game packets or alter routing.
 */
class CodmPingCaptureService : Service(), DisplayManager.DisplayListener {

    companion object {
        const val ACTION_START = "com.novaping.app.action.START_CODM_PING_CAPTURE"
        const val ACTION_STOP = "com.novaping.app.action.STOP_CODM_PING_CAPTURE"
        const val ACTION_UPDATED = "com.novaping.app.action.CODM_PING_CAPTURE_UPDATED"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"

        private const val CHANNEL_ID = "nova_codm_ping_capture"
        private const val NOTIFICATION_ID = 4210
        private const val FRAME_INTERVAL_MS = 800L
        private const val TAG = "NovaCodmPingCapture"
    }

    private val processingFrame = AtomicBoolean(false)
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var displayManager: DisplayManager? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var ocrEngine: CodmPingOcrEngine? = null
    private var lastFrameElapsedMs = 0L
    private var captureSequence = 0L
    private var diagnosticFrameCount = 0L
    private val lifecycleLock = Any()
    @Volatile private var stopping = false
    private var captureWidth = 0
    private var captureHeight = 0
    private var densityDpi = 0
    @Volatile private var latestFrameDiagnostic = "Frame en attente"
    @Volatile private var latestCropDiagnostic = "cadrage en attente"
    @Volatile private var latestOcrDiagnostic = "OCR en attente"

    private fun publishCaptureDiagnostic() {
        CodmPingObservationStore.setDiagnostic(
            this,
            "$latestFrameDiagnostic ; $latestCropDiagnostic ; $latestOcrDiagnostic"
        )
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCapture("stopped", stopProjection = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "service_onCreate package=$packageName sdk=${Build.VERSION.SDK_INT}")
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        createNotificationChannel()
        Log.i(TAG, "notification_channel_ready id=$CHANNEL_ID")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "service_onStartCommand action=${intent?.action} startId=$startId flags=$flags projectionAlreadyActive=${projection != null}")
        if (intent?.action == ACTION_STOP) {
            stopCapture("stopped", stopProjection = true)
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START || projection != null) {
            if (projection != null) return START_NOT_STICKY
            CodmPingObservationStore.setError(this, "Autorisation de capture absente.")
            stopCapture("error", stopProjection = false)
            return START_NOT_STICKY
        }

        try {
            startForegroundCaptureNotification()
            startCapture(intent)
            return START_NOT_STICKY
        } catch (error: Exception) {
            Log.e(TAG, "service_start_failed action=${intent.action}", error)
            CodmPingObservationStore.setError(
                this,
                error.message ?: "Échec de l'initialisation de la capture."
            )
            broadcastUpdate()
            stopCapture("error", stopProjection = true)
            return START_NOT_STICKY
        }
    }

    private fun startCapture(intent: Intent) {
        Log.i(TAG, "capture_start_begin")
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        require(resultCode == Activity.RESULT_OK && resultData != null) {
            "Consentement Android invalide ou expiré."
        }

        Log.i(TAG, "capture_consent_valid resultCode=$resultCode resultDataPresent=${resultData != null}")
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val activeProjection = manager.getMediaProjection(resultCode, resultData!!)
        projection = activeProjection
        Log.i(TAG, "media_projection_created")

        captureThread = HandlerThread("NovaCodmPingCapture").apply { start() }
        Log.i(TAG, "capture_thread_started")
        captureHandler = Handler(captureThread!!.looper)
        ocrEngine = CodmPingOcrEngine(applicationContext)

        activeProjection.registerCallback(projectionCallback, captureHandler)
        refreshCaptureSurface(initial = true)

        displayManager?.registerDisplayListener(this, captureHandler)
        Log.i(TAG, "capture_surface_initialized virtualDisplay=${virtualDisplay != null} imageReader=${imageReader != null}")
        CodmPingObservationStore.markUnavailable(this)
        broadcastUpdate()
    }

    private fun startForegroundCaptureNotification() {
        val stopIntent = Intent(this, CodmPingCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("NOVA PING — lecture du ping CODM")
            .setContentText("Capture autorisée. Analyse locale du HUD ; aucune image enregistrée.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "Arrêter", stopPendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Log.i(TAG, "foreground_start_begin type=mediaProjection notificationId=$NOTIFICATION_ID")
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            Log.i(TAG, "foreground_start_begin legacy notificationId=$NOTIFICATION_ID")
            startForeground(NOTIFICATION_ID, notification)
        }
        Log.i(TAG, "foreground_start_succeeded")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Capture du ping CODM",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notification visible pendant la lecture autorisée du ping affiché par CODM."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun refreshCaptureSurface(initial: Boolean = false) {
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display == null) {
            Log.e(TAG, "surface_display_unavailable")
            return
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val dpi = metrics.densityDpi
        if (width <= 0 || height <= 0 || dpi <= 0) {
            Log.w(TAG, "surface_invalid width=$width height=$height densityDpi=$dpi")
            return
        }
        Log.i(TAG, "surface initial=$initial displayRotation=${display.rotation} metrics=${width}x$height capturePrevious=${captureWidth}x$captureHeight densityDpi=$dpi")
        if (!initial && width == captureWidth && height == captureHeight && dpi == densityDpi) return

        val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        newReader.setOnImageAvailableListener({ reader -> processLatestFrame(reader) }, captureHandler)

        if (initial) {
            imageReader = newReader
            captureWidth = width
            captureHeight = height
            densityDpi = dpi
            virtualDisplay = projection?.createVirtualDisplay(
                "NOVA CODM Ping HUD",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                captureHandler
            )
            check(virtualDisplay != null) { "Impossible de créer l'écran virtuel de capture." }
        } else {
            val oldReader = imageReader
            virtualDisplay?.resize(width, height, dpi)
            virtualDisplay?.setSurface(newReader.surface)
            imageReader = newReader
            captureWidth = width
            captureHeight = height
            densityDpi = dpi
            oldReader?.setOnImageAvailableListener(null, null)
            oldReader?.close()
        }
        lastFrameElapsedMs = 0L
    }

    private fun processLatestFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        diagnosticFrameCount += 1L
        val plane = image.planes.firstOrNull()
        val displayRotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
        val frameDiagnostic = "Frame ${image.width}×${image.height}, rotation=$displayRotation"
        Log.i(TAG, "frame#$diagnosticFrameCount image=${image.width}x${image.height} format=${image.format} rotation=$displayRotation planes=${image.planes.size} rowStride=${plane?.rowStride} pixelStride=${plane?.pixelStride}")
        val nowElapsed = SystemClock.elapsedRealtime()
        if (processingFrame.get() || nowElapsed - lastFrameElapsedMs < FRAME_INTERVAL_MS ||
            !processingFrame.compareAndSet(false, true)
        ) {
            image.close()
            return
        }
        lastFrameElapsedMs = nowElapsed
        latestFrameDiagnostic = frameDiagnostic
        latestCropDiagnostic = "cadrage en cours"
        latestOcrDiagnostic = "OCR en attente"
        publishCaptureDiagnostic()
        broadcastUpdate()

        val frame = try {
            imageToBitmap(image)
        } catch (error: Exception) {
            Log.e(TAG, "image_to_bitmap_failed frame#$diagnosticFrameCount", error)
            null
        } finally {
            image.close()
        }

        if (frame == null) {
            Log.w(TAG, "frame_bitmap_unavailable frame#$diagnosticFrameCount")
            latestCropDiagnostic = "conversion bitmap impossible"
            latestOcrDiagnostic = "OCR non exécuté"
            publishCaptureDiagnostic()
            processingFrame.set(false)
            markUnavailable()
            return
        }

        val bounds = CodmPingHudRegion.boundsFor(frame.width, frame.height)
        val cropDiagnostic = if (bounds == null) {
            "Frame ${frame.width}×${frame.height} : format portrait/non pris en charge"
        } else {
            "Frame ${frame.width}×${frame.height} ; zone OCR ${bounds.width}×${bounds.height}"
        }
        latestCropDiagnostic = cropDiagnostic
        latestOcrDiagnostic = "OCR en attente"
        publishCaptureDiagnostic()
        Log.i(TAG, "bitmap frame=${frame.width}x${frame.height} bounds=$bounds aspect=${frame.width.toDouble() / frame.height.toDouble()}")
        val crop = try {
            CodmPingHudRegion.crop(frame)
        } catch (_: Exception) {
            null
        } finally {
            frame.recycle()
        }

        if (crop == null) {
            Log.w(TAG, "crop_unavailable bounds=$bounds")
            latestOcrDiagnostic = "OCR non exécuté : découpage impossible"
            publishCaptureDiagnostic()
            processingFrame.set(false)
            markUnavailable()
            return
        }

        Log.i(TAG, "crop_created size=${crop.width}x${crop.height}")
        // The reference glyphs are about 13 px high. A 2x crop gives the
        // recognizer more input pixels without analyzing the full screen.
        val scaled = try {
            Bitmap.createScaledBitmap(crop, crop.width * 2, crop.height * 2, true)
        } catch (_: Exception) {
            crop.recycle()
            processingFrame.set(false)
            markUnavailable()
            return
        }
        crop.recycle()

        val wallTimeMs = System.currentTimeMillis()
        val elapsedTimeMs = nowElapsed
        captureSequence += 1L
        val sequence = captureSequence

        try {
            ocrEngine?.process(scaled) { outcome ->
                val recognized = outcome.recognizedLines.zip(outcome.lineConfidences)
                    .joinToString(" | ") { (line, confidence) -> "$line@$confidence" }
                val accepted = outcome.accepted
                val ocrDiagnostic = when {
                    outcome.failureMessage != null -> "OCR erreur : ${outcome.failureMessage.take(90)}"
                    accepted != null -> "OCR lu : ${accepted.valueMs} ms (${(accepted.confidence * 100).toInt()}%)"
                    recognized.isNotBlank() -> "OCR texte : ${recognized.take(100)} ; rejet=${outcome.rejectedReason}"
                    else -> "Zone OCR reçue ; aucun texte reconnu"
                }
                Log.i(TAG, "ocr frame#$sequence lines=[${recognized.take(240)}] accepted=${accepted?.valueMs} confidence=${accepted?.confidence} rejected=${outcome.rejectedReason} failure=${outcome.failureMessage?.take(160)}")
                synchronized(lifecycleLock) {
                    processingFrame.set(false)
                    if (stopping) {
                        Log.i(TAG, "ocr_result_ignored_after_stop frame#$sequence")
                        return@synchronized
                    }
                    latestOcrDiagnostic = ocrDiagnostic
                    publishCaptureDiagnostic()
                    if (accepted != null) {
                        CodmPingObservationStore.recordAccepted(
                            this,
                            accepted.valueMs,
                            accepted.confidence,
                            wallTimeMs,
                            elapsedTimeMs,
                            sequence
                        )
                    } else {
                        CodmPingObservationStore.markUnavailable(this)
                    }
                    broadcastUpdate()
                }
            } ?: run {
                if (!scaled.isRecycled) scaled.recycle()
                processingFrame.set(false)
                markUnavailable()
            }
        } catch (error: Exception) {
            Log.e(TAG, "ocr_dispatch_failed frame#$sequence", error)
            if (!scaled.isRecycled) scaled.recycle()
            processingFrame.set(false)
            markUnavailable()
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride <= 0) return null

        val paddedWidth = image.width + (rowStride - pixelStride * image.width) / pixelStride
        Log.d(TAG, "bitmap_layout image=${image.width}x${image.height} paddedWidth=$paddedWidth rowStride=$rowStride pixelStride=$pixelStride")
        val buffer = plane.buffer
        buffer.rewind()
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return padded
        val result = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return result
    }

    private fun markUnavailable() {
        CodmPingObservationStore.markUnavailable(this)
        broadcastUpdate()
    }

    private fun broadcastUpdate() {
        sendBroadcast(Intent(ACTION_UPDATED).setPackage(packageName))
    }

    private fun stopCapture(state: String, stopProjection: Boolean) {
        val shouldStop = synchronized(lifecycleLock) {
            if (stopping) false else {
                stopping = true
                true
            }
        }
        if (!shouldStop) return

        runCatching { displayManager?.unregisterDisplayListener(this) }
        imageReader?.setOnImageAvailableListener(null, null)
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null

        val activeProjection = projection
        projection = null
        if (activeProjection != null) {
            runCatching { activeProjection.unregisterCallback(projectionCallback) }
            if (stopProjection) runCatching { activeProjection.stop() }
        }

        runCatching { ocrEngine?.close() }
        ocrEngine = null
        captureHandler = null
        captureThread?.quitSafely()
        captureThread = null

        if (state == "error") {
            // Preserve the error state written by the caller.
        } else {
            CodmPingObservationStore.markStopped(this, state)
        }
        broadcastUpdate()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit

    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY && !stopping) {
            refreshCaptureSurface()
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "service_onDestroy stopping=$stopping")
        if (!stopping) stopCapture("stopped", stopProjection = true)
        super.onDestroy()
    }
}
