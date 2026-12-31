package com.novaping.radioaudit

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class RadioAuditActivity : Activity() {
    private lateinit var output: TextView
    private var collector: RadioSignalCollector? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(12, 18, 30)
        window.navigationBarColor = Color.rgb(12, 18, 30)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(28, 36, 28, 28)
            setBackgroundColor(Color.rgb(12, 18, 30))
        }
        fun text(value: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(this).apply {
                this.text = value
                textSize = size
                setTextColor(color)
                if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 10, 0, 10)
            }

        root.addView(text("NOVA RADIO AUDIT", 24f, Color.WHITE, true))
        root.addView(text("Banc de test cellulaire indépendant — aucune permission demandée.", 14f, Color.LTGRAY))
        output = text("Collecteur arrêté. Appuie sur DÉMARRER pour lire le signal disponible.", 16f, Color.WHITE)
        root.addView(output)

        root.addView(Button(this).apply {
            text = "DÉMARRER LE TEST"
            setOnClickListener { startCollection() }
        })
        root.addView(Button(this).apply {
            text = "ARRÊTER LE TEST"
            setOnClickListener { stopCollection() }
        })
        root.addView(text(
            "Interprétation : niveau Android générique de 0 à 4. Une valeur mise en cache a un âge inconnu. L'heure affichée pour un callback est l'heure de réception par Android, pas l'heure réelle de mesure du modem. Ce résultat n'est ni un ping Internet ni un ping CODM.",
            13f, Color.LTGRAY
        ))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun startCollection() {
        if (collector != null) return
        val instance = RadioSignalCollector(this)
        collector = instance
        val result = instance.start { reading ->
            runOnUiThread {
                output.text = "État : ${reading.availability}\nNiveau : ${reading.level?.toString() ?: "indisponible"} / 4\nHorodatage de réception (elapsedRealtime) : ${reading.receivedAtElapsedMs?.toString() ?: "inconnu"}"
            }
        }
        output.append("\nDémarrage : ${result.javaClass.simpleName}")
        if (result !is RadioSignalCollector.StartResult.Started) {
            instance.close()
            collector = null
        }
    }

    private fun stopCollection() {
        collector?.close()
        collector = null
        output.append("\nCollecteur arrêté et listener libéré.")
    }

    override fun onStop() {
        stopCollection()
        super.onStop()
    }
}
