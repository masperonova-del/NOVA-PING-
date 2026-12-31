package com.novaping.radioaudit

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class RadioAuditActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var level: TextView
    private lateinit var details: TextView
    private lateinit var history: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private var collector: RadioSignalCollector? = null
    private var sampleCount = 0

    private val phoneStatePermission = Manifest.permission.READ_PHONE_STATE
    private val permissionRequestCode = 4102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 15, 27)
        window.navigationBarColor = Color.rgb(9, 15, 27)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(28))
            setBackgroundColor(Color.rgb(9, 15, 27))
        }
        fun heading(value: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            setPadding(0, dp(8), 0, dp(8))
        }
        fun panel(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.rgb(20, 30, 47))
        }

        root.addView(heading("NOVA RADIO AUDIT", 24f))
        root.addView(heading("Diagnostic du signal cellulaire Android", 14f, Color.LTGRAY))

        val statePanel = panel()
        statePanel.addView(heading("ÉTAT DU TEST", 12f, Color.rgb(125, 190, 255)))
        status = heading("ARRÊTÉ — prêt à démarrer", 17f)
        statePanel.addView(status)
        root.addView(statePanel, matchWrap())

        val signalPanel = panel()
        signalPanel.addView(heading("NIVEAU RADIO", 12f, Color.rgb(125, 190, 255)))
        level = heading("— / 4", 34f)
        signalPanel.addView(level)
        details = heading("Aucune mesure reçue pour le moment.", 13f, Color.LTGRAY)
        signalPanel.addView(details)
        root.addView(signalPanel, matchWrap())

        startButton = Button(this).apply {
            text = "DÉMARRER LA COLLECTE"
            setOnClickListener { requestPermissionAndStart() }
        }
        root.addView(startButton, matchWrap())

        stopButton = Button(this).apply {
            text = "ARRÊTER LA COLLECTE"
            isEnabled = false
            setOnClickListener { stopCollection("Collecte arrêtée par l'utilisateur.") }
        }
        root.addView(stopButton, matchWrap())

        val historyPanel = panel()
        historyPanel.addView(heading("DERNIERS RELEVÉS", 12f, Color.rgb(125, 190, 255)))
        history = heading("Aucun relevé.", 13f, Color.LTGRAY)
        historyPanel.addView(history)
        root.addView(historyPanel, matchWrap())

        root.addView(heading(
            "Accès Android : READ_PHONE_STATE est demandé uniquement lorsque tu appuies sur DÉMARRER. Tu peux refuser. Android peut ne pas fournir de nouvelles mesures sur certains appareils.",
            12f, Color.LTGRAY
        ))
        root.addView(heading(
            "Limites : niveau générique Android de 0 à 4. Ce test ne mesure ni RSRP/RSRQ/SINR, ni débit, ni perte de paquets, ni ping Internet/CODM.",
            12f, Color.LTGRAY
        ))

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun requestPermissionAndStart() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(phoneStatePermission) == PackageManager.PERMISSION_GRANTED) {
            startCollection()
            return
        }
        status.text = "AUTORISATION REQUISE — attente de ta décision Android"
        requestPermissions(arrayOf(phoneStatePermission), permissionRequestCode)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != permissionRequestCode) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startCollection()
        } else {
            status.text = "PERMISSION REFUSÉE — aucune collecte effectuée"
            details.text = "Autorisation READ_PHONE_STATE non accordée. Tu peux modifier ce choix dans les paramètres Android de l'application."
            startButton.isEnabled = true
            stopButton.isEnabled = false
        }
    }

    private fun startCollection() {
        if (collector != null) return
        sampleCount = 0
        history.text = "En attente de mesures…"
        status.text = "INITIALISATION…"
        startButton.isEnabled = false
        stopButton.isEnabled = true

        val instance = RadioSignalCollector(this)
        collector = instance
        val result = instance.start { reading ->
            runOnUiThread {
                sampleCount += 1
                val value = reading.level
                level.text = value?.let { "$it / 4" } ?: "Indisponible"
                val quality = when (value) {
                    0 -> "Très faible"
                    1 -> "Faible"
                    2 -> "Modéré"
                    3 -> "Bon"
                    4 -> "Excellent"
                    else -> "Aucune valeur fournie"
                }
                details.text = "État : ${reading.availability}\nInterprétation : $quality\nRéception : ${reading.receivedAtElapsedMs?.let { "$it ms depuis le démarrage" } ?: "heure inconnue"}"
                history.text = "Relevés reçus : $sampleCount\nDernier niveau : ${value?.toString() ?: "indisponible"} / 4\nDernier état : ${reading.availability}"
                if (status.text.toString().startsWith("INITIALISATION")) {
                    status.text = "COLLECTE ACTIVE"
                }
            }
        }

        when (result) {
            is RadioSignalCollector.StartResult.Started -> {
                status.text = "COLLECTE ACTIVE — en attente de mises à jour Android"
            }
            is RadioSignalCollector.StartResult.Unsupported -> {
                status.text = "NON PRIS EN CHARGE — radio cellulaire indisponible"
                finishFailedStart(instance)
            }
            is RadioSignalCollector.StartResult.PermissionDenied -> {
                status.text = "ACCÈS REFUSÉ PAR ANDROID"
                details.text = "Android a refusé l'accès aux informations radio."
                finishFailedStart(instance)
            }
            is RadioSignalCollector.StartResult.Failed -> {
                status.text = "ÉCHEC DU DÉMARRAGE"
                details.text = "Erreur technique : ${result.reason}"
                finishFailedStart(instance)
            }
        }
    }

    private fun finishFailedStart(instance: RadioSignalCollector) {
        instance.close()
        if (collector === instance) collector = null
        startButton.isEnabled = true
        stopButton.isEnabled = false
    }

    private fun stopCollection(message: String) {
        collector?.close()
        collector = null
        status.text = "ARRÊTÉ"
        details.text = message
        startButton.isEnabled = true
        stopButton.isEnabled = false
    }

    override fun onStop() {
        if (collector != null) stopCollection("Collecte arrêtée car l'application est passée en arrière-plan.")
        super.onStop()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(12) }
}
