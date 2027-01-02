package com.novaping.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * User-started per-app VPN lifecycle. Only the selected game package is routed.
 * HEV and the protected local SOCKS5/DNS upstream run outside the VPN itself.
 */
internal class NovaVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.novaping.app.action.START_GAME_TUNNEL"
        const val ACTION_STOP = "com.novaping.app.action.STOP_GAME_TUNNEL"
        const val ACTION_STATE = "com.novaping.app.action.GAME_TUNNEL_STATE"
        const val ACTION_REQUEST_ENDPOINTS = "com.novaping.app.action.REQUEST_ENDPOINT_OBSERVATIONS"
        const val ACTION_MARK_GAME_PHASE = "com.novaping.app.action.MARK_GAME_PHASE"
        const val ACTION_SET_AUTOMATIC_SUGGESTIONS = "com.novaping.app.action.SET_AUTOMATIC_SUGGESTIONS"
        const val ACTION_ENDPOINTS = "com.novaping.app.action.ENDPOINT_OBSERVATIONS"
        const val EXTRA_STATE = "state"
        const val EXTRA_ERROR = "error"
        const val EXTRA_STOP_REQUEST_ID = "stop_request_id"
        const val EXTRA_TRANSPORT_STATUS = "mobile_transport_status"
        const val EXTRA_ENDPOINT_OBSERVATION_OPT_IN = "endpoint_observation_opt_in"
        const val EXTRA_ENDPOINTS_JSON = "endpoint_observations_json"
        const val EXTRA_ENDPOINTS_ENABLED = "endpoint_observations_enabled"
        const val EXTRA_ENDPOINT_SESSION_JSON = "endpoint_observation_session_json"
        const val EXTRA_GAME_PHASE = "game_phase"
        const val EXTRA_AUTOMATIC_SUGGESTIONS_ENABLED = "automatic_suggestions_enabled"
        internal const val VPN_PREFERENCES = "nova_ping_vpn"
        internal const val KEY_MOBILE_TRANSPORT_STATUS = "mobile_transport_status"
        private const val CHANNEL_ID = "nova_ping_vpn"
        private const val NOTIFICATION_ID = 4201
        private const val KEY_SELECTED_GAME_PACKAGE = "selected_game_package"
        private const val KEY_LAST_TUNNEL_STATE = "last_tunnel_state"
        private const val KEY_LAST_TUNNEL_ERROR = "last_tunnel_error"
        private const val KEY_LAST_ENDPOINT_SESSION_JSON = "last_endpoint_observation_session_json"
        private const val KEY_ACTIVE_ENDPOINT_SESSION_JSON = "active_endpoint_observation_session_json"
        private const val KEY_TUNNEL_RESTART_REQUESTED = "tunnel_restart_requested"
        private const val KEY_ENDPOINT_OBSERVATION_OPT_IN = "endpoint_observation_opt_in"
        private const val TUN_IPV4 = "198.18.0.1"
        private const val TUN_IPV6 = "fc00::1"
        private const val HEV_READINESS_TIMEOUT_MS = 15_000L

        internal fun saveSelectedGamePackage(context: Context, packageName: String) {
            val validPackage = VpnGameSelection.validatePackageName(packageName)
            require(validPackage != context.packageName) {
                "NOVA PING cannot select itself as the game app"
            }
            context.packageManager.getApplicationInfo(validPackage, 0)
            context.getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(KEY_SELECTED_GAME_PACKAGE, validPackage).apply()
        }

        /**
         * Requests a real HEV shutdown and waits for the service's terminal acknowledgement.
         * A persisted preference alone is deliberately not treated as proof that the TUN is down.
         */
        internal fun requestStopAndAwait(context: Context, timeoutMs: Long = 12_000L): String? {
            require(timeoutMs > 0L) { "Le délai d'arrêt doit être positif" }
            check(Looper.myLooper() != Looper.getMainLooper()) {
                "L'arrêt HEV synchrone doit être demandé depuis un thread de travail"
            }
            val appContext = context.applicationContext
            val requestId = UUID.randomUUID().toString()
            val latch = CountDownLatch(1)
            val acknowledgedState = AtomicReference<String?>(null)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_STATE ||
                        intent.getStringExtra(EXTRA_STOP_REQUEST_ID) != requestId
                    ) return
                    val state = intent.getStringExtra(EXTRA_STATE) ?: return
                    if (state in setOf("stopped", "error", "replaced")) {
                        acknowledgedState.set(state)
                        latch.countDown()
                    }
                }
            }
            val filter = IntentFilter(ACTION_STATE)
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            try {
                appContext.startService(
                    Intent(appContext, NovaVpnService::class.java)
                        .setAction(ACTION_STOP)
                        .putExtra(EXTRA_STOP_REQUEST_ID, requestId)
                )
                if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
                return acknowledgedState.get()
            } finally {
                runCatching { appContext.unregisterReceiver(receiver) }
            }
        }

        internal fun readLastTunnelState(context: Context): Pair<String?, String?> {
            val preferences = context.getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE)
            return preferences.getString(KEY_LAST_TUNNEL_STATE, null) to
                preferences.getString(KEY_LAST_TUNNEL_ERROR, null)
        }

        internal fun readSelectedGamePackage(context: Context): String? {
            val saved = context.getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY_SELECTED_GAME_PACKAGE, null) ?: return null
            return try {
                val validPackage = VpnGameSelection.validatePackageName(saved)
                if (validPackage == context.packageName) return null
                context.packageManager.getApplicationInfo(validPackage, 0)
                validPackage
            } catch (_: Exception) {
                null
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopping = AtomicBoolean(false)
    private val metadataPolling = AtomicBoolean(false)
    @Volatile private var metadataThread: Thread? = null
    @Volatile private var readinessThread: Thread? = null
    @Volatile private var engineStarted = false
    @Volatile private var engineThread: Thread? = null
    @Volatile private var bridge: LocalSocks5Bridge? = null
    @Volatile private var tunDescriptor: Int? = null
    @Volatile private var tunnelEstablished = false
    @Volatile private var terminalError: String? = null
    @Volatile private var terminalState: String? = null
    @Volatile private var pendingStopRequestId: String? = null
    @Volatile private var mobileTransportPreferenceEnabled = false
    @Volatile private var preferredMobileNetwork: Network? = null
    @Volatile private var mobileNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var connectivityManager: ConnectivityManager? = null
    @Volatile private var endpointObservationSession: GameEndpointObservationSession? = null
    @Volatile private var endpointObservationOptInForStart = false
    @Volatile private var gniSourceSessionId: String? = null
    @Volatile private var tunnelSessionEvidence: TunnelSessionEvidence? = null

    private fun publishMobileTransportStatus(status: String) {
        getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY_MOBILE_TRANSPORT_STATUS, status)
            .commit()
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).apply {
            putExtra(EXTRA_STATE, readLastTunnelState(this@NovaVpnService).first)
            putExtra(EXTRA_TRANSPORT_STATUS, status)
        })
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return restorePreviouslyRequestedTunnel(startId)

        return when (intent.action) {
            ACTION_STOP -> {
                clearTunnelRestartRequest()
                pendingStopRequestId = intent.getStringExtra(EXTRA_STOP_REQUEST_ID)
                if (!hasTunnelRuntime()) {
                    publishState("stopped", null, pendingStopRequestId)
                    pendingStopRequestId = null
                    stopSelf(startId)
                } else {
                    stopTunnel()
                }
                START_NOT_STICKY
            }
            ACTION_MARK_GAME_PHASE -> {
                val phase = intent.getStringExtra(EXTRA_GAME_PHASE).orEmpty()
                endpointObservationSession?.markPhase(phase, "manual")
                publishEndpointObservations()
                if (!hasTunnelRuntime()) stopSelf(startId)
                if (hasTunnelRuntime()) START_STICKY else START_NOT_STICKY
            }
            ACTION_SET_AUTOMATIC_SUGGESTIONS -> {
                val enabled = intent.getBooleanExtra(EXTRA_AUTOMATIC_SUGGESTIONS_ENABLED, true)
                endpointObservationSession?.setAutomaticSuggestionsEnabled(enabled)
                publishEndpointObservations()
                if (!hasTunnelRuntime()) stopSelf(startId)
                if (hasTunnelRuntime()) START_STICKY else START_NOT_STICKY
            }
            ACTION_REQUEST_ENDPOINTS -> {
                publishEndpointObservations()
                if (!hasTunnelRuntime()) stopSelf(startId)
                if (hasTunnelRuntime()) START_STICKY else START_NOT_STICKY
            }
            ACTION_START -> {
                if (hasTunnelRuntime()) return START_STICKY
                val endpointOptIn =
                    intent.getBooleanExtra(EXTRA_ENDPOINT_OBSERVATION_OPT_IN, false)
                persistTunnelRestartRequest(endpointOptIn)
                startTunnelSession(startId, endpointOptIn)
            }
            else -> {
                stopSelf(startId)
                START_NOT_STICKY
            }
        }
    }

    /**
     * Android may recreate a START_STICKY service with a null intent after process death.
     * Resume only the exact user-requested game tunnel, and only while its VPN consent
     * remains valid and no other VPN currently owns the Android VPN transport.
     */
    private fun restorePreviouslyRequestedTunnel(startId: Int): Int {
        val preferences = getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE)
        val restartRequested = preferences.getBoolean(KEY_TUNNEL_RESTART_REQUESTED, false)
        if (!restartRequested) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // A sticky foreground-service restart must re-enter foreground immediately.
        startForeground(NOTIFICATION_ID, buildNotification())
        val authorizationPresent = VpnService.prepare(this) == null
        val gamePackagePresent = readSelectedGamePackage(this) != null
        val anotherVpnActive = hasActiveVpnTransport()
        val canRestore = VpnServiceRestartPolicy.shouldRestore(
            restartRequested = restartRequested,
            vpnAuthorizationPresent = authorizationPresent,
            selectedGamePresent = gamePackagePresent,
            anotherVpnActive = anotherVpnActive
        )
        if (!canRestore) {
            clearTunnelRestartRequest()
            recoverInterruptedEndpointObservationSession()
            val reason = when {
                !authorizationPresent ->
                    "Le tunnel précédent a été interrompu : l’autorisation VPN Android n’est plus disponible."
                !gamePackagePresent ->
                    "Le tunnel précédent a été interrompu : le jeu sélectionné n’est plus disponible."
                anotherVpnActive ->
                    "Le tunnel précédent n’a pas été relancé : un autre VPN est actif. Aucun changement de routage n’a été effectué."
                else ->
                    "Le tunnel précédent n’a pas pu être restauré en sécurité."
            }
            publishState("error", reason)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val endpointOptIn = preferences.getBoolean(KEY_ENDPOINT_OBSERVATION_OPT_IN, false)
        return startTunnelSession(startId, endpointOptIn)
    }

    private fun startTunnelSession(startId: Int, endpointOptIn: Boolean): Int {
        gniSourceSessionId = UUID.randomUUID().toString()
        tunnelSessionEvidence = TunnelSessionEvidence.begin(
            sessionId = gniSourceSessionId!!,
            initialSnapshot = TunnelDataPathMetrics.snapshot(),
            startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        endpointObservationOptInForStart = endpointOptIn
        VpnDiagnostics.tracker.beginSession()
        terminalState = null
        terminalError = null
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
            startTunnel()
            return START_STICKY
        } catch (error: Exception) {
            VpnDiagnostics.tracker.recordStartupFailure(error)
            terminalError = error.message ?: "Démarrage VPN impossible"
            if (mobileTransportPreferenceEnabled) {
                val transportStatus = getSharedPreferences(
                    VPN_PREFERENCES, Context.MODE_PRIVATE
                ).getString(KEY_MOBILE_TRANSPORT_STATUS, null)
                if (transportStatus !in setOf("unavailable", "bind_failed", "selection_failed", "monitor_failed", "mobile_lost")) {
                    publishMobileTransportStatus("start_failed")
                }
            }
            VpnDiagnostics.tracker.setTunnelState("Échec au démarrage")
            VpnDiagnostics.tracker.setBridgeState("Échec ou non démarré")
            VpnDiagnostics.tracker.setTunState("Non établi")
            stopHevReadinessMonitor()
            stopHevMetadataPolling()
            unregisterPreferredMobileNetworkMonitor()
            preferredMobileNetwork = null
            mobileTransportPreferenceEnabled = false
            runCatching { setUnderlyingNetworks(null) }
            val relayWorkersTerminated = bridge?.closeAndAwait() ?: true
            bridge = null
            finishTunnelSessionEvidence(
                workersTerminationConfirmed = relayWorkersTerminated,
                startFailed = true
            )
            tunDescriptor?.let { fd ->
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            }
            tunDescriptor = null
            tunnelEstablished = false
            engineStarted = false
            engineThread = null
            finishEndpointObservationSession("start_failed")
            endpointObservationOptInForStart = false
            stopping.set(false)
            clearTunnelRestartRequest()
            publishState("error", terminalError)
            VpnDiagnostics.finish(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
    }

    private fun hasTunnelRuntime(): Boolean =
        tunnelEstablished || engineThread?.isAlive == true || bridge != null || tunDescriptor != null

    private fun hasActiveVpnTransport(): Boolean {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun persistTunnelRestartRequest(endpointOptIn: Boolean) {
        getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_TUNNEL_RESTART_REQUESTED, true)
            .putBoolean(KEY_ENDPOINT_OBSERVATION_OPT_IN, endpointOptIn)
            .commit()
    }

    private fun clearTunnelRestartRequest() {
        getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_TUNNEL_RESTART_REQUESTED, false)
            .putBoolean(KEY_ENDPOINT_OBSERVATION_OPT_IN, false)
            .commit()
    }

    private fun startTunnel() {
        VpnDiagnostics.tracker.setStartupPhase("VERIFICATION_AUTORISATION_VPN")
        val vpnAuthorizationPresent = VpnService.prepare(this) == null
        VpnDiagnostics.tracker.recordVpnAuthorizationAtStart(vpnAuthorizationPresent)
        check(vpnAuthorizationPresent) {
            "Le consentement VPN Android est requis avant le démarrage"
        }
        VpnDiagnostics.tracker.setStartupPhase("SELECTION_APPLICATION_JEU")
        val gamePackage = readSelectedGamePackage(this)
            ?: throw IllegalStateException("Aucun jeu installé n'est sélectionné")
        // Android VPN consent authorizes the tunnel only. Endpoint observation
        // requires the separate in-app opt-in passed with ACTION_START.
        recoverInterruptedEndpointObservationSession()
        endpointObservationSession?.clear()
        endpointObservationSession = if (endpointObservationOptInForStart) {
            GameEndpointObservationSession(
                gameId = if (gamePackage == "com.activision.callofduty.shooter") "codm" else "other",
                gameAppPackage = gamePackage,
                endpointObservationOptInGranted = true
            )
        } else {
            null
        }
        endpointObservationSession?.let { session ->
            val sessionJson = endpointObservationSessionJson(session.summary())
            getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString(KEY_ACTIVE_ENDPOINT_SESSION_JSON, sessionJson)
                .remove(KEY_LAST_ENDPOINT_SESSION_JSON)
                .commit()
        }
        // In per-app mode, only the selected game is routed into TUN. NOVA PING's
        // own process is outside the VPN unless its package is explicitly allowed.
        val allowedVpnPackages = setOf(gamePackage)
        val upstreamSocketsRequireProtection =
            VpnRoutingPolicy.requiresSocketProtection(packageName, allowedVpnPackages)

        VpnDiagnostics.tracker.setStartupPhase("SELECTION_RESEAU")
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        mobileTransportPreferenceEnabled = getSharedPreferences(
            "nova_mobile_data_lock", Context.MODE_PRIVATE
        ).getBoolean("enabled", false)
        publishMobileTransportStatus(if (mobileTransportPreferenceEnabled) "selecting" else "disabled")

        val mobileNetwork = if (mobileTransportPreferenceEnabled) {
            connectivity.allNetworks
                .mapNotNull { network ->
                    val capabilities = connectivity.getNetworkCapabilities(network)
                    if (capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                        capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    ) {
                        network to capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    } else null
                }
                .sortedByDescending { it.second }
                .firstOrNull()?.first
                ?: run {
                    publishMobileTransportStatus("unavailable")
                    throw IllegalStateException(
                        "Mobile Data Lock est activé, mais aucun réseau mobile Internet n'est disponible. Le Wi-Fi ne sera pas utilisé en remplacement."
                    )
                }
        } else null

        preferredMobileNetwork = mobileNetwork

        val underlying = mobileNetwork ?: connectivity.activeNetwork
            ?: throw IllegalStateException("Aucun réseau Internet actif")
        val linkProperties: LinkProperties = connectivity.getLinkProperties(underlying)
            ?: throw IllegalStateException("Configuration du réseau indisponible")
        val dnsServer = linkProperties.dnsServers.firstOrNull()
            ?: throw IllegalStateException("Aucun serveur DNS numérique fourni par le réseau")

        VpnDiagnostics.tracker.setStartupPhase("INITIALISATION_PONT_SOCKS5")
        val resolver = ProtectedDnsResolver(
            resolverAddress = dnsServer,
            protectDatagramSocket = { protectSocket(it, "DNS_UDP", upstreamSocketsRequireProtection) },
            protectTcpSocket = { protectSocket(it, "DNS_TCP", upstreamSocketsRequireProtection) }
        )
        val localBridge = LocalSocks5Bridge(
            protectUpstreamSocket = { protectSocket(it, "TCP_CONNECT", upstreamSocketsRequireProtection) },
            bindAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            protectUpstreamDatagramSocket = { protectSocket(it, "UDP_RELAY", upstreamSocketsRequireProtection) },
            protectedDnsResolver = resolver
        )
        bridge = localBridge
        val socksPort = localBridge.start()
        VpnDiagnostics.tracker.setBridgeState("Prêt")

        VpnDiagnostics.tracker.setStartupPhase("CONFIGURATION_INTERFACE_TUN")
        val builder = Builder()
            .setSession("NOVA PING — diagnostic réseau")
            .setMtu(1500)
            .addAddress(TUN_IPV4, 32)
            .addAddress(TUN_IPV6, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addAllowedApplication(gamePackage)

        // Configure the VPN's underlying network before establish().
        // VpnService.setUnderlyingNetworks() is only valid after the VPN is established.
        if (mobileNetwork != null) {
            try {
                builder.setUnderlyingNetworks(arrayOf(mobileNetwork))
                publishMobileTransportStatus("selected")
            } catch (error: Exception) {
                publishMobileTransportStatus("selection_failed")
                throw IllegalStateException(
                    "Impossible de configurer le réseau mobile sous-jacent du VPN.",
                    error
                )
            }
        }

        VpnDiagnostics.tracker.setStartupPhase("ETABLISSEMENT_INTERFACE_TUN_ANDROID")
        val pfd = builder.establish()
            ?: throw IllegalStateException("Android n'a pas pu établir l'interface VPN")
        VpnDiagnostics.tracker.setTunState("Établi")
        VpnDiagnostics.tracker.setTunnelState("Interface VPN établie")
        val fd = try {
            pfd.detachFd()
        } finally {
            runCatching { pfd.close() }
        }
        tunDescriptor = fd

        VpnDiagnostics.tracker.setStartupPhase("CONFIGURATION_MOTEUR_HEV")
        val config = HevTunnelConfig.create(socksPort, localBridge.credentials)
        check(HevTunnelNative.isAvailable()) {
            "Bibliothèque HEV indisponible pour cette architecture"
        }

        VpnDiagnostics.tracker.setStartupPhase("PREPARATION_THREAD_HEV")
        stopping.set(false)
        tunnelEstablished = true
        if (mobileTransportPreferenceEnabled && mobileNetwork != null) {
            registerPreferredMobileNetworkMonitor(connectivity, mobileNetwork)
        }
        publishState("starting", null)
        val thread = Thread({
            engineStarted = true
            VpnDiagnostics.tracker.setEngineState("Initialisation native en cours")
            VpnDiagnostics.tracker.setTunnelState("Initialisation HEV non confirmée")
            try {
                val result = HevTunnelNative.runBlocking(config, fd)
                VpnDiagnostics.tracker.recordEngineExit(result)
                HevEngineExitPolicy.unexpectedExitMessage(
                    exitCode = result,
                    stopRequested = stopping.get()
                )?.let { message ->
                    terminalError = message
                    publishState("error", message)
                }
            } catch (error: Throwable) {
                VpnDiagnostics.tracker.recordEngineFailure()
                if (!stopping.get()) {
                    terminalError = error.message ?: "Échec du moteur HEV"
                    publishState("error", terminalError)
                }
            } finally {
                stopHevReadinessMonitor()
                stopHevMetadataPolling()
                engineStarted = false
                tunDescriptor = null
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                mainHandler.post { finishTunnel() }
            }
        }, "NovaHevEngine").apply { isDaemon = true }
        engineThread = thread
        VpnDiagnostics.tracker.setStartupPhase("RESERVATION_DEMARRAGE_NATIF_HEV")
        check(HevTunnelNative.prepareStart()) {
            "Impossible de réserver le démarrage natif HEV"
        }
        VpnDiagnostics.tracker.setStartupPhase("LANCEMENT_THREAD_HEV")
        try {
            thread.start()
        } catch (error: Throwable) {
            HevTunnelNative.cancelPreparedStart()
            throw error
        }
        startHevReadinessMonitor(thread)
    }

    /**
     * Confirms that HEV has entered its native event loop before reporting the tunnel active.
     * The probe is a native atomic flag set by HEV's event task, not by Kotlin thread creation.
     */
    private fun startHevReadinessMonitor(engine: Thread) {
        val monitor = Thread({
            val startedAt = SystemClock.elapsedRealtime()
            while (!stopping.get() && engine.isAlive) {
                val ready = runCatching { HevTunnelNative.isEngineReady() }.getOrDefault(false)
                if (ready) {
                    if (!stopping.get() && engine.isAlive) {
                        // HEV sets its native running flag only after nova_metadata_init()
                        // has completed. Start the sole JNI consumer after this readiness
                        // barrier so it cannot read np_metadata_tap_t.ready concurrently
                        // with native initialization.
                        startHevMetadataPolling()
                        VpnDiagnostics.tracker.setEngineState("Initialisé — boucle native active")
                        VpnDiagnostics.tracker.setTunnelState("HEV actif")
                        publishState("ready", null)
                    }
                    return@Thread
                }
                if (HevReadinessPolicy.hasTimedOut(
                        ready = false,
                        engineAlive = engine.isAlive,
                        stopRequested = stopping.get(),
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                        timeoutMs = HEV_READINESS_TIMEOUT_MS
                    )
                ) {
                    mainHandler.post {
                        if (!stopping.get() && engine.isAlive && tunnelEstablished) {
                            val message =
                                "HEV n'a pas confirmé le démarrage dans le délai prévu. Le tunnel est arrêté par sécurité."
                            terminalError = message
                            publishState("error", message)
                            stopTunnel()
                        }
                    }
                    return@Thread
                }
                try {
                    Thread.sleep(50L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }, "NovaHevReadinessMonitor").apply { isDaemon = true }
        readinessThread = monitor
        monitor.start()
    }

    private fun stopHevReadinessMonitor() {
        val monitor = readinessThread
        readinessThread = null
        monitor?.interrupt()
    }

    /**
     * Reads the native HEV metadata queues on their single supported consumer.
     * Only protocol, direction and packet size are copied into diagnostics.
     */
    private fun startHevMetadataPolling() {
        if (!HevMetadataNative.isAvailable() ||
            !metadataPolling.compareAndSet(false, true)
        ) return

        val poller = Thread({
            // Native counters are cumulative. Capture a baseline once per HEV session,
            // then publish only interval deltas to GNI (never packet payloads/endpoints).
            var previousTransferMetrics = runCatching {
                HevMetadataNative.transferMetrics().get(1, TimeUnit.SECONDS)
            }.getOrNull()
            var lastTransferMetricsReadAt = SystemClock.elapsedRealtime()
            // Endpoint samples are collected continuously, but the UI/timeline must
            // receive bounded snapshots while the game is still running.
            var endpointObservationsDirty = false
            var lastEndpointObservationPublishAt = 0L

            while (metadataPolling.get()) {
                try {
                    var drainedThisCycle = 0
                    // Each native call is capped at 64 records. Drain up to eight
                    // batches per cycle so bursts are consumed promptly while keeping
                    // the amount of work per poller iteration bounded.
                    while (metadataPolling.get() &&
                        drainedThisCycle < HevMetadataNative.MAX_DRAIN_CYCLE_RECORDS
                    ) {
                        val remaining = HevMetadataNative.MAX_DRAIN_CYCLE_RECORDS - drainedThisCycle
                        val batchLimit = minOf(64, remaining)
                        val records = HevMetadataNative.drainAvailable(batchLimit)
                            .get(1, TimeUnit.SECONDS)
                        if (records.isEmpty()) break
                        records.forEach { record ->
                            // The TUN is allow-listed to the selected game package. Keep
                            // only validated public endpoint headers in the bounded,
                            // in-memory session registry; never persist or log addresses.
                            if (endpointObservationSession?.record(
                                    record,
                                    System.currentTimeMillis()
                                ) == true
                            ) {
                                endpointObservationsDirty = true
                            }
                            VpnDiagnostics.tracker.recordHevPacket(
                                transport = record.transport,
                                direction = record.direction,
                                packetLengthBytes = record.packetLengthBytes
                            )
                        }
                        drainedThisCycle += records.size
                        if (records.size < batchLimit) break
                    }
                    val dropped = HevMetadataNative.droppedSamplesByQueue()
                        .get(1, TimeUnit.SECONDS)
                    VpnDiagnostics.tracker.setHevMetadataDroppedSamples(
                        input = dropped.first,
                        output = dropped.second
                    )

                    // Publish immediately on the first accepted sample, then at most
                    // once every three seconds while new endpoint data is arriving.
                    // This keeps the live view and GNI timeline current without
                    // writing a SharedPreferences snapshot for every packet.
                    val endpointPublishNow = SystemClock.elapsedRealtime()
                    if (endpointObservationsDirty &&
                        (lastEndpointObservationPublishAt == 0L ||
                            endpointPublishNow - lastEndpointObservationPublishAt >= 3_000L)
                    ) {
                        publishEndpointObservations()
                        endpointObservationsDirty = false
                        lastEndpointObservationPublishAt = endpointPublishNow
                    }

                    val transferMetricsNow = SystemClock.elapsedRealtime()
                    if (transferMetricsNow - lastTransferMetricsReadAt >= 1_000L) {
                        val current = HevMetadataNative.transferMetrics()
                            .get(1, TimeUnit.SECONDS)
                        if (current != null) {
                            val previous = previousTransferMetrics ?: current
                            val delta = current.deltaFrom(previous)
                            val changed = delta.tunReadSuccess > 0L ||
                                delta.tunWriteSuccess > 0L ||
                                delta.tunWriteWouldBlock > 0L ||
                                delta.tunWriteError > 0L
                            if (changed) {
                                GniEventRepository.record(
                                    this@NovaVpnService,
                                    GniSourceAdapters.tunnelDataPath(
                                        cumulative = current,
                                        delta = delta,
                                        sourceSessionId = gniSourceSessionId
                                            ?: endpointObservationSession?.sessionId,
                                        occurredAtEpochMs = System.currentTimeMillis(),
                                        receivedAtElapsedRealtimeMs = transferMetricsNow
                                    )
                                )
                            }
                            previousTransferMetrics = current
                        }
                        lastTransferMetricsReadAt = transferMetricsNow
                    }

                    // A bounded burst cycle is followed by a short yield; idle polling
                    // backs off to avoid waking continuously when no records exist.
                    Thread.sleep(if (drainedThisCycle == 0) 50L else 10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (_: Exception) {
                    VpnDiagnostics.tracker.recordHevMetadataPollingFailure()
                    try {
                        Thread.sleep(500L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }, "NovaHevMetadataPoller").apply { isDaemon = true }

        metadataThread = poller
        poller.start()
    }

    private fun stopHevMetadataPolling() {
        metadataPolling.set(false)
        val poller = metadataThread
        metadataThread = null
        poller?.interrupt()
        if (poller != null && poller !== Thread.currentThread()) {
            try {
                poller.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * Fail closed if the selected cellular network disappears. Existing TCP/UDP
     * sockets are bound to that Network and cannot be transparently migrated;
     * stopping the VPN avoids an unannounced fallback through Wi-Fi.
     */
    private fun registerPreferredMobileNetworkMonitor(
        connectivity: ConnectivityManager,
        selectedNetwork: Network
    ) {
        connectivityManager = connectivity
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network != selectedNetwork) return
                failClosedForPreferredNetworkChange(selectedNetwork, "mobile_lost")
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities
            ) {
                if (network != selectedNetwork) return
                val networkStillUsable =
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                if (!networkStillUsable) {
                    failClosedForPreferredNetworkChange(selectedNetwork, "mobile_capability_lost")
                }
            }
        }
        try {
            connectivity.registerNetworkCallback(request, callback)
            mobileNetworkCallback = callback
        } catch (error: Exception) {
            publishMobileTransportStatus("monitor_failed")
            throw IllegalStateException(
                "Impossible de surveiller la disponibilité du réseau mobile. Le tunnel ne sera pas lancé sans cette protection.",
                error
            )
        }

        val capabilities = connectivity.getNetworkCapabilities(selectedNetwork)
        val stillAvailable = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!stillAvailable) {
            publishMobileTransportStatus("mobile_lost")
            throw IllegalStateException(
                "Le réseau mobile a disparu pendant le démarrage du tunnel."
            )
        }
    }

    private fun failClosedForPreferredNetworkChange(
        selectedNetwork: Network,
        reason: String
    ) {
        mainHandler.post {
            if (!PreferredNetworkMonitorPolicy.shouldStop(
                    isSelectedNetwork = preferredMobileNetwork == selectedNetwork,
                    mobileLockEnabled = mobileTransportPreferenceEnabled,
                    tunnelEstablished = tunnelEstablished
                )
            ) return@post

            val message = if (reason == "mobile_lost") {
                "Le réseau mobile utilisé par le tunnel a disparu. NOVA PING arrête le tunnel pour éviter un basculement silencieux vers le Wi-Fi."
            } else {
                "Le réseau mobile sélectionné a perdu ses capacités Internet. NOVA PING arrête le tunnel pour éviter un basculement silencieux vers le Wi-Fi."
            }
            terminalError = message
            publishMobileTransportStatus(reason)
            publishState("error", message)
            stopTunnel()
        }
    }

    private fun unregisterPreferredMobileNetworkMonitor() {
        val callback = mobileNetworkCallback
        mobileNetworkCallback = null
        val connectivity = connectivityManager
        connectivityManager = null
        if (callback != null && connectivity != null) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
    }

    /**
     * Records only the outcome and coarse socket precondition. No endpoint or
     * socket address is retained. Android's protect() boolean is authoritative;
     * a false result is never bypassed or retried on the same socket.
     */
    private fun bindToPreferredMobileNetwork(socket: Socket): Boolean {
        if (!mobileTransportPreferenceEnabled) return true
        val network = preferredMobileNetwork ?: return false
        return try {
            network.bindSocket(socket)
            publishMobileTransportStatus("bound")
            true
        } catch (_: Exception) {
            publishMobileTransportStatus("bind_failed")
            false
        }
    }

    private fun bindToPreferredMobileNetwork(socket: DatagramSocket): Boolean {
        if (!mobileTransportPreferenceEnabled) return true
        val network = preferredMobileNetwork ?: return false
        return try {
            network.bindSocket(socket)
            publishMobileTransportStatus("bound")
            true
        } catch (_: Exception) {
            publishMobileTransportStatus("bind_failed")
            false
        }
    }

    private fun protectSocket(
        socket: Socket,
        purpose: String,
        requiresProtection: Boolean
    ): Boolean {
        val invalidPrecondition = socket.isClosed || socket.isConnected
        if (!requiresProtection) {
            // Per-app allowlisting keeps NOVA PING's upstream sockets outside the TUN.
            // When requested, explicitly bind those sockets to the selected cellular network.
            val bound = bindToPreferredMobileNetwork(socket)
            VpnDiagnostics.tracker.recordSocketProtection(
                purpose = purpose,
                outcome = if (bound) "bypassed_per_app_allowlist" else "mobile_network_bind_failed",
                invalidPrecondition = invalidPrecondition
            )
            return !invalidPrecondition && bound
        }
        val protected = evaluateSocketProtection(
            purpose = purpose,
            invalidPrecondition = invalidPrecondition,
            socketClosed = socket.isClosed,
            socketConnected = socket.isConnected,
            socketBound = socket.isBound
        ) {
            protect(socket)
        }
        return protected && bindToPreferredMobileNetwork(socket)
    }

    private fun protectSocket(
        socket: DatagramSocket,
        purpose: String,
        requiresProtection: Boolean
    ): Boolean {
        val invalidPrecondition = socket.isClosed || socket.isConnected
        if (!requiresProtection) {
            val bound = bindToPreferredMobileNetwork(socket)
            VpnDiagnostics.tracker.recordSocketProtection(
                purpose = purpose,
                outcome = if (bound) "bypassed_per_app_allowlist" else "mobile_network_bind_failed",
                invalidPrecondition = invalidPrecondition
            )
            return !invalidPrecondition && bound
        }
        val protected = evaluateSocketProtection(
            purpose = purpose,
            invalidPrecondition = invalidPrecondition,
            socketClosed = socket.isClosed,
            socketConnected = socket.isConnected,
            socketBound = socket.isBound
        ) {
            protect(socket)
        }
        return protected && bindToPreferredMobileNetwork(socket)
    }

    private fun evaluateSocketProtection(
        purpose: String,
        invalidPrecondition: Boolean,
        socketClosed: Boolean,
        socketConnected: Boolean,
        socketBound: Boolean,
        protectCall: () -> Boolean
    ): Boolean {
        // Capture the state at the actual call boundary. Permission alone does not
        // prove that this service still owns a live TUN descriptor.
        val authorizationPresentBefore = VpnService.prepare(this) == null
        val tunnelEstablishedAtCall = tunnelEstablished
        val tunDescriptorPresentAtCall = tunDescriptor != null
        val engineStartedAtCall = engineStarted
        val engineThreadAliveAtCall = engineThread?.isAlive == true
        val stoppingAtCall = stopping.get()

        val outcome = SocketProtectionGuard.evaluate(
            invalidPrecondition = invalidPrecondition,
            protectCall = protectCall
        )
        val authorizationPresentAfter = VpnService.prepare(this) == null
        VpnDiagnostics.tracker.recordSocketProtection(purpose, outcome, invalidPrecondition)
        VpnDiagnostics.tracker.recordSocketProtectionAuthorization(
            purpose = purpose,
            outcome = outcome,
            authorizationPresent = authorizationPresentBefore
        )
        VpnDiagnostics.tracker.recordSocketProtectionContext(
            purpose = purpose,
            outcome = outcome,
            authorizationPresentBefore = authorizationPresentBefore,
            authorizationPresentAfter = authorizationPresentAfter,
            tunnelEstablished = tunnelEstablishedAtCall,
            tunDescriptorPresent = tunDescriptorPresentAtCall,
            engineStarted = engineStartedAtCall,
            engineThreadAlive = engineThreadAliveAtCall,
            stopping = stoppingAtCall,
            socketClosed = socketClosed,
            socketConnected = socketConnected,
            socketBound = socketBound
        )
        return outcome == "protected"
    }

    private fun stopTunnel() {
        clearTunnelRestartRequest()
        if (!tunnelEstablished && engineThread == null && bridge == null && tunDescriptor == null) return
        if (!stopping.compareAndSet(false, true)) return
        // Keep SOCKS5 available while HEV drains and exits. Closing the bridge
        // before requestStop() leaves the TUN active with no upstream during the
        // native shutdown window. finishTunnel() closes the bridge after HEV exits.
        if (engineStarted || engineThread?.isAlive == true) {
            HevTunnelNative.requestStop()
        } else {
            tunDescriptor?.let { runCatching { ParcelFileDescriptor.adoptFd(it).close() } }
            tunDescriptor = null
            finishTunnel()
        }
    }

    private fun finishTunnel() {
        if (engineThread?.isAlive == true && engineStarted) return
        clearTunnelRestartRequest()
        stopHevReadinessMonitor()
        val observationEndReason = when {
            terminalState == "replaced" -> "vpn_replaced"
            terminalError != null -> "vpn_error"
            else -> "vpn_stopped"
        }
        finishEndpointObservationSession(observationEndReason)
        endpointObservationOptInForStart = false
        val relayWorkersTerminated = bridge?.closeAndAwait() ?: true
        bridge = null
        finishTunnelSessionEvidence(
            workersTerminationConfirmed = relayWorkersTerminated,
            startFailed = false
        )
        tunDescriptor?.let { runCatching { ParcelFileDescriptor.adoptFd(it).close() } }
        tunDescriptor = null
        engineThread = null
        engineStarted = false
        tunnelEstablished = false
        unregisterPreferredMobileNetworkMonitor()
        preferredMobileNetwork = null
        mobileTransportPreferenceEnabled = false
        val transportStatus = getSharedPreferences(
            VPN_PREFERENCES, Context.MODE_PRIVATE
        ).getString(KEY_MOBILE_TRANSPORT_STATUS, null)
        if (transportStatus != "mobile_lost") {
            publishMobileTransportStatus("stopped")
        }
        runCatching { setUnderlyingNetworks(null) }
        stopping.set(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        val error = terminalError
        val finalState = terminalState ?: if (error == null) "stopped" else "error"
        VpnDiagnostics.tracker.setTunnelState(
            when (finalState) {
                "replaced" -> "Remplacé par un autre VPN"
                "error" -> "Arrêt sur erreur"
                else -> "Arrêté"
            }
        )
        VpnDiagnostics.finish(this)
        terminalError = null
        terminalState = null
        publishState(finalState, error, pendingStopRequestId)
        pendingStopRequestId = null
        stopSelf()
    }

    /**
     * Freezes this session's SOCKS5 counters only after relay shutdown has been attempted.
     * The event describes local relay stages; it is not proof of remote/game delivery.
     */
    private fun finishTunnelSessionEvidence(
        workersTerminationConfirmed: Boolean,
        startFailed: Boolean
    ) {
        val evidence = tunnelSessionEvidence ?: return
        val result = evidence.finish(
            finalSnapshot = TunnelDataPathMetrics.snapshot(),
            finishedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
            workersTerminationConfirmed = workersTerminationConfirmed,
            startFailed = startFailed
        )
        GniEventRepository.record(
            this,
            GniSourceAdapters.socks5RelayDataPath(
                evidence = result,
                occurredAtEpochMs = System.currentTimeMillis(),
                receivedAtElapsedRealtimeMs = SystemClock.elapsedRealtime()
            )
        )
        tunnelSessionEvidence = null
    }

    override fun onRevoke() {
        VpnDiagnostics.tracker.recordVpnRevocation()
        // Android revokes the current VpnService when another VPN takes ownership.
        // Publish this immediately: the engine may need time to unwind its native thread.
        terminalState = "replaced"
        terminalError = null
        publishState("replaced", "Un autre VPN a pris le relais. Le tunnel NOVA PING est arrêté.")
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        finishEndpointObservationSession("service_destroyed")
        unregisterPreferredMobileNetworkMonitor()
        preferredMobileNetwork = null
        mobileTransportPreferenceEnabled = false
        publishMobileTransportStatus("stopped")
        runCatching { setUnderlyingNetworks(null) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = super.onBind(intent)

    /** Builds a compact session marker; endpoint addresses are never persisted. */
    private fun endpointObservationSessionJson(
        summary: GameEndpointObservationSessionSummary
    ): String = JSONObject().apply {
        put("session_id", summary.sessionId)
        put("started_at_ms", summary.startedAtEpochMs)
        put("snapshot_at_ms", System.currentTimeMillis())
        put("ended_at_ms", summary.endedAtEpochMs ?: JSONObject.NULL)
        put("end_reason", summary.endReason ?: JSONObject.NULL)
        put("total_recorded_observations", summary.totalRecordedObservations)
        put("retained_observations", summary.retainedObservations)
        put("evicted_observations", summary.evictedObservations)
        put("aggregated_endpoint_count", summary.aggregatedEndpointCount)
        put("dropped_aggregate_observations", summary.droppedAggregateObservations)
        put("automatic_suggestions_enabled", summary.automaticSuggestionsEnabled)
        put("phase_markers", JSONArray().apply {
            summary.phaseMarkers.forEach { marker ->
                put(JSONObject().apply {
                    put("phase", marker.phase)
                    put("source", marker.source)
                    put("at_ms", marker.atEpochMs)
                    put("marker_id", marker.markerId)
                })
            }
        })
    }.toString()

    /**
     * A persisted active marker with no live in-memory session means the service
     * disappeared or was recreated. Mark it as interrupted instead of merging it
     * into a later VPN run.
     */
    private fun recoverInterruptedEndpointObservationSession() {
        val preferences = getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE)
        val activeJson = preferences.getString(KEY_ACTIVE_ENDPOINT_SESSION_JSON, null) ?: return
        val recovered = runCatching { JSONObject(activeJson) }.getOrNull() ?: return
        if (recovered.optLong("ended_at_ms", 0L) > 0L) {
            preferences.edit().remove(KEY_ACTIVE_ENDPOINT_SESSION_JSON).commit()
            return
        }
        recovered.put("ended_at_ms", System.currentTimeMillis())
        recovered.put("end_reason", "service_interrupted_or_restarted")
        preferences.edit()
            .putString(KEY_LAST_ENDPOINT_SESSION_JSON, recovered.toString())
            .remove(KEY_ACTIVE_ENDPOINT_SESSION_JSON)
            .commit()
    }

    private fun finishEndpointObservationSession(reason: String) {
        val session = endpointObservationSession ?: return
        val summary = session.finish(reason)
        val sessionJson = endpointObservationSessionJson(summary)
        getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_ENDPOINT_SESSION_JSON, sessionJson)
            .remove(KEY_ACTIVE_ENDPOINT_SESSION_JSON)
            .commit()
        publishEndpointObservations(session, sessionJson)
        session.clear()
        endpointObservationSession = null
    }

    /** Returns a snapshot of the current session or its last lifecycle marker. */
    private fun publishEndpointObservations(
        session: GameEndpointObservationSession? = endpointObservationSession,
        sessionJsonOverride: String? = null
    ) {
        if (session != null) {
            val receivedAtElapsedMs = SystemClock.elapsedRealtime()
            session.summary().phaseMarkers.forEach { marker ->
                GniEventRepository.record(
                    this,
                    GniSourceAdapters.phase(marker, session.sessionId, receivedAtElapsedMs)
                )
            }
            session.cumulativeCandidates().forEach { flow ->
                GniEventRepository.record(
                    this,
                    GniSourceAdapters.flow(flow, session.sessionId, receivedAtElapsedMs)
                )
            }
        }
        val payload = JSONArray()
        session?.cumulativeCandidates()?.forEach { candidate ->
            payload.put(JSONObject().apply {
                put("address", candidate.remoteAddress)
                put("port", candidate.remotePort)
                put("transport", candidate.transport.name)
                put("observations", candidate.observationCount)
                put("outbound_packets", candidate.outboundPacketCount)
                put("inbound_packets", candidate.inboundPacketCount)
                put("total_observed_bytes", candidate.totalObservedBytes)
                put("average_packet_bytes", candidate.averagePacketLengthBytes)
                put("min_packet_bytes", candidate.minPacketLengthBytes)
                put("max_packet_bytes", candidate.maxPacketLengthBytes)
                put("first_observed_at_ms", candidate.firstObservedAtEpochMs)
                put("last_observed_at_ms", candidate.lastObservedAtEpochMs)
            })
        }
        val preferences = getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE)
        val sessionJson = sessionJsonOverride
            ?: session?.let { endpointObservationSessionJson(it.summary()) }
            ?: run {
                recoverInterruptedEndpointObservationSession()
                preferences.getString(KEY_LAST_ENDPOINT_SESSION_JSON, null)
            }
        if (session != null && sessionJson != null && session.summary().endedAtEpochMs == null) {
            preferences.edit().putString(KEY_ACTIVE_ENDPOINT_SESSION_JSON, sessionJson).commit()
        }
        sendBroadcast(Intent(ACTION_ENDPOINTS).setPackage(packageName).apply {
            putExtra(EXTRA_ENDPOINTS_ENABLED, session != null || sessionJson != null)
            putExtra(EXTRA_ENDPOINTS_JSON, payload.toString())
            if (sessionJson != null) putExtra(EXTRA_ENDPOINT_SESSION_JSON, sessionJson)
        })
    }

    private fun publishState(state: String, error: String?, stopRequestId: String? = null) {
        GniEventRepository.record(
            this,
            GniSourceAdapters.tunnel(
                state = state,
                error = error,
                sourceSessionId = gniSourceSessionId ?: endpointObservationSession?.sessionId,
                occurredAtEpochMs = System.currentTimeMillis(),
                receivedAtElapsedRealtimeMs = SystemClock.elapsedRealtime()
            )
        )
        getSharedPreferences(VPN_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_TUNNEL_STATE, state)
            .putString(KEY_LAST_TUNNEL_ERROR, error)
            .commit()
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).apply {
            putExtra(EXTRA_STATE, state)
            if (error != null) putExtra(EXTRA_ERROR, error)
            if (stopRequestId != null) putExtra(EXTRA_STOP_REQUEST_ID, stopRequestId)
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Tunnel de diagnostic NOVA PING",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "État du tunnel VPN démarré par l'utilisateur"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, NovaVpnService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this, 4202, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("NOVA PING — tunnel en démarrage")
            .setContentText("Initialisation du moteur HEV pour le jeu choisi")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(0, "Arrêter", stopPendingIntent)
            .build()
    }
}
