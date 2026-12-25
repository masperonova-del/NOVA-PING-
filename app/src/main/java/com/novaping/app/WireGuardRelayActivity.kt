package com.novaping.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.wireguard.android.backend.Tunnel
import java.util.concurrent.Executors

private data class RelayGameChoice(val label: String, val packageName: String) {
    override fun toString(): String = label
}

/**
 * User-controlled first-run screen for connecting to a NOVA-managed relay.
 *
 * This screen does not enroll the peer on the server. The user must copy the
 * public key and register it on the relay before attempting a connection.
 * Private key material is never displayed or copied.
 */
internal class WireGuardRelayActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val consentRequestCode = 9301

    private lateinit var endpointInput: EditText
    private lateinit var portInput: EditText
    private lateinit var peerPublicKeyInput: EditText
    private lateinit var addressesInput: EditText
    private lateinit var dnsInput: EditText
    private lateinit var gameSpinner: Spinner
    private lateinit var clientPublicKeyValue: TextView
    private lateinit var statusView: TextView
    private lateinit var connectButton: Button
    private var pendingProfile: WireGuardRelayProfile? = null
    private var clientPublicKeyReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(10, 15, 27)
        window.navigationBarColor = Color.rgb(10, 15, 27)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(10, 15, 27))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(NovaBrandMark(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(88)
        ))
        root.addView(text("NOVA PING", 28f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.08f
        })
        root.addView(text("RELAIS SÉCURISÉ", 11f, accentColor, true).apply {
            letterSpacing = 0.14f
            setPadding(0, dp(4), 0, dp(8))
        })
        val introCard = card()
        introCard.addView(text("CONFIGURATION WIREGUARD", 13f, Color.WHITE, true))
        introCard.addView(text(
            "Configuration contrôlée par NOVA PING. Aucun fournisseur VPN externe n'est utilisé par cet écran.",
            12f, mutedColor, false
        ).apply { setPadding(0, dp(7), 0, 0) })
        root.addView(introCard)

        val relayConfigCard = card()
        relayConfigCard.addView(sectionTitle("PARAMÈTRES DU RELAIS"))
        endpointInput = field(relayConfigCard, "Adresse publique du relais", "Nom DNS ou adresse IP du relais").apply { setText("") }
        portInput = field(relayConfigCard, "Port UDP", "51820")
        peerPublicKeyInput = field(relayConfigCard, "Clé publique WireGuard du serveur", "")
        addressesInput = field(relayConfigCard, "Adresses de l'interface (séparées par des virgules)", "10.77.0.2/32, fd77:77:77::2/128")
        dnsInput = field(relayConfigCard, "DNS (séparés par des virgules)", "1.1.1.1, 2606:4700:4700::1111")
        root.addView(relayConfigCard)

        val appCard = card()
        appCard.addView(sectionTitle("APPLICATION À ROUTER"))
        appCard.addView(text(
            "Les jeux sont classés en premier. Les autres applications utilisateur lançables restent proposées si Android ne les identifie pas comme jeux.",
            12f, mutedColor, false
        ).apply { setPadding(0, 0, 0, dp(8)) })
        gameSpinner = Spinner(this)
        val games = loadInstalledGames()
        gameSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, games)
        gameSpinner.isEnabled = games.isNotEmpty()
        appCard.addView(gameSpinner, matchWrap())
        root.addView(appCard)

        val identityCard = card()
        identityCard.addView(sectionTitle("IDENTITÉ DU TÉLÉPHONE"))
        identityCard.addView(text(
            "La clé privée est créée sur cet appareil et chiffrée avec Android Keystore. Seule la clé publique est affichée.",
            12f, mutedColor, false
        ).apply { setPadding(0, 0, 0, dp(8)) })
        clientPublicKeyValue = text("Clé publique non générée.", 11f, Color.WHITE, false).apply {
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = surfaceBackground()
        }
        identityCard.addView(clientPublicKeyValue, matchWrap())
        identityCard.addView(actionButton("GÉNÉRER / AFFICHER LA CLÉ PUBLIQUE") {
            generateClientPublicKey()
        }, matchWrap().apply { topMargin = dp(10) })
        identityCard.addView(actionButton("COPIER LA CLÉ PUBLIQUE") {
            val value = clientPublicKeyValue.text.toString()
            if (!clientPublicKeyReady || value.isBlank()) {
                status("Génère d'abord la clé publique.", warning = true)
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("NOVA PING relay public key", value))
                Toast.makeText(this, "Clé publique copiée.", Toast.LENGTH_SHORT).show()
            }
        }, matchWrap().apply { topMargin = dp(8) })
        root.addView(identityCard)

        val controlCard = card()
        statusView = text(
            "Étape 1 : génère la clé publique, puis enregistre-la comme pair sur le serveur. Ensuite, renseigne la clé publique du serveur.",
            12f, accentColor, false
        ).apply { setPadding(0, 0, 0, dp(12)) }
        controlCard.addView(statusView)
        connectButton = actionButton("CONNECTER LE RELAIS") { requestConnect() }
        connectButton.isEnabled = games.isNotEmpty()
        controlCard.addView(connectButton, matchWrap())
        controlCard.addView(actionButton("DÉCONNECTER WIREGUARD") {
            disconnectRelay()
        }, matchWrap().apply { topMargin = dp(8) })
        root.addView(controlCard)

        if (games.isEmpty()) {
            status("Aucune application utilisateur avec une activité de lancement n'a été détectée.", warning = true)
        }
    }

    private fun generateClientPublicKey() {
        status("Création ou déverrouillage de l'identité locale…")
        executor.execute {
            try {
                val publicKey = WireGuardRelayClient.clientPublicKey(applicationContext)
                runOnUiThread {
                    clientPublicKeyValue.text = publicKey
                    clientPublicKeyReady = true
                    status("Clé publique prête. Ajoute-la au serveur comme pair avant la connexion.")
                }
            } catch (error: Exception) {
                runOnUiThread {
                    clientPublicKeyReady = false
                    status("Impossible de préparer l'identité : ${error.message ?: "erreur inconnue"}", warning = true)
                }
            }
        }
    }

    private fun requestConnect() {
        if (!clientPublicKeyReady) {
            status("Génère et enregistre d'abord la clé publique sur le serveur.", warning = true)
            return
        }
        val profile = try {
            buildProfile()
        } catch (error: Exception) {
            status(error.message ?: "Paramètres du relais invalides.", warning = true)
            return
        }
        pendingProfile = profile
        val consentIntent = VpnService.prepare(this)
        if (consentIntent != null) {
            status("Autorisation VPN Android requise.")
            startActivityForResult(consentIntent, consentRequestCode)
        } else {
            startRelayConnection(profile)
        }
    }

    private fun buildProfile(): WireGuardRelayProfile {
        val game = gameSpinner.selectedItem as? RelayGameChoice
            ?: throw IllegalArgumentException("Sélectionne une application de jeu.")
        val host = endpointInput.text.toString().trim()
        val port = portInput.text.toString().trim().toIntOrNull()
            ?: throw IllegalArgumentException("Le port UDP doit être un nombre.")
        val peerKey = peerPublicKeyInput.text.toString().trim()
        val addresses = addressesInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val dns = dnsInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }

        return WireGuardRelayProfile(
            interfaceAddressesCidr = addresses,
            dnsServers = dns,
            peerPublicKey = peerKey,
            endpointHost = host,
            endpointPort = port,
            selectedGamePackage = game.packageName
        )
    }

    private fun startRelayConnection(profile: WireGuardRelayProfile) {
        connectButton.isEnabled = false
        status("Validation du profil et transfert exclusif HEV → WireGuard…")
        executor.execute {
            try {
                val state = WireGuardRelayClient.connect(applicationContext, profile)
                runOnUiThread {
                    connectButton.isEnabled = true
                    if (state == Tunnel.State.UP) {
                        status("Backend WireGuard : UP. Le handshake doit encore être vérifié côté serveur.")
                    } else {
                        status("WireGuard n'a pas confirmé l'état actif.", warning = true)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    connectButton.isEnabled = true
                    status("Connexion refusée : ${error.message ?: "erreur inconnue"}", warning = true)
                }
            }
        }
    }

    private fun disconnectRelay() {
        connectButton.isEnabled = false
        status("Arrêt WireGuard demandé…")
        executor.execute {
            try {
                val state = WireGuardRelayClient.disconnect()
                runOnUiThread {
                    connectButton.isEnabled = true
                    status(if (state == Tunnel.State.DOWN) "WireGuard arrêté." else "État WireGuard : $state")
                }
            } catch (error: Exception) {
                runOnUiThread {
                    connectButton.isEnabled = true
                    status("Échec de l'arrêt : ${error.message ?: "erreur inconnue"}", warning = true)
                }
            }
        }
    }

    @Deprecated("Retained for compatibility with the current Activity consent flow.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != consentRequestCode) return
        val profile = pendingProfile
        pendingProfile = null
        if (resultCode == RESULT_OK && profile != null) {
            startRelayConnection(profile)
        } else {
            status("Autorisation VPN refusée ou annulée. Aucun relais démarré.", warning = true)
        }
    }

    private fun loadInstalledGames(): List<RelayGameChoice> {
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launchIntent, 0)
            .mapNotNull { resolved ->
                val info = resolved.activityInfo ?: return@mapNotNull null
                val appInfo = info.applicationInfo
                if (info.packageName == packageName) return@mapNotNull null
                val isGame = appInfo.category == android.content.pm.ApplicationInfo.CATEGORY_GAME
                val isSystemApp = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystemApp && !isGame) return@mapNotNull null
                val label = resolved.loadLabel(packageManager).toString()
                val displayLabel = if (isGame) "$label • jeu" else "$label • application"
                RelayGameChoice(displayLabel, info.packageName)
            }
            .distinctBy { it.packageName }
            .sortedWith(
                compareBy<RelayGameChoice> { if (it.label.endsWith("• jeu")) 0 else 1 }
                    .thenBy { it.label.lowercase() }
            )
    }

    private val backgroundColor = Color.rgb(10, 15, 27)
    private val panelColor = Color.rgb(21, 29, 47)
    private val accentColor = Color.rgb(64, 160, 255)
    private val mutedColor = Color.rgb(160, 174, 195)

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(16))
        background = GradientDrawable().apply {
            setColor(panelColor)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.rgb(37, 53, 76))
        }
        elevation = dp(2).toFloat()
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    private fun sectionTitle(value: String): TextView = text(value, 11f, accentColor, true).apply {
        letterSpacing = 0.10f
        setPadding(dp(1), 0, 0, dp(10))
    }

    private fun surfaceBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(backgroundColor)
        cornerRadius = dp(10).toFloat()
        setStroke(dp(1), Color.rgb(37, 53, 76))
    }

    private fun field(parent: LinearLayout, label: String, hint: String): EditText {
        parent.addView(text(label, 12f, mutedColor, true).apply {
            setPadding(0, dp(9), 0, dp(5))
        })
        return EditText(this).apply {
            setSingleLine(true)
            setText(hint)
            setTextColor(Color.WHITE)
            setHintTextColor(mutedColor)
            textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = surfaceBackground()
            parent.addView(this, matchWrap())
        }
    }

    private fun actionButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(accentColor)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.rgb(94, 157, 255))
            }
            minHeight = dp(46)
            setOnClickListener { action() }
        }

    private fun text(value: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.START
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun status(value: String, warning: Boolean = false) {
        if (!::statusView.isInitialized) return
        statusView.text = value
        statusView.setTextColor(
            if (warning) Color.rgb(255, 190, 110) else accentColor
        )
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}
