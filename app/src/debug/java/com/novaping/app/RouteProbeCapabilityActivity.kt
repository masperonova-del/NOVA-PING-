package com.novaping.app

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Manually launched debug-only screen; performs no sends and never changes VPN routing. */
class RouteProbeCapabilityActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        val status = TextView(this).apply {
            text = "Test ICMP non privilégié\n\nAucun paquet n'est envoyé. Le test vérifie uniquement le socket et IP_RECVERR."
            textSize = 18f
        }
        val run = Button(this).apply { text = "Lancer le test local" }
        root.addView(status)
        root.addView(run)
        setContentView(root)
        run.setOnClickListener {
            run.isEnabled = false
            status.text = "Vérification en cours…"
            Thread {
                val output = runCatching { RouteProbeCapabilityNative.check() }
                runOnUiThread {
                    status.text = output.fold(
                        onSuccess = { r ->
                            val socket = if (r.socketOpened) "OUVERT" else "REFUSÉ (errno " + r.socketErrno + ")"
                            val queue = if (r.errorQueueEnabled) "ACTIF" else "REFUSÉ (errno " + r.errorQueueErrno + ")"
                            "Socket ICMP datagram : " + socket +
                                "\nIP_RECVERR : " + queue +
                                "\n\nAucun paquet envoyé. Aucun changement VPN/routage."
                        },
                        onFailure = { e -> "ÉCHEC JNI : " + e.javaClass.simpleName + ": " + e.message }
                    )
                    run.isEnabled = true
                }
            }.start()
        }
    }
}
