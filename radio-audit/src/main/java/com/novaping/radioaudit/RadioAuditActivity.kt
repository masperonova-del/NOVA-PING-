package com.novaping.radioaudit

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class RadioAuditActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var level: TextView
    private lateinit var details: TextView\n    private lateinit var serviceStateView: TextView
    private lateinit var history: TextView
    private lateinit var diagnostics: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private var collector: RadioSignalCollector? = null
    // Reject queued readings from a collection that has already stopped or been replaced.
    private var collectionSessionId = 0L
    private var sampleCount = 0
    private var callbackDiagnostics = RadioCallbackDiagnostics.empty()\n    private var serviceStateDiagnostics = RadioServiceStateDiagnostics.empty()
    private var collectionStartedAtElapsedMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackTimeout = Runnable {
        if (collector != null && callbackDiagnostics.callbackCount == 0) {
            diagnostics.append("\nCallback Android : AUCUN CALLBACK REÇU APRÈS 15 s (collecte toujours active)")
        }
    }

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
        root.addView(signalPanel, matchWrap())\n\n        val servicePanel = panel()\n        servicePanel.addView(heading("ÉTAT DU SERVICE CELLULAIRE", 12f, Color.rgb(125, 190, 255)))\n        serviceStateView = heading("État : INCONNU\\nAucun callback de service reçu.", 13f, Color.LTGRAY)\n        servicePanel.addView(serviceStateView)\n        root.addView(servicePanel, matchWrap())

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

        val diagnosticPanel = panel()
        diagnosticPanel.addView(heading("DIAGNOSTIC ANDROID", 12f, Color.rgb(125, 190, 255)))
        diagnostics = heading("Diagnostic non exécuté.", 12f, Color.LTGRAY)
        diagnosticPanel.addView(diagnostics)
        root.addView(diagnosticPanel, matchWrap())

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
        refreshPlatformDiagnostics()
        sampleCount = 0
        callbackDiagnostics = RadioCallbackDiagnostics.empty()\n        serviceStateDiagnostics = RadioServiceStateDiagnostics.empty()\n        serviceStateView.text = "État : INCONNU\\nEn attente du callback Android."
        collectionStartedAtElapsedMs = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(callbackTimeout)
        history.text = "En attente de mesures…"
        status.text = "INITIALISATION…"
        startButton.isEnabled = false
        stopButton.isEnabled = true

        val instance = RadioSignalCollector(this)
        val sessionId = ++collectionSessionId
        collector = instance
        val result = instance.start(onReading = { reading ->
            runOnUiThread {
                if (sessionId != collectionSessionId || collector !== instance) return@runOnUiThread
                sampleCount += 1
                if (reading.availability == RadioSignalReading.Availability.AVAILABLE && reading.receivedAtElapsedMs != null) {
                    callbackDiagnostics = callbackDiagnostics.record(reading.receivedAtElapsedMs, collectionStartedAtElapsedMs)
                    mainHandler.removeCallbacks(callbackTimeout)
                    diagnostics.text = diagnostics.text.toString().substringBefore("\nCallbacks Android :") +
                        "\nCallbacks Android : ${callbackDiagnostics.callbackCount}" +
                        "\nDélai du premier callback : ${callbackDiagnostics.firstCallbackDelayMs} ms" +
                        "\nIntervalle précédent : ${callbackDiagnostics.lastCallbackIntervalMs?.let { "$it ms" } ?: "—"}" +
                        "\nIntervalle maximum observé : ${callbackDiagnostics.longestCallbackIntervalMs?.let { "$it ms" } ?: "—"}"
                }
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
        }, onServiceState = { state, atElapsedMs ->
            runOnUiThread {
                if (sessionId != collectionSessionId || collector !== instance) return@runOnUiThread
                serviceStateDiagnostics = serviceStateDiagnostics.record(state, atElapsedMs)
                val recent = serviceStateDiagnostics.transitions.takeLast(5).joinToString("\n") { transition ->
                    "${transition.state} — +${transition.atElapsedMs} ms"
                }.ifEmpty { "Aucun changement reçu." }
                serviceStateView.text = "État actuel : ${serviceStateDiagnostics.currentState}\nTransitions conservées : ${serviceStateDiagnostics.transitions.size} (max. ${RadioServiceStateDiagnostics.MAX_HISTORY})\n$recent"
            }
        })

        when (result) {
            is RadioSignalCollector.StartResult.Started -> {
                diagnostics.append("\nCallbacks Android : 0\nDélai du premier callback : en attente\nIntervalle précédent : —")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) mainHandler.postDelayed(callbackTimeout, 15_000L)
                else diagnostics.append("\nCallback temps réel : API Android antérieure à 12, non enregistré par ce prototype")
                status.text = "COLLECTE ACTIVE — en attente de mises à jour Android"
            }
            is RadioSignalCollector.StartResult.Unsupported -> {
                status.text = "RADIO NON PRISE EN CHARGE"
                details.text = "Le service radio n'est pas disponible sur cet appareil."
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
                diagnostics.append("\nRésultat collecteur : ${result.reason}")
                finishFailedStart(instance)
            }
        }
    }


    @Suppress("MissingPermission")
    private fun refreshPlatformDiagnostics() {
        val permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(phoneStatePermission) == PackageManager.PERMISSION_GRANTED
        val telephony = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager
        val lines = mutableListOf<String>()
        lines += "Permission READ_PHONE_STATE : ${if (permissionGranted) "ACCORDÉE" else "NON ACCORDÉE"}"
        lines += "Service TelephonyManager : ${if (telephony != null) "DISPONIBLE" else "ABSENT"}"
        if (telephony != null && permissionGranted) {
            lines += "Nombre de slots radio : ${runCatching { telephony.phoneCount }.getOrDefault(-1)}"
            val simState = runCatching { telephony.simState }.getOrNull()
            lines += "État SIM par défaut : ${simState?.let(::simStateLabel) ?: "LECTURE IMPOSSIBLE"}"
            val serviceState = runCatching { telephony.serviceState?.state }.getOrNull()
            lines += "État réseau : ${serviceState?.let(::serviceStateLabel) ?: "NON FOURNI"}"
            val activeSubscriptions = runCatching {
                val subscriptionManager = getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                subscriptionManager?.activeSubscriptionInfoList?.size
            }.getOrNull()
            lines += "Abonnements actifs : ${activeSubscriptions?.toString() ?: "NON FOURNIS"}"
        } else {
            lines += "Informations SIM/réseau : non lues (service ou permission indisponible)"
        }
        diagnostics.text = lines.joinToString("\n")
    }

    private fun simStateLabel(state: Int): String = when (state) {
        TelephonyManager.SIM_STATE_ABSENT -> "ABSENTE"
        TelephonyManager.SIM_STATE_READY -> "PRÊTE"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "PIN REQUIS"
        TelephonyManager.SIM_STATE_PUK_REQUIRED -> "PUK REQUIS"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "VERROUILLÉE RÉSEAU"
        TelephonyManager.SIM_STATE_NOT_READY -> "PAS PRÊTE"
        TelephonyManager.SIM_STATE_PERM_DISABLED -> "DÉSACTIVÉE"
        TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "ERREUR CARTE"
        TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "RESTREINTE"
        else -> "INCONNUE ($state)"
    }

    private fun serviceStateLabel(state: Int): String = when (state) {
        android.telephony.ServiceState.STATE_IN_SERVICE -> "EN SERVICE"
        android.telephony.ServiceState.STATE_OUT_OF_SERVICE -> "HORS SERVICE"
        android.telephony.ServiceState.STATE_EMERGENCY_ONLY -> "URGENCES UNIQUEMENT"
        android.telephony.ServiceState.STATE_POWER_OFF -> "RADIO ÉTEINTE"
        else -> "INCONNU ($state)"
    }

    private fun finishFailedStart(instance: RadioSignalCollector) {
        collectionSessionId += 1
        instance.close()
        if (collector === instance) collector = null
        startButton.isEnabled = true
        stopButton.isEnabled = false
    }

    private fun stopCollection(message: String) {
        collectionSessionId += 1
        mainHandler.removeCallbacks(callbackTimeout)
        collector?.close()
        collector = null
        status.text = "ARRÊTÉ"
        details.text = message
        startButton.isEnabled = true
        stopButton.isEnabled = false
    }

    override fun onStop() {
        mainHandler.removeCallbacks(callbackTimeout)
        if (collector != null) stopCollection("Collecte arrêtée car l'application est passée en arrière-plan.")
        super.onStop()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(12) }
}
