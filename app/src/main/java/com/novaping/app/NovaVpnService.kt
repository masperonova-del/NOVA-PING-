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
        const val ACTION_SET_GAME_PHASE = "com.novaping.app.action.SET_GAME_PHASE"
        const val EXTRA_GAME_PHASE = "game_phase"
        const val EXTRA_PHASE_EVIDENCE_JSON = "endpoint_phase_evidence_json"
        const val EXTRA_PHASE_ERROR = "game_phase_error"
        const val ACTION_ENDPOINTS = "com.novaping.app.action.ENDPOINT_OBSERVATIONS"
        const val EXTRA_STATE = "state"
        const val EXTRA_ERROR = "error"
        const val EXTRA_STOP_REQUEST_ID = "stop_request_id"
        const val EXTRA_TRANSPORT_STATUS = "mobile_transport_status"
        const val EXTRA_ENDPOINT_OBSERVATION_OPT_IN = "endpoint_observation_opt_in"
        const val EXTRA_ENDPOINTS_JSON = "endpoint_observations_json"
        const val EXTRA_ENDPOINTS_ENABLED = "endpoint_observations_enabled"
        const val EXTRA_ENDPOINT_SESSION_JSON = "endpoint_observation_session_json"
        internal const val VPN_PREFERENCES = "nova_ping_vpn"
        internal const val KEY_MOBILE_TRANSPORT_STATUS = "mobile_transport_status"
        private const val CHANNEL_ID = "nova_ping_vpn"
        private const val NOTIFICATION_ID = 4201
        private const val KEY_SELECTED_GAME_PACKAGE = "selected_game_package"
        private const val KEY_LAST_TUNNEL_STATE = "last_tunnel_state"
        private const val KEY_LAST_TUNNEL_ERROR = "last_tunnel_error"
        private const val KEY_LAST_ENDPOINT_SESSION_JSON = "last_endpoint_observation_session_json"
        private const val KEY_ACTIVE_ENDPOINT_SESSION_JSON = "active_endpoint_observation_session_json"
        private const val TUN_IPV4 = "198.18.0.1"
        private const val TUN_IPV6 = "fc00::1"
        private const val HEV_READINESS_TIMEOUT_MS = 15_000L

        // Process-local proof only: persisted tunnel state is diagnostic history, not liveness.
        @Volatile private var liveTunnelEstablished = false

        internal fun isTunnelLiveInProcess(): Boolean = liveTunnelEstablished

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
        when (intent?.action) {
            ACTION_STOP -> {
                pendingStopRequestId = intent.getStringExtra(EXTRA_STOP_REQUEST_ID)
                if (!tunnelEstablished && engineThread == null && bridge == null && tunDescriptor == null) {
                    publishState("stopped", null, pendingStopRequestId)
                    pendingStopRequestId = null
                    stopSelf(startId)
                } else {
                    stopTunnel()
                }
                return START_NOT_STICKY
            }
            ACTION_REQUEST_ENDPOINTS -> {
                publishEndpointObservations()
                if (!tunnelEstablished && engineThread?.isAlive != true) stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_SET_GAME_PHASE -> {
                val requested = intent.getStringExtra(EXTRA_GAME_PHASE)
                    ?.let { runCatching { GameSessionPhase.valueOf(it) }.getOrNull() }
                val session = endpointObservationSession
                if (tunnelEstablished && session != null && requested != null &&
                    requested != GameSessionPhase.UNKNOWN && session.markPhase(requested)
                ) {
                    publishEndpointObservations()
                } else {
                    sendBroadcast(Intent(ACTION_ENDPOINTS).setPackage(packageName).apply {
                        putExtra(EXTRA_ENDPOINTS_ENABLED, session != null)
                        putExtra(EXTRA_PHASE_ERROR, "Marqueur refusé : tunnel ou observation indisponible.")
                    })
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (tunnelEstablished || engineThread?.isAlive == true) return START_NOT_STICKY
                endpointObservationOptInForStart =
                    intent.getBooleanExtra(EXTRA_ENDPOINT_OBSERVATION_OPT_IN, false)
                VpnDiagnostics.tracker.beginSession()
                terminalState = null
                terminalError = null
                try {
                    VpnDiagnostics.tracker.setStartupStage("FOREGROUND_NOTIFICATION")
                    startForeground(NOTIFICATION_ID, buildNotification())
                    startTunnel()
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
                    bridge?.close()
                    bridge = null
                    tunDescriptor?.let { fd ->
                        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    }
                    tunDescriptor = null
                    tunnelEstablished = false
                    liveTunnelEstablished = false
                    engineStarted = false
                    engineThread = null
                    finishEndpointObservationSession("start_failed")
                    endpointObservationOptInForStart = false
                    stopping.set(false)
                    publishState("error", terminalError)
                    VpnDiagnostics.finish(this)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            else -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun startTunnel() {
        VpnDiagnostics.tracker.setStartupStage("VPN_AUTHORIZATION")
        val vpnAuthorizationPresent = VpnService.prepare(this) == null
        VpnDiagnostics.tracker.recordVpnAuthorizationAtStart(vpnAuthorizationPresent)
        check(vpnAuthorizationPresent) {
            "Le consentement VPN Android est requis avant le démarrage"
        }
        VpnDiagnostics.tracker.setStartupStage("GAME_SELECTION")
        val gamePackage = readSelectedGamePackage(this)
            ?: throw IllegalStateException("Aucun jeu installé n'est sélectionné")
        // Android VPN consent authorizes the tunnel only. Endpoint observation
        // requires the separate in-app opt-in passed with ACTION_START.
        recoverInterruptedEndpointObservationSession()
        endpointObservationSession?.clear()
        endpointObservationSession = if (endpointObservationOptInForStart) {
            GameEndpointObservationSession(
                gameId = GameCatalog.findByPackageName(gamePackage).id,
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

        VpnDiagnostics.tracker.setStartupStage("NETWORK_SELECTION")
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val mobileLockRequested = getSharedPreferences(
            "nova_mobile_data_lock", Context.MODE_PRIVATE
        ).getBoolean("enabled", false)
        val selectedPathHandle = NovaPathIntelligence.readSelectedNetworkHandle(this)
        val pathSelectionRequested = selectedPathHandle != null
        mobileTransportPreferenceEnabled = mobileLockRequested || pathSelectionRequested
        publishMobileTransportStatus(if (mobileTransportPreferenceEnabled) "selecting" else "disabled")

        val selectedNetwork = when {
            selectedPathHandle != null -> {
                val network = connectivity.allNetworks.firstOrNull {
                    it.networkHandle == selectedPathHandle
                } ?: run {
                    publishMobileTransportStatus("selected_network_unavailable")
                    throw IllegalStateException(
                        "Le réseau choisi par NOVA PATH n'est plus disponible. Relance la comparaison avant de démarrer le tunnel."
                    )
                }
                val caps = connectivity.getNetworkCapabilities(network)
                val supported = caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                if (!supported) {
                    publishMobileTransportStatus("selected_network_unvalidated")
                    throw IllegalStateException(
                        "Le réseau choisi n'est plus validé par Android. Aucun basculement automatique ne sera effectué."
                    )
                }
                network
            }
            mobileLockRequested -> connectivity.allNetworks
                .mapNotNull { network ->
                    val capabilities = connectivity.getNetworkCapabilities(network)
                    if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    ) {
                        network to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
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
            else -> null
        }

        preferredMobileNetwork = selectedNetwork
        // The selected Android Network is valid only for its current lifecycle.
        // Consume the persisted handle once so a later service restart cannot reuse stale identity.
        if (pathSelectionRequested) NovaPathIntelligence.clearSelectedNetwork(this)

        VpnDiagnostics.tracker.setStartupStage("NETWORK_CONFIGURATION")
        val underlying = selectedNetwork ?: connectivity.activeNetwork
            ?: throw IllegalStateException("Aucun réseau Internet actif")
        val underlyingCapabilities = connectivity.getNetworkCapabilities(underlying)
        val underlyingLabel = when {
            underlyingCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            underlyingCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Données mobiles"
            else -> "Autre"
        }
        endpointObservationSession?.setNetworkIdentity(underlyingLabel, underlying.networkHandle)
        VpnDiagnostics.tracker.setNetworkPathConfiguration(
            transport = underlyingLabel,
            selectionSource = when {
                pathSelectionRequested -> "NOVA PATH"
                mobileLockRequested -> "Mobile Data Lock"
                else -> "Réseau Android par défaut"
            },
            gamePackageRouted = true,
            selectionLockEnabled = mobileTransportPreferenceEnabled
        )
        VpnDiagnostics.tracker.setStartupStage("DNS_CONFIGURATION")
        val linkProperties: LinkProperties = connectivity.getLinkProperties(underlying)
            ?: throw IllegalStateException("Configuration du réseau indisponible")
        val dnsServer = linkProperties.dnsServers.firstOrNull()
            ?: throw IllegalStateException("Aucun serveur DNS numérique fourni par le réseau")

        VpnDiagnostics.tracker.setStartupStage("SOCKS5_BRIDGE_START")
        val resolver = ProtectedDnsResolver(
            resolverAddress = dnsServer,
            protectDatagramSocket = { protectSocket(it, "DNS_UDP", upstreamSocketsRequireProtection) },
            protectTcpSocket = { protectSocket(it, "DNS_TCP", upstreamSocketsRequireProtection) },
            verifyDatagramSocketLocalAddress = { verifySelectedNetworkLocalAddress("DNS_UDP", it) },
            verifyTcpSocketLocalAddress = { verifySelectedNetworkLocalAddress("DNS_TCP", it) }
        )
        val localBridge = LocalSocks5Bridge(
            protectUpstreamSocket = { protectSocket(it, "TCP_CONNECT", upstreamSocketsRequireProtection) },
            bindAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            protectUpstreamDatagramSocket = { protectSocket(it, "UDP_RELAY", upstreamSocketsRequireProtection) },
            verifyUpstreamTcpLocalAddress = { verifySelectedNetworkLocalAddress("TCP_CONNECT", it) },
            verifyUpstreamUdpLocalAddress = { verifySelectedNetworkLocalAddress("UDP_RELAY", it) },
            protectedDnsResolver = resolver
        )
        bridge = localBridge
        val socksPort = localBridge.start()
        VpnDiagnostics.tracker.setBridgeState("Prêt")

        VpnDiagnostics.tracker.setStartupStage("TUN_CONFIGURATION")
        val builder = Builder()
            .setSession("NOVA PING — diagnostic réseau")
            .setMtu(1500)
            .addAddress(TUN_IPV4, 32)
            .addAddress(TUN_IPV6, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addAllowedApplication(gamePackage)
        // The game package is explicitly included in this per-app VPN route.

        VpnDiagnostics.tracker.recordVpnUnderlyingNetworkConfigured(false)
        // Configure the VPN's underlying network before establish().
        // VpnService.setUnderlyingNetworks() is only valid after the VPN is established.
        if (selectedNetwork != null) {
            try {
                builder.setUnderlyingNetworks(arrayOf(selectedNetwork))
                VpnDiagnostics.tracker.recordVpnUnderlyingNetworkConfigured(true)
                publishMobileTransportStatus("selected")
            } catch (error: Exception) {
                publishMobileTransportStatus("selection_failed")
                throw IllegalStateException(
                    "Impossible de configurer le réseau mobile sous-jacent du VPN.",
                    error
                )
            }
        }

        VpnDiagnostics.tracker.setStartupStage("TUN_ESTABLISHMENT")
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

        VpnDiagnostics.tracker.setStartupStage("HEV_CONFIGURATION")
        val config = HevTunnelConfig.create(socksPort, localBridge.credentials)
        VpnDiagnostics.tracker.setStartupStage("HEV_LIBRARY_CHECK")
        check(HevTunnelNative.isAvailable()) {
            "Bibliothèque HEV indisponible pour cette architecture"
        }

        stopping.set(false)
        tunnelEstablished = true
        liveTunnelEstablished = true
        if (mobileTransportPreferenceEnabled && selectedNetwork != null) {
            registerPreferredMobileNetworkMonitor(connectivity, selectedNetwork)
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
        VpnDiagnostics.tracker.setStartupStage("HEV_START_RESERVATION")
        check(HevTunnelNative.prepareStart()) {
            "Impossible de réserver le démarrage natif HEV"
        }
        VpnDiagnostics.tracker.setStartupStage("HEV_THREAD_START")
        try {
            thread.start()
        } catch (error: Throwable) {
            HevTunnelNative.cancelPreparedStart()
            throw error
        }
        VpnDiagnostics.tracker.setStartupStage("HEV_READINESS")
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
                        VpnDiagnostics.tracker.setStartupStage("READY")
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
                            // This timeout happens asynchronously, outside ACTION_START's catch block.
                            // Record it explicitly so the diagnostic report identifies HEV_READINESS.
                            VpnDiagnostics.tracker.recordStartupFailure(IllegalStateException(message))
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
            while (metadataPolling.get()) {
                try {
                    var drainedThisCycle = 0
                    // One native call returns at most 64 records. Drain up to eight
                    // batches per cycle so bursts are consumed promptly without an
                    // unbounded loop that could starve the VPN service thread.
                    while (metadataPolling.get() &&
                        drainedThisCycle < HevMetadataNative.MAX_DRAIN_CYCLE_RECORDS
                    ) {
                        val remaining = HevMetadataNative.MAX_DRAIN_CYCLE_RECORDS - drainedThisCycle
                        val records = HevMetadataNative.drainAvailable(
                            minOf(64, remaining)
                        ).get(1, TimeUnit.SECONDS)
                        if (records.isEmpty()) break
                        records.forEach { record ->
                            // Keep only validated public endpoint headers in the bounded,
                            // in-memory session registry; never persist or log addresses.
                            endpointObservationSession?.record(record, System.currentTimeMillis())
                            VpnDiagnostics.tracker.recordHevPacket(
                                transport = record.transport,
                                direction = record.direction,
                                packetLengthBytes = record.packetLengthBytes
                            )
                        }
                        drainedThisCycle += records.size
                        if (records.size < minOf(64, remaining)) break
                    }
                    val observerStats = HevMetadataNative.observerStats().get(1, TimeUnit.SECONDS)
                    VpnDiagnostics.tracker.setHevObserverStats(observerStats)
                    // Short idle delay; backlog cycles are capped above for fairness.
                    Thread.sleep(if (drainedThisCycle == 0) 50L else 10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (_: LinkageError) {
                    VpnDiagnostics.tracker.recordHevMetadataPollingFailure()
                    try {
                        Thread.sleep(500L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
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
        val selectedCapabilities = connectivity.getNetworkCapabilities(selectedNetwork)
            ?: throw IllegalStateException("Le réseau sélectionné n'expose plus ses capacités.")
        val selectedTransport = when {
            selectedCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                NetworkCapabilities.TRANSPORT_WIFI
            selectedCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                NetworkCapabilities.TRANSPORT_CELLULAR
            else -> throw IllegalStateException("Le transport sélectionné n'est ni Wi-Fi ni mobile.")
        }
        val request = NetworkRequest.Builder()
            .addTransportType(selectedTransport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network != selectedNetwork) return
                failClosedForPreferredNetworkChange(selectedNetwork, "selected_network_lost")
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities
            ) {
                if (network != selectedNetwork) return
                val networkStillUsable =
                    capabilities.hasTransport(selectedTransport) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (!networkStillUsable) {
                    failClosedForPreferredNetworkChange(selectedNetwork, "selected_network_unusable")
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
        val stillAvailable = capabilities != null &&
            capabilities.hasTransport(selectedTransport) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (!stillAvailable) {
            publishMobileTransportStatus("selected_network_lost")
            throw IllegalStateException(
                "Le réseau choisi a disparu pendant le démarrage du tunnel."
            )
        }
    }

    private fun failClosedForPreferredNetworkChange(
        selectedNetwork: Network,
        reason: String
    ) {
        mainHandler.post {
            if (!NovaPathIntelligence.shouldStopAfterSelectedNetworkLoss(
                    isSelectedNetwork = preferredMobileNetwork == selectedNetwork,
                    selectionLockEnabled = mobileTransportPreferenceEnabled,
                    tunnelEstablished = tunnelEstablished
                )
            ) return@post

            val message = if (reason == "selected_network_lost") {
                "Le réseau choisi par NOVA PATH a disparu. NOVA PING arrête le tunnel plutôt que de basculer silencieusement."
            } else {
                "Le réseau choisi par NOVA PATH a perdu sa validation Internet. NOVA PING arrête le tunnel plutôt que de basculer silencieusement."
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
    private fun bindToPreferredMobileNetwork(socket: Socket, purpose: String): Boolean {
        if (!mobileTransportPreferenceEnabled) {
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "not_requested")
            return true
        }
        val network = preferredMobileNetwork ?: run {
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "missing_selected_network")
            return false
        }
        return try {
            network.bindSocket(socket)
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "bound")
            publishMobileTransportStatus("bound")
            true
        } catch (_: Exception) {
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "bind_failed")
            publishMobileTransportStatus("bind_failed")
            false
        }
    }

    private fun bindToPreferredMobileNetwork(socket: DatagramSocket, purpose: String): Boolean {
        if (!mobileTransportPreferenceEnabled) {
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "not_requested")
            return true
        }
        val network = preferredMobileNetwork ?: run {
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "missing_selected_network")
            return false
        }
        return try {
            network.bindSocket(socket)
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "bound")
            publishMobileTransportStatus("bound")
            true
        } catch (_: Exception) {
            VpnDiagnostics.tracker.recordSocketNetworkBinding(purpose, "bind_failed")
            publishMobileTransportStatus("bind_failed")
            false
        }
    }

    /**
     * Compares the connected socket's assigned source address with the selected
     * Android Network LinkProperties. Only the aggregate outcome is retained.
     * This is stronger than bindSocket acceptance, but is not packet-capture proof.
     */
    private fun verifySelectedNetworkLocalAddress(purpose: String, localAddress: InetAddress): Boolean {
        if (!mobileTransportPreferenceEnabled) {
            VpnDiagnostics.tracker.recordSocketLocalAddressVerification(purpose, "not_requested")
            return true
        }
        val network = preferredMobileNetwork
        val properties = network?.let { connectivityManager?.getLinkProperties(it) }
        val expectedAddresses = properties?.linkAddresses?.map { it.address }.orEmpty()
        val outcome = when {
            network == null || properties == null || localAddress.isAnyLocalAddress -> "unavailable"
            expectedAddresses.any { it == localAddress } -> "matched"
            else -> "mismatch"
        }
        VpnDiagnostics.tracker.recordSocketLocalAddressVerification(purpose, outcome)
        if (outcome == "mismatch") publishMobileTransportStatus("local_address_mismatch")
        return NovaPathIntelligence.isSocketSourceAddressAccepted(outcome)
    }

    private fun protectSocket(
        socket: Socket,
        purpose: String,
        requiresProtection: Boolean
    ): Boolean {
        val invalidPrecondition = socket.isClosed || socket.isConnected
        if (!requiresProtection) {
            // Per-app allowlisting keeps NOVA PING's upstream sockets outside the TUN.
            // When requested, explicitly bind those sockets to the selected physical network.
            val bound = bindToPreferredMobileNetwork(socket, purpose)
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
        return protected && bindToPreferredMobileNetwork(socket, purpose)
    }

    private fun protectSocket(
        socket: DatagramSocket,
        purpose: String,
        requiresProtection: Boolean
    ): Boolean {
        val invalidPrecondition = socket.isClosed || socket.isConnected
        if (!requiresProtection) {
            val bound = bindToPreferredMobileNetwork(socket, purpose)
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
        return protected && bindToPreferredMobileNetwork(socket, purpose)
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
        liveTunnelEstablished = false
        if (!tunnelEstablished && engineThread == null && bridge == null && tunDescriptor == null) return
        if (!stopping.compareAndSet(false, true)) return
        bridge?.close()
        bridge = null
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
        stopHevReadinessMonitor()
        val observationEndReason = when {
            terminalState == "replaced" -> "vpn_replaced"
            terminalError != null -> "vpn_error"
            else -> "vpn_stopped"
        }
        finishEndpointObservationSession(observationEndReason)
        endpointObservationOptInForStart = false
        bridge?.close()
        bridge = null
        tunDescriptor?.let { runCatching { ParcelFileDescriptor.adoptFd(it).close() } }
        tunDescriptor = null
        engineThread = null
        engineStarted = false
        tunnelEstablished = false
        liveTunnelEstablished = false
        unregisterPreferredMobileNetworkMonitor()
        preferredMobileNetwork = null
        mobileTransportPreferenceEnabled = false
        val transportStatus = getSharedPreferences(
            VPN_PREFERENCES, Context.MODE_PRIVATE
        ).getString(KEY_MOBILE_TRANSPORT_STATUS, null)
        if (transportStatus != "mobile_lost" && transportStatus != "selected_network_lost") {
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

    override fun onRevoke() {
        VpnDiagnostics.tracker.recordVpnRevocation()
        // Android revokes the current VpnService when another VPN takes ownership.
        // Publish this immediately: the engine may need time to unwind its native thread.
        terminalState = "replaced"
        terminalError = null
        liveTunnelEstablished = false
        publishState("replaced", "Un autre VPN a pris le relais. Le tunnel NOVA PING est arrêté.")
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        liveTunnelEstablished = false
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
        put("game_id", summary.gameId)
        put("session_id", summary.sessionId)
        put("started_at_ms", summary.startedAtEpochMs)
        put("snapshot_at_ms", System.currentTimeMillis())
        put("ended_at_ms", summary.endedAtEpochMs ?: JSONObject.NULL)
        put("end_reason", summary.endReason ?: JSONObject.NULL)
        put("total_recorded_observations", summary.totalRecordedObservations)
        put("retained_observations", summary.retainedObservations)
        put("evicted_observations", summary.evictedObservations)
        put("aggregated_endpoint_count", summary.aggregatedEndpointCount)
        put("dropped_phase_aggregate_observations", summary.droppedPhaseAggregateObservations)
        put("match_window_id", summary.matchWindowId ?: JSONObject.NULL)
        put("match_started_at_ms", summary.matchStartedAtEpochMs ?: JSONObject.NULL)
        put("match_ended_at_ms", summary.matchEndedAtEpochMs ?: JSONObject.NULL)
        put("network_label", summary.networkLabel)
        put("network_handle", summary.networkHandle)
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
        val payload = JSONArray()
        session?.candidates()?.forEach { candidate ->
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
        val evidencePayload = JSONArray()
        session?.evaluatePhaseEvidence()?.forEach { evidence ->
            evidencePayload.put(JSONObject().apply {
                put("address", evidence.endpoint)
                put("port", evidence.port)
                put("transport", evidence.transport.name)
                put("match_observations", evidence.matchObservationCount)
                put("lobby_observations", evidence.lobbyObservationCount)
                put("match_windows", evidence.distinctMatchWindows)
                put("vpn_sessions", evidence.distinctVpnSessions)
                put("inbound_match_packets", evidence.inboundMatchPackets)
                put("outbound_match_packets", evidence.outboundMatchPackets)
                put("match_share", evidence.matchShare)
                put("score", evidence.score)
                put("level", evidence.level.name)
                put("explanation", evidence.explanation)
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
            putExtra(EXTRA_PHASE_EVIDENCE_JSON, evidencePayload.toString())
            if (session != null) putExtra(EXTRA_GAME_PHASE, session.currentPhase().name)
            if (sessionJson != null) putExtra(EXTRA_ENDPOINT_SESSION_JSON, sessionJson)
        })
    }

    private fun publishState(state: String, error: String?, stopRequestId: String? = null) {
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

    private fun phaseMarkerPendingIntent(
        phase: GameSessionPhase,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(this, NovaVpnService::class.java)
            .setAction(ACTION_SET_GAME_PHASE)
            .putExtra(EXTRA_GAME_PHASE, phase.name)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, NovaVpnService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this, 4202, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("NOVA PING — tunnel de jeu actif")
            .setContentText("Marque le lobby et les matchs depuis cette notification")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(0, "Lobby", phaseMarkerPendingIntent(GameSessionPhase.LOBBY, 4210))
            .addAction(0, "Début match", phaseMarkerPendingIntent(GameSessionPhase.MATCH, 4211))
            .addAction(0, "Fin match", phaseMarkerPendingIntent(GameSessionPhase.POST_MATCH, 4212))
            .addAction(0, "Arrêter", stopPendingIntent)
            .build()
    }
}
