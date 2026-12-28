package com.novaping.app

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean

/** Manually launched debug-only probe screen. Never changes VPN or network routing. */
class RouteProbeCapabilityActivity : Activity() {
    private val cancelled = AtomicBoolean(false)
    private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        val status = TextView(this).apply {
            text = "Diagnostic ICMP limité\nDestination : 1.1.1.1\n3 sondes maximum (TTL 1–3), 1 seconde par sonde. Aucun changement VPN/routage."
            textSize = 16f
        }
        val capability = Button(this).apply { text = "Vérifier socket et IP_RECVERR" }
        val probe = Button(this).apply { text = "Lancer les 3 sondes" }
        val cancel = Button(this).apply { text = "Annuler"; isEnabled = false }
        root.addView(status)
        root.addView(capability)
        root.addView(probe)
        root.addView(cancel)
        setContentView(root)

        capability.setOnClickListener {
            capability.isEnabled = false
            status.text = "Vérification locale…"
            Thread {
                val result = runCatching { RouteProbeCapabilityNative.check() }
                runOnUiThread {
                    if (!isFinishing) {
                        status.text = result.fold({ r ->
                            "Socket ICMP : ${if (r.socketOpened) "OUVERT" else "REFUSÉ errno=${r.socketErrno}"}\nIP_RECVERR : ${if (r.errorQueueEnabled) "ACTIF" else "REFUSÉ errno=${r.errorQueueErrno}"}\nAucun paquet envoyé."
                        }, { "Échec : ${it.javaClass.simpleName} ${it.message.orEmpty()}" })
                        capability.isEnabled = true
                    }
                }
            }.start()
        }

        probe.setOnClickListener {
            if (running) return@setOnClickListener
            running = true
            cancelled.set(false)
            probe.isEnabled = false
            capability.isEnabled = false
            cancel.isEnabled = true
            val path = activePathLabel()
            status.text = "Sondes en cours…\nChemin : $path\nAucune modification du réseau."
            Thread {
                val lines = mutableListOf<String>()
                for (ttl in 1..3) {
                    if (cancelled.get()) break
                    val result = runCatching { RouteProbeCapabilityNative.probe(ttl) }
                    val line = result.fold({ r ->
                        val label = when (r.code) {
                            1 -> "TIME_EXCEEDED"
                            2 -> "DESTINATION_UNREACHABLE"
                            3 -> "ECHO_REPLY"
                            0 -> "NO_RESPONSE"
                            else -> "ERREUR_LOCALE errno=${r.errno}"
                        }
                        val responder = if (r.responderIpv4 != 0L) " — ${ipv4(r.responderIpv4)}" else ""
                        "TTL $ttl : $label — ${r.rttMs} ms$responder"
                    }, { "TTL $ttl : ÉCHEC JNI — ${it.javaClass.simpleName}" })
                    lines.add(line)
                    runOnUiThread {
                        if (!isFinishing) status.text = "Chemin : $path\n" + lines.joinToString("\n") +
                            if (cancelled.get()) "\nAnnulation demandée." else ""
                    }
                }
                runOnUiThread {
                    if (!isFinishing) {
                        status.text = "Chemin : $path\n" + lines.joinToString("\n") +
                            if (cancelled.get()) "\nTest annulé." else
                                "\n\nNO_RESPONSE ne prouve pas l'absence d'un routeur."
                        running = false
                        probe.isEnabled = true
                        capability.isEnabled = true
                        cancel.isEnabled = false
                    }
                }
            }.start()
        }
        cancel.setOnClickListener {
            cancelled.set(true)
            cancel.isEnabled = false
        }
    }

    private fun activePathLabel(): String {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return "PATH_UNKNOWN"
        val caps = cm.getNetworkCapabilities(network) ?: return "PATH_UNKNOWN"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN_PATH (réseau par défaut de l'application)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "APP_DEFAULT_NETWORK"
            else -> "PATH_UNKNOWN"
        }
    }

    private fun ipv4(value: Long): String =
        "${(value shr 24) and 255}.${(value shr 16) and 255}.${(value shr 8) and 255}.${value and 255}"

    override fun onDestroy() {
        cancelled.set(true)
        super.onDestroy()
    }
}
