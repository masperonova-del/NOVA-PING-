package com.novaping.app

import android.content.Context

/**
 * In-memory, header-free tunnel diagnostics.
 *
 * Only aggregate counters, lifecycle states and fixed failure categories are kept.
 * Hostnames, IP addresses, ports, payloads and packet contents are never recorded.
 */
internal class VpnDiagnosticTracker {
    private var active = false
    private var tunnelState = "Aucune session"
    private var bridgeState = "Non démarré"
    private var tunState = "Non établi"
    private var engineState = "Non démarré"
    private var engineExitCode: Int? = null
    private var startupStage = "Non démarré"
    private var startupFailureStage: String? = null
    private var startupFailureType: String? = null
    private var startupCauseType: String? = null

    private var dnsAttempts = 0
    private var dnsSuccesses = 0
    private var dnsFailures = 0
    private var lastDns = "Non testé"
    private val dnsFailureCategories = linkedMapOf<String, Int>()

    private var tcpAttempts = 0
    private var upstreamSocketConnectCalls = 0
    private var upstreamSocketConnectSuccesses = 0
    private var upstreamSocketConnectFailures = 0
    private val upstreamSocketConnectFailureCategories = linkedMapOf<String, Int>()
    private var tcpSuccesses = 0
    private var tcpFailures = 0
    private var tcpProtectionFailures = 0
    private var lastTcp = "Non testé"
    private val tcpFailureCategories = linkedMapOf<String, Int>()
    private val socketProtectionResults = linkedMapOf<String, MutableMap<String, Int>>()
    private val socketNetworkBindingResults = linkedMapOf<String, MutableMap<String, Int>>()
    private val socketLocalAddressVerificationResults = linkedMapOf<String, MutableMap<String, Int>>()
    private val socketProtectionInvalidPreconditions = linkedMapOf<String, Int>()
    private val socketProtectionContexts = linkedMapOf<String, Int>()
    private val socketProtectionRejectedWithAuthorizationPresent = linkedMapOf<String, Int>()
    private val socketProtectionRejectedWithAuthorizationMissing = linkedMapOf<String, Int>()
    private var vpnAuthorizationAtStart = "non vérifiée"
    private var vpnRevocationEvents = 0

    private var networkPathTransport = "non déterminé"
    private var networkPathSelectionSource = "aucune"
    private var networkPathUnderlyingConfigured = false
    private var networkPathGamePackageRouted = false
    private var networkPathSelectionLockEnabled = false

    private var authSuccesses = 0
    private var authFailures = 0

    private var udpAssociations = 0
    private var udpAssociationFailures = 0
    private var udpOutbound = 0
    private var udpInbound = 0
    private var udpSendFailures = 0
    private var udpDrops = 0

    // HEV metadata is reduced immediately to transport/direction/size totals.
    // Remote addresses, ports and packet payloads are never stored here.
    private var hevTcpOutboundPackets = 0L
    private var hevTcpInboundPackets = 0L
    private var hevUdpOutboundPackets = 0L
    private var hevUdpInboundPackets = 0L
    private var hevTcpOutboundBytes = 0L
    private var hevTcpInboundBytes = 0L
    private var hevUdpOutboundBytes = 0L
    private var hevUdpInboundBytes = 0L
    private var hevMetadataDroppedInputSamples = 0L
    private var hevMetadataDroppedOutputSamples = 0L
    private var hevMetadataPollingFailures = 0L
    private var hevObserverHookCalls = 0L
    private var hevObserverNoLocalAddress = 0L
    private var hevObserverReaderFailures = 0L
    private var hevObserverTapUnavailable = 0L
    private var hevObserverInputCalls = 0L
    private var hevObserverOutputCalls = 0L
    private var hevObserverParseRejectedInput = 0L
    private var hevObserverParseRejectedOutput = 0L
    private var hevObserverQueueAcceptedInput = 0L
    private var hevObserverQueueAcceptedOutput = 0L

    @Synchronized
    fun beginSession() {
        active = true
        tunnelState = "Démarrage"
        bridgeState = "Non démarré"
        tunState = "Non établi"
        engineState = "En attente"
        engineExitCode = null
        startupStage = "SESSION_INITIALIZATION"
        startupFailureStage = null
        startupFailureType = null
        startupCauseType = null

        dnsAttempts = 0
        dnsSuccesses = 0
        dnsFailures = 0
        lastDns = "Non testé"
        dnsFailureCategories.clear()

        tcpAttempts = 0
        upstreamSocketConnectCalls = 0
        upstreamSocketConnectSuccesses = 0
        upstreamSocketConnectFailures = 0
        upstreamSocketConnectFailureCategories.clear()
        tcpSuccesses = 0
        tcpFailures = 0
        tcpProtectionFailures = 0
        lastTcp = "Non testé"
        tcpFailureCategories.clear()
        socketProtectionResults.clear()
        socketNetworkBindingResults.clear()
        socketLocalAddressVerificationResults.clear()
        socketProtectionInvalidPreconditions.clear()
        socketProtectionContexts.clear()
        socketProtectionRejectedWithAuthorizationPresent.clear()
        socketProtectionRejectedWithAuthorizationMissing.clear()
        vpnAuthorizationAtStart = "non vérifiée"
        vpnRevocationEvents = 0

        networkPathTransport = "non déterminé"
        networkPathSelectionSource = "aucune"
        networkPathUnderlyingConfigured = false
        networkPathGamePackageRouted = false
        networkPathSelectionLockEnabled = false

        authSuccesses = 0
        authFailures = 0
        udpAssociations = 0
        udpAssociationFailures = 0
        udpOutbound = 0
        udpInbound = 0
        udpSendFailures = 0
        udpDrops = 0
        hevTcpOutboundPackets = 0L
        hevTcpInboundPackets = 0L
        hevUdpOutboundPackets = 0L
        hevUdpInboundPackets = 0L
        hevTcpOutboundBytes = 0L
        hevTcpInboundBytes = 0L
        hevUdpOutboundBytes = 0L
        hevUdpInboundBytes = 0L
        hevMetadataDroppedInputSamples = 0L
        hevMetadataDroppedOutputSamples = 0L
        hevMetadataPollingFailures = 0L
        hevObserverHookCalls = 0L
        hevObserverNoLocalAddress = 0L
        hevObserverReaderFailures = 0L
        hevObserverTapUnavailable = 0L
        hevObserverInputCalls = 0L
        hevObserverOutputCalls = 0L
        hevObserverParseRejectedInput = 0L
        hevObserverParseRejectedOutput = 0L
        hevObserverQueueAcceptedInput = 0L
        hevObserverQueueAcceptedOutput = 0L
    }

    @Synchronized fun isSessionActive(): Boolean = active
    @Synchronized fun setTunnelState(value: String) { tunnelState = safeState(value) }
    @Synchronized fun setBridgeState(value: String) { bridgeState = safeState(value) }
    @Synchronized fun setTunState(value: String) { tunState = safeState(value) }
    @Synchronized fun setEngineState(value: String) { engineState = safeState(value) }
    @Synchronized fun setStartupStage(value: String) { startupStage = safeCategory(value) }

    @Synchronized
    fun recordStartupFailure(error: Throwable) {
        startupFailureStage = startupStage
        startupFailureType = safeTypeName(error)
        var root: Throwable? = error.cause
        var depth = 0
        while (root?.cause != null && root !== root.cause && depth < 8) {
            root = root.cause
            depth++
        }
        startupCauseType = root?.let(::safeTypeName)
    }

    @Synchronized
    fun recordEngineExit(code: Int) {
        engineExitCode = code
        engineState = if (code == 0) "Arrêt normal" else "Arrêt avec erreur"
    }

    @Synchronized
    fun recordEngineFailure() {
        engineState = "Exception native"
    }

    @Synchronized
    fun recordDnsAttempt() {
        dnsAttempts++
        lastDns = "Requête en cours"
    }

    @Synchronized
    fun recordDnsSuccess() {
        dnsSuccesses++
        lastDns = "Réponse valide"
    }

    @Synchronized
    fun recordDnsFailure(category: String) {
        dnsFailures++
        val safe = safeCategory(category)
        lastDns = "Échec ($safe)"
        dnsFailureCategories[safe] = (dnsFailureCategories[safe] ?: 0) + 1
    }

    @Synchronized
    fun recordTcpAttempt() {
        tcpAttempts++
        lastTcp = "Connexion en cours"
    }

    @Synchronized
    fun recordUpstreamSocketConnectAttempt() {
        upstreamSocketConnectCalls++
    }

    @Synchronized
    fun recordUpstreamSocketConnectSuccess() {
        upstreamSocketConnectSuccesses++
    }

    @Synchronized
    fun recordUpstreamSocketConnectFailure(category: String) {
        upstreamSocketConnectFailures++
        val safe = safeCategory(category)
        upstreamSocketConnectFailureCategories[safe] =
            (upstreamSocketConnectFailureCategories[safe] ?: 0) + 1
    }

    @Synchronized
    fun recordTcpSuccess() {
        tcpSuccesses++
        lastTcp = "Connexion établie"
    }

    @Synchronized
    fun recordTcpFailure(category: String) {
        tcpFailures++
        val safe = safeCategory(category)
        if (safe == "protect_rejected") tcpProtectionFailures++
        lastTcp = "Échec ($safe)"
        tcpFailureCategories[safe] = (tcpFailureCategories[safe] ?: 0) + 1
    }

    @Synchronized
    fun recordVpnAuthorizationAtStart(present: Boolean) {
        vpnAuthorizationAtStart = if (present) "présente" else "absente"
    }

    @Synchronized
    fun setNetworkPathConfiguration(
        transport: String,
        selectionSource: String,
        gamePackageRouted: Boolean,
        selectionLockEnabled: Boolean
    ) {
        networkPathTransport = when (transport) {
            "Wi-Fi", "Données mobiles", "Autre" -> transport
            else -> "non déterminé"
        }
        networkPathSelectionSource = when (selectionSource) {
            "NOVA PATH", "Mobile Data Lock", "Réseau Android par défaut" -> selectionSource
            else -> "aucune"
        }
        networkPathGamePackageRouted = gamePackageRouted
        networkPathSelectionLockEnabled = selectionLockEnabled
    }

    @Synchronized
    fun recordVpnUnderlyingNetworkConfigured(configured: Boolean) {
        networkPathUnderlyingConfigured = configured
    }

    private fun totalSocketOutcome(
        values: Map<String, Map<String, Int>>,
        outcome: String
    ): Int = values.values.sumOf { it[outcome] ?: 0 }

    private fun networkPathVerdict(): String {
        val bindFailures = totalSocketOutcome(socketNetworkBindingResults, "bind_failed") +
            totalSocketOutcome(socketNetworkBindingResults, "missing_selected_network")
        val addressMismatches = totalSocketOutcome(socketLocalAddressVerificationResults, "mismatch")
        if (bindFailures > 0 || addressMismatches > 0) return "MISMATCH"
        val bound = totalSocketOutcome(socketNetworkBindingResults, "bound")
        val matched = totalSocketOutcome(socketLocalAddressVerificationResults, "matched")
        val addressChecksUnavailable =
            totalSocketOutcome(socketLocalAddressVerificationResults, "unavailable") +
                totalSocketOutcome(socketLocalAddressVerificationResults, "not_requested")
        val bindingsNotRequested = totalSocketOutcome(socketNetworkBindingResults, "not_requested")
        return when {
            networkPathSelectionSource == "Réseau Android par défaut" ->
                "PARTIAL — réseau Android par défaut, sans liaison explicite"
            networkPathUnderlyingConfigured &&
                networkPathGamePackageRouted &&
                networkPathSelectionSource != "aucune" &&
                bound > 0 && matched > 0 && addressChecksUnavailable == 0 && bindingsNotRequested == 0 ->
                "SOCKET_PATH_MATCHED — sockets amont vérifiés, pas de preuve paquet par paquet CODM"
            else -> "PARTIAL — preuves de liaison ou de source insuffisantes"
        }
    }

    @Synchronized
    fun recordVpnRevocation() {
        vpnRevocationEvents++
    }

    @Synchronized
    fun recordSocketProtectionAuthorization(
        purpose: String,
        outcome: String,
        authorizationPresent: Boolean
    ) {
        if (outcome == "protected") return
        val safePurpose = safeCategory(purpose)
        val counts = if (authorizationPresent) {
            socketProtectionRejectedWithAuthorizationPresent
        } else {
            socketProtectionRejectedWithAuthorizationMissing
        }
        counts[safePurpose] = (counts[safePurpose] ?: 0) + 1
    }

    @Synchronized
    fun recordSocketProtection(purpose: String, outcome: String, invalidPrecondition: Boolean) {
        val safePurpose = safeCategory(purpose)
        val safeOutcome = when (outcome) {
            "protected", "rejected", "bypassed_per_app_allowlist",
            "security_exception", "invalid_socket", "exception" -> outcome
            else -> "other"
        }
        val results = socketProtectionResults.getOrPut(safePurpose) { linkedMapOf() }
        results[safeOutcome] = (results[safeOutcome] ?: 0) + 1
        if (invalidPrecondition) {
            socketProtectionInvalidPreconditions[safePurpose] =
                (socketProtectionInvalidPreconditions[safePurpose] ?: 0) + 1
        }
    }

    @Synchronized
    fun recordSocketNetworkBinding(purpose: String, outcome: String) {
        val safePurpose = safeCategory(purpose)
        val safeOutcome = when (outcome) {
            "bound", "not_requested", "missing_selected_network", "bind_failed" -> outcome
            else -> "other"
        }
        val results = socketNetworkBindingResults.getOrPut(safePurpose) { linkedMapOf() }
        results[safeOutcome] = (results[safeOutcome] ?: 0) + 1
    }

    @Synchronized
    fun recordSocketLocalAddressVerification(purpose: String, outcome: String) {
        val safePurpose = safeCategory(purpose)
        val safeOutcome = when (outcome) {
            "matched", "mismatch", "unavailable", "not_requested" -> outcome
            else -> "other"
        }
        val results = socketLocalAddressVerificationResults.getOrPut(safePurpose) { linkedMapOf() }
        results[safeOutcome] = (results[safeOutcome] ?: 0) + 1
    }

    @Synchronized
    fun recordSocketProtectionContext(
        purpose: String,
        outcome: String,
        authorizationPresentBefore: Boolean,
        authorizationPresentAfter: Boolean,
        tunnelEstablished: Boolean,
        tunDescriptorPresent: Boolean,
        engineStarted: Boolean,
        engineThreadAlive: Boolean,
        stopping: Boolean,
        socketClosed: Boolean,
        socketConnected: Boolean,
        socketBound: Boolean
    ) {
        if (outcome != "rejected") return
        val safePurpose = safeCategory(purpose)
        val key = "$safePurpose auth=${yesNo(authorizationPresentBefore)}>${yesNo(authorizationPresentAfter)} " +
            "TUN=${yesNo(tunnelEstablished)} fd=${yesNo(tunDescriptorPresent)} " +
            "HEV=${yesNo(engineStarted)} thread=${yesNo(engineThreadAlive)} " +
            "arrêt=${yesNo(stopping)} socket_closed=${yesNo(socketClosed)} " +
            "connected=${yesNo(socketConnected)} bound=${yesNo(socketBound)}"
        socketProtectionContexts[key] = (socketProtectionContexts[key] ?: 0) + 1
    }

    @Synchronized
    fun recordAuthentication(success: Boolean) {
        if (success) authSuccesses++ else authFailures++
    }

    @Synchronized
    fun recordUdpAssociationStarted() { udpAssociations++ }

    @Synchronized
    fun recordUdpAssociationFailure() { udpAssociationFailures++ }

    @Synchronized
    fun recordUdpOutbound() { udpOutbound++ }

    @Synchronized
    fun recordUdpInbound() { udpInbound++ }

    @Synchronized
    fun recordUdpSendFailure() { udpSendFailures++ }

    @Synchronized
    fun recordUdpDrop() { udpDrops++ }

    @Synchronized
    fun recordHevPacket(transport: Int, direction: Int, packetLengthBytes: Int) {
        if (packetLengthBytes <= 0) return
        val size = packetLengthBytes.toLong()
        when {
            transport == 6 && direction == 1 -> {
                hevTcpOutboundPackets++
                hevTcpOutboundBytes += size
            }
            transport == 6 && direction == 2 -> {
                hevTcpInboundPackets++
                hevTcpInboundBytes += size
            }
            transport == 17 && direction == 1 -> {
                hevUdpOutboundPackets++
                hevUdpOutboundBytes += size
            }
            transport == 17 && direction == 2 -> {
                hevUdpInboundPackets++
                hevUdpInboundBytes += size
            }
        }
    }

    @Synchronized
    fun setHevMetadataDroppedSamples(input: Long, output: Long) {
        hevMetadataDroppedInputSamples = input.coerceAtLeast(0L)
        hevMetadataDroppedOutputSamples = output.coerceAtLeast(0L)
    }

    @Synchronized
    fun setHevObserverStats(values: LongArray) {
        if (values.size != 12) return
        hevObserverHookCalls = values[0].coerceAtLeast(0L)
        hevObserverNoLocalAddress = values[1].coerceAtLeast(0L)
        hevObserverReaderFailures = values[2].coerceAtLeast(0L)
        hevObserverTapUnavailable = values[3].coerceAtLeast(0L)
        hevObserverInputCalls = values[4].coerceAtLeast(0L)
        hevObserverOutputCalls = values[5].coerceAtLeast(0L)
        hevObserverParseRejectedInput = values[6].coerceAtLeast(0L)
        hevObserverParseRejectedOutput = values[7].coerceAtLeast(0L)
        hevObserverQueueAcceptedInput = values[8].coerceAtLeast(0L)
        hevObserverQueueAcceptedOutput = values[9].coerceAtLeast(0L)
        hevMetadataDroppedInputSamples = values[10].coerceAtLeast(0L)
        hevMetadataDroppedOutputSamples = values[11].coerceAtLeast(0L)
    }

    @Synchronized
    fun recordHevMetadataPollingFailure() {
        hevMetadataPollingFailures++
    }

    @Synchronized
    fun report(): String = render()

    @Synchronized
    fun finish(): String {
        active = false
        if (tunnelState == "Démarrage") tunnelState = "Arrêté avant la fin du démarrage"
        return render()
    }

    @Synchronized
    private fun render(): String = buildString {
        appendLine("NOVA PING — RAPPORT DU TUNNEL")
        appendLine("Session : ${if (active) "active" else "terminée"}")
        appendLine("État : $tunnelState")
        appendLine("Pont SOCKS5 : $bridgeState")
        appendLine("Interface TUN Android : $tunState")
        append("Moteur HEV : $engineState")
        engineExitCode?.let { append(" (code $it)") }
        appendLine()
        appendLine("Étape de démarrage atteinte : $startupStage")
        appendLine("Étape de l'échec : ${startupFailureStage ?: "aucune enregistrée"}")
        appendLine("Type d'erreur : ${startupFailureType ?: "aucun"}")
        appendLine("Type de cause racine : ${startupCauseType ?: "aucune"}")
        appendLine("Autorisation VPN au démarrage : $vpnAuthorizationAtStart")
        appendLine("Événements de révocation Android : $vpnRevocationEvents")
        appendLine()
        appendLine("NETWORK PATH VERIFICATION :")
        appendLine("Transport physique retenu : $networkPathTransport")
        appendLine("Origine de la sélection : $networkPathSelectionSource")
        appendLine("Réseau sous-jacent paramétré dans Builder : ${if (networkPathUnderlyingConfigured) "oui" else "non"}")
        appendLine("Application de jeu ajoutée à la configuration VPN : ${if (networkPathGamePackageRouted) "oui" else "non"}")
        appendLine("Verrou de sélection actif : ${if (networkPathSelectionLockEnabled) "oui" else "non"}")
        appendLine("Verdict : ${networkPathVerdict()}")
        appendLine("Refus protect() avec autorisation présente : ${formatCategories(socketProtectionRejectedWithAuthorizationPresent)}")
        appendLine("Refus protect() avec autorisation absente : ${formatCategories(socketProtectionRejectedWithAuthorizationMissing)}")
        appendLine()
        appendLine("DNS SOCKS5 (résolution des noms) : $dnsSuccesses succès / $dnsAttempts essais / $dnsFailures échecs")
        appendLine("Dernier DNS : $lastDns")
        appendLine("Catégories DNS : ${formatCategories(dnsFailureCategories)}")
        appendLine()
        appendLine("Demandes SOCKS5 TCP CONNECT : $tcpSuccesses succès / $tcpAttempts demandes / $tcpFailures échecs")
        appendLine("Dernier TCP : $lastTcp")
        appendLine("Appels réels Socket.connect() : $upstreamSocketConnectCalls")
        appendLine("Connexions socket établies : $upstreamSocketConnectSuccesses")
        appendLine("Échecs Socket.connect() : $upstreamSocketConnectFailures")
        appendLine("Catégories Socket.connect() : ${formatCategories(upstreamSocketConnectFailureCategories)}")
        appendLine("Échecs de protection socket : $tcpProtectionFailures")
        appendLine("Catégories TCP : ${formatCategories(tcpFailureCategories)}")
        appendLine()
        appendLine("Protection des sockets :")
        if (socketProtectionResults.isEmpty()) {
            appendLine("Aucun appel de protection enregistré")
        } else {
            socketProtectionResults.forEach { (purpose, results) ->
                appendLine(
                    "$purpose : ${results["protected"] ?: 0} protégés / " +
                        "${results["rejected"] ?: 0} rejetés / " +
                        "${results["bypassed_per_app_allowlist"] ?: 0} bypassés par la liste d'applications / " +
                        "${(results["security_exception"] ?: 0) + (results["invalid_socket"] ?: 0) + (results["exception"] ?: 0)} exceptions / " +
                        "${socketProtectionInvalidPreconditions[purpose] ?: 0} préconditions invalides"
                )
            }
        }
        appendLine("Liaison des sockets au réseau sélectionné (Network.bindSocket) :")
        if (socketNetworkBindingResults.isEmpty()) {
            appendLine("Aucune liaison réseau enregistrée")
        } else {
            socketNetworkBindingResults.forEach { (purpose, results) ->
                appendLine(
                    "$purpose : ${results["bound"] ?: 0} liés / " +
                        "${results["bind_failed"] ?: 0} échecs / " +
                        "${results["missing_selected_network"] ?: 0} réseau sélectionné absent / " +
                        "${results["not_requested"] ?: 0} non demandés"
                )
            }
        }
        appendLine("Vérification source locale vs LinkProperties :")
        if (socketLocalAddressVerificationResults.isEmpty()) {
            appendLine("Aucune vérification effectuée")
        } else {
            socketLocalAddressVerificationResults.forEach { (purpose, results) ->
                appendLine(
                    "$purpose : ${results["matched"] ?: 0} correspondances / " +
                        "${results["mismatch"] ?: 0} divergences / " +
                        "${results["unavailable"] ?: 0} vérifications impossibles / " +
                        "${results["not_requested"] ?: 0} non demandées"
                )
            }
        }
        appendLine("Contexte agrégé des refus protect() :")
        if (socketProtectionContexts.isEmpty()) {
            appendLine("Aucun refus enregistré")
        } else {
            socketProtectionContexts.forEach { (context, count) ->
                appendLine("$context : $count")
            }
        }
        appendLine()
        appendLine("Authentification SOCKS5 : $authSuccesses réussites / $authFailures échecs")
        appendLine("Associations UDP : $udpAssociations démarrées / $udpAssociationFailures échecs")
        appendLine("UDP sortants : $udpOutbound")
        appendLine("UDP entrants : $udpInbound")
        appendLine("Échecs d'envoi UDP : $udpSendFailures")
        appendLine("Datagrammes ignorés : $udpDrops")
        appendLine()
        appendLine("HEV — paquets observés (en-têtes uniquement) :")
        appendLine("TCP sortants : $hevTcpOutboundPackets paquets / $hevTcpOutboundBytes octets")
        appendLine("TCP entrants : $hevTcpInboundPackets paquets / $hevTcpInboundBytes octets")
        appendLine("UDP sortants : $hevUdpOutboundPackets paquets / $hevUdpOutboundBytes octets")
        appendLine("UDP entrants : $hevUdpInboundPackets paquets / $hevUdpInboundBytes octets")
        appendLine("Métadonnées HEV abandonnées — entrée : $hevMetadataDroppedInputSamples")
        appendLine("Métadonnées HEV abandonnées — sortie : $hevMetadataDroppedOutputSamples")
        appendLine("Total métadonnées HEV abandonnées : ${hevMetadataDroppedInputSamples + hevMetadataDroppedOutputSamples}")
        appendLine("Erreurs de lecture des métadonnées HEV : $hevMetadataPollingFailures")
        appendLine("Observateur HEV — appels des hooks : $hevObserverHookCalls")
        appendLine("Hooks ignorés — adresse locale TUN absente : $hevObserverNoLocalAddress")
        appendLine("Hooks ignorés — lecteur pbuf invalide : $hevObserverReaderFailures")
        appendLine("Hooks ignorés — observateur indisponible : $hevObserverTapUnavailable")
        appendLine("Appels parseur — entrée : $hevObserverInputCalls / sortie : $hevObserverOutputCalls")
        appendLine("Rejets parseur — entrée : $hevObserverParseRejectedInput / sortie : $hevObserverParseRejectedOutput")
        appendLine("File acceptée — entrée : $hevObserverQueueAcceptedInput / sortie : $hevObserverQueueAcceptedOutput")
        appendLine()
        append("Confidentialité : aucun domaine, aucune adresse IP, aucun port distant et aucun contenu de paquet enregistré.")
    }

    private fun yesNo(value: Boolean): String = if (value) "oui" else "non"

    private fun safeTypeName(error: Throwable): String =
        error.javaClass.simpleName.filter { it.isLetterOrDigit() || it == '_' }.take(64)
            .ifBlank { "UnknownException" }

    private fun formatCategories(values: Map<String, Int>): String =
        if (values.isEmpty()) "aucune" else values.entries.joinToString { "${it.key}=${it.value}" }

    private fun safeState(value: String): String =
        value.filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }.take(48)

    private fun safeCategory(value: String): String =
        value.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(32).ifBlank { "other" }
}

internal object VpnDiagnostics {
    private const val PREFERENCES = "nova_ping_vpn_diagnostics"
    private const val LAST_REPORT = "last_report"

    internal val tracker = VpnDiagnosticTracker()

    fun readReport(context: Context): String {
        if (tracker.isSessionActive()) return tracker.report()
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(LAST_REPORT, null) ?: tracker.report()
    }

    fun finish(context: Context) {
        val report = tracker.finish()
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(LAST_REPORT, report)
            .apply()
    }
}
