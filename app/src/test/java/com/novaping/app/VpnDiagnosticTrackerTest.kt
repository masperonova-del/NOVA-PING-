package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnDiagnosticTrackerTest {
    @Test
    fun reportSummarizesDnsTcpUdpAndEngineStates() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setBridgeState("Prêt")
        tracker.setTunState("Établi")
        tracker.setEngineState("Appel natif actif")
        tracker.recordDnsAttempt()
        tracker.recordDnsSuccess()
        tracker.recordTcpAttempt()
        tracker.recordTcpFailure("connect_timeout")
        tracker.recordUpstreamSocketConnectAttempt()
        tracker.recordUpstreamSocketConnectFailure("connect_timeout")
        tracker.recordAuthentication(true)
        tracker.recordUdpAssociationStarted()
        tracker.recordUdpOutbound()
        tracker.recordUdpInbound()

        val report = tracker.report()

        assertTrue(report.contains("Session : active"))
        assertTrue(report.contains("Pont SOCKS5 : Prêt"))
        assertTrue(report.contains("Interface TUN Android : Établi"))
        assertTrue(report.contains("DNS SOCKS5 (résolution des noms) : 1 succès / 1 essais / 0 échecs"))
        assertTrue(report.contains("Demandes SOCKS5 TCP CONNECT : 0 succès / 1 demandes / 1 échecs"))
        assertTrue(report.contains("connect_timeout=1"))
        assertTrue(report.contains("Appels réels Socket.connect() : 1"))
        assertTrue(report.contains("Connexions socket établies : 0"))
        assertTrue(report.contains("Échecs Socket.connect() : 1"))
        assertTrue(report.contains("UDP sortants : 1"))
        assertTrue(report.contains("UDP entrants : 1"))
    }

    @Test
    fun reportSeparatesSocketProtectionRejectionsAndPreconditions() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordSocketProtection("TCP_CONNECT", "rejected", false)
        tracker.recordSocketProtection("DNS_UDP", "security_exception", true)

        val report = tracker.report()

        assertTrue(report.contains("TCP_CONNECT : 0 protégés / 1 rejetés"))
        assertTrue(report.contains("DNS_UDP : 0 protégés / 0 rejetés / 0 bypassés par la liste d'applications / 1 exceptions / 1 préconditions invalides"))
    }

    @Test
    fun reportSeparatesSelectedNetworkBindingBySocketPurpose() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordSocketNetworkBinding("DNS_UDP", "bound")
        tracker.recordSocketNetworkBinding("DNS_TCP", "bound")
        tracker.recordSocketNetworkBinding("TCP_CONNECT", "bind_failed")
        tracker.recordSocketNetworkBinding("UDP_RELAY", "missing_selected_network")
        tracker.recordSocketNetworkBinding("UDP_RELAY", "not_requested")

        val report = tracker.report()

        assertTrue(report.contains("DNS_UDP : 1 liés / 0 échecs"))
        assertTrue(report.contains("DNS_TCP : 1 liés / 0 échecs"))
        assertTrue(report.contains("TCP_CONNECT : 0 liés / 1 échecs"))
        assertTrue(report.contains("UDP_RELAY : 0 liés / 0 échecs / 1 réseau sélectionné absent / 1 non demandés"))
    }

    @Test
    fun reportSeparatesSelectedNetworkLocalAddressVerificationOutcomes() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordSocketLocalAddressVerification("DNS_UDP", "matched")
        tracker.recordSocketLocalAddressVerification("DNS_TCP", "matched")
        tracker.recordSocketLocalAddressVerification("TCP_CONNECT", "mismatch")
        tracker.recordSocketLocalAddressVerification("UDP_RELAY", "unavailable")

        val report = tracker.report()

        assertTrue(report.contains("DNS_UDP : 1 correspondances / 0 divergences"))
        assertTrue(report.contains("DNS_TCP : 1 correspondances / 0 divergences"))
        assertTrue(report.contains("TCP_CONNECT : 0 correspondances / 1 divergences"))
        assertTrue(report.contains("UDP_RELAY : 0 correspondances / 0 divergences / 1 vérifications impossibles"))
        assertFalse(report.contains("192.168."))
    }

    @Test
    fun reportShowsSelectedNetworkAndOnlyClaimsMatchedSocketPath() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setNetworkPathConfiguration(
            transport = "Wi-Fi",
            selectionSource = "NOVA PATH",
            gamePackageRouted = true,
            selectionLockEnabled = true
        )
        tracker.recordVpnUnderlyingNetworkConfigured(true)
        tracker.recordSocketNetworkBinding("TCP_CONNECT", "bound")
        tracker.recordSocketLocalAddressVerification("TCP_CONNECT", "matched")

        val report = tracker.report()

        assertTrue(report.contains("Transport physique retenu : Wi-Fi"))
        assertTrue(report.contains("Origine de la sélection : NOVA PATH"))
        assertTrue(report.contains("Réseau sous-jacent paramétré dans Builder : oui"))
        assertTrue(report.contains("Application de jeu ajoutée à la configuration VPN : oui"))
        assertTrue(report.contains("Verrou de sélection actif : oui"))
        assertTrue(report.contains("Verdict : SOCKET_PATH_MATCHED"))
        assertTrue(report.contains("pas de preuve paquet par paquet CODM"))
    }

    @Test
    fun reportDoesNotClaimMatchedPathWhenNoNetworkWasExplicitlySelected() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setNetworkPathConfiguration(
            transport = "Wi-Fi",
            selectionSource = "Réseau Android par défaut",
            gamePackageRouted = true,
            selectionLockEnabled = false
        )

        val report = tracker.report()

        assertTrue(report.contains("Verdict : PARTIAL — réseau Android par défaut"))
    }

    @Test
    fun reportMarksNetworkPathMismatchWhenBindingOrSourceCheckFails() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setNetworkPathConfiguration(
            transport = "Wi-Fi",
            selectionSource = "NOVA PATH",
            gamePackageRouted = true,
            selectionLockEnabled = true
        )
        tracker.recordVpnUnderlyingNetworkConfigured(true)
        tracker.recordSocketNetworkBinding("TCP_CONNECT", "bound")
        tracker.recordSocketLocalAddressVerification("TCP_CONNECT", "mismatch")

        val report = tracker.report()

        assertTrue(report.contains("Verdict : MISMATCH"))
    }

    @Test
    fun newSessionResetsNetworkPathConfiguration() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setNetworkPathConfiguration(
            transport = "Wi-Fi",
            selectionSource = "NOVA PATH",
            gamePackageRouted = true,
            selectionLockEnabled = true
        )
        tracker.recordVpnUnderlyingNetworkConfigured(true)
        tracker.finish()

        tracker.beginSession()
        val report = tracker.report()

        assertTrue(report.contains("Transport physique retenu : non déterminé"))
        assertTrue(report.contains("Origine de la sélection : aucune"))
        assertTrue(report.contains("Réseau sous-jacent paramétré dans Builder : non"))
        assertTrue(report.contains("Verdict : PARTIAL — preuves de liaison"))
    }

    @Test
    fun reportShowsPrivacySafeContextForRejectedProtectionCalls() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordSocketProtectionContext(
            purpose = "TCP_CONNECT",
            outcome = "rejected",
            authorizationPresentBefore = true,
            authorizationPresentAfter = true,
            tunnelEstablished = true,
            tunDescriptorPresent = true,
            engineStarted = true,
            engineThreadAlive = true,
            stopping = false,
            socketClosed = false,
            socketConnected = false,
            socketBound = false
        )

        val report = tracker.report()

        assertTrue(report.contains(
            "TCP_CONNECT auth=oui>oui TUN=oui fd=oui HEV=oui thread=oui " +
                "arrêt=non socket_closed=non connected=non bound=non : 1"
        ))
    }

    @Test
    fun reportSeparatesProtectRejectionsByAuthorizationSnapshot() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordVpnAuthorizationAtStart(true)
        tracker.recordSocketProtection("TCP_CONNECT", "rejected", false)
        tracker.recordSocketProtectionAuthorization("TCP_CONNECT", "rejected", true)
        tracker.recordSocketProtectionAuthorization("DNS_UDP", "security_exception", false)
        tracker.recordVpnRevocation()

        val report = tracker.report()

        assertTrue(report.contains("Autorisation VPN au démarrage : présente"))
        assertTrue(report.contains("Événements de révocation Android : 1"))
        assertTrue(report.contains("Refus protect() avec autorisation présente : TCP_CONNECT=1"))
        assertTrue(report.contains("Refus protect() avec autorisation absente : DNS_UDP=1"))
    }

    @Test
    fun reportDoesNotStoreHostnamesOrPacketPayloads() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordDnsFailure("udp_timeout")
        tracker.recordTcpFailure("protect_rejected")

        val report = tracker.report()

        assertFalse(report.contains("example.com"))
        assertFalse(report.contains("198.51.100.4"))
        assertTrue(report.contains("aucun domaine"))
        assertTrue(report.contains("aucune adresse IP"))
        assertTrue(report.contains("aucun contenu de paquet"))
    }

    @Test
    fun reportAggregatesHevPacketsWithoutRetainingEndpoints() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordHevPacket(6, 1, 100)
        tracker.recordHevPacket(6, 2, 80)
        tracker.recordHevPacket(17, 1, 64)
        tracker.recordHevPacket(17, 2, 60)
        tracker.setHevMetadataDroppedSamples(input = 1, output = 2)

        val report = tracker.report()

        assertTrue(report.contains("TCP sortants : 1 paquets / 100 octets"))
        assertTrue(report.contains("TCP entrants : 1 paquets / 80 octets"))
        assertTrue(report.contains("UDP sortants : 1 paquets / 64 octets"))
        assertTrue(report.contains("UDP entrants : 1 paquets / 60 octets"))
        assertTrue(report.contains("Métadonnées HEV abandonnées — entrée : 1"))
        assertTrue(report.contains("Métadonnées HEV abandonnées — sortie : 2"))
        assertTrue(report.contains("Total métadonnées HEV abandonnées : 3"))
        assertFalse(report.contains("198.51.100.4"))
        assertTrue(report.contains("aucune adresse IP"))
    }

    @Test
    fun reportShowsNativeObserverPipelineStagesWithoutEndpointData() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setHevObserverStats(longArrayOf(100, 3, 2, 1, 45, 55, 4, 5, 30, 40, 6, 7))
        val report = tracker.report()
        assertTrue(report.contains("Observateur HEV — appels des hooks : 100"))
        assertTrue(report.contains("Hooks ignorés — adresse locale TUN absente : 3"))
        assertTrue(report.contains("Hooks ignorés — lecteur pbuf invalide : 2"))
        assertTrue(report.contains("Hooks ignorés — observateur indisponible : 1"))
        assertTrue(report.contains("Appels parseur — entrée : 45 / sortie : 55"))
        assertTrue(report.contains("Rejets parseur — entrée : 4 / sortie : 5"))
        assertTrue(report.contains("File acceptée — entrée : 30 / sortie : 40"))
        assertTrue(report.contains("Métadonnées HEV abandonnées — entrée : 6"))
        assertTrue(report.contains("Métadonnées HEV abandonnées — sortie : 7"))
        assertFalse(report.contains("198.51.100.4"))
    }

    @Test
    fun newSessionResetsPreviousCounters() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.recordUdpOutbound()
        tracker.recordVpnAuthorizationAtStart(true)
        tracker.recordVpnRevocation()
        tracker.recordSocketProtectionAuthorization("TCP_CONNECT", "rejected", false)
        tracker.finish()

        tracker.beginSession()
        val report = tracker.report()

        assertTrue(report.contains("UDP sortants : 0"))
        assertTrue(report.contains("Autorisation VPN au démarrage : non vérifiée"))
        assertTrue(report.contains("Événements de révocation Android : 0"))
        assertTrue(report.contains("Refus protect() avec autorisation absente : aucune"))
        assertTrue(report.contains("Session : active"))
    }

    @Test
    fun finishMarksSessionAsTerminatedAndKeepsSummary() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setTunnelState("HEV démarré")
        tracker.recordEngineExit(0)

        val report = tracker.finish()

        assertTrue(report.contains("Session : terminée"))
        assertTrue(report.contains("Moteur HEV : Arrêt normal (code 0)"))
    }

    @Test
    fun startupFailureReportIncludesStageAndExceptionTypesWithoutRawMessage() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setStartupStage("TUN_ESTABLISHMENT")
        tracker.recordStartupFailure(IllegalStateException("sensitive raw detail"))

        val report = tracker.report()

        assertTrue(report.contains("Étape de démarrage atteinte : TUN_ESTABLISHMENT"))
        assertTrue(report.contains("Étape de l'échec : TUN_ESTABLISHMENT"))
        assertTrue(report.contains("Type d'erreur : IllegalStateException"))
        assertFalse(report.contains("sensitive raw detail"))
    }

    @Test
    fun startupFailureReportIncludesRootCauseType() {
        val tracker = VpnDiagnosticTracker()
        tracker.beginSession()
        tracker.setStartupStage("SOCKS5_BRIDGE_START")
        tracker.recordStartupFailure(
            IllegalStateException("bridge failed", java.net.BindException("address unavailable"))
        )

        val report = tracker.report()

        assertTrue(report.contains("Type de cause racine : BindException"))
    }
}
