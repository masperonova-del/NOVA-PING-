package com.novaping.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-local WireGuard identity storage.
 *
 * The Curve25519 private key is encrypted with an AES-256-GCM key held by
 * Android Keystore. Only ciphertext and the GCM IV are persisted in private
 * app preferences. The public key is derived on demand and is safe to share
 * with the relay administrator for peer enrollment.
 *
 * A partially missing/corrupt identity fails closed. It is never silently
 * replaced, because doing so would produce a new public key that the relay
 * has not enrolled.
 */
internal object WireGuardClientIdentityStore {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val AES_KEY_ALIAS = "nova-ping-wireguard-identity-aes-v1"
    private const val PREFERENCES = "nova_wireguard_identity_v1"
    private const val PRIVATE_KEY_CIPHERTEXT = "private_key_ciphertext"
    private const val PRIVATE_KEY_IV = "private_key_iv"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private val lock = Any()

    fun publicKey(context: Context): String = synchronized(lock) {
        loadOrCreateKeyPair(context.applicationContext).publicKey.toBase64()
    }

    /**
     * Builds a short-lived wg-quick profile. The private key is never returned
     * separately and the resulting config must not be logged or persisted.
     */
    fun buildConfig(context: Context, profile: WireGuardRelayProfile): String =
        synchronized(lock) {
            val keyPair = loadOrCreateKeyPair(context.applicationContext)
            WireGuardConfigFactory.build(
                WireGuardRelayParameters(
                    interfacePrivateKey = keyPair.privateKey.toBase64(),
                    interfaceAddressesCidr = profile.interfaceAddressesCidr,
                    dnsServers = profile.dnsServers,
                    peerPublicKey = profile.peerPublicKey,
                    endpointHost = profile.endpointHost,
                    endpointPort = profile.endpointPort,
                    selectedGamePackage = profile.selectedGamePackage,
                    persistentKeepaliveSeconds = profile.persistentKeepaliveSeconds
                )
            )
        }

    /**
     * Deletes the local identity. Callers must first ensure no WireGuard
     * tunnel is active and must warn that the relay will need a new peer key.
     */
    fun deleteIdentity(context: Context) = synchronized(lock) {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        check(preferences.edit().clear().commit()) {
            "Impossible d'effacer l'identité WireGuard locale"
        }
        val keyStore = loadKeyStore()
        if (keyStore.containsAlias(AES_KEY_ALIAS)) {
            keyStore.deleteEntry(AES_KEY_ALIAS)
        }
    }

    private fun loadOrCreateKeyPair(context: Context): KeyPair {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val ciphertext = preferences.getString(PRIVATE_KEY_CIPHERTEXT, null)
        val iv = preferences.getString(PRIVATE_KEY_IV, null)

        if (ciphertext != null || iv != null) {
            check(!ciphertext.isNullOrBlank() && !iv.isNullOrBlank()) {
                "Identité WireGuard incomplète : réinitialisation explicite requise"
            }
            val encryptedBytes = Base64.decode(ciphertext, Base64.NO_WRAP)
            val ivBytes = Base64.decode(iv, Base64.NO_WRAP)
            check(ivBytes.size == 12) { "IV de l'identité WireGuard invalide" }

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, loadOrCreateAesKey(), GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            val privateKeyBytes = cipher.doFinal(encryptedBytes)
            val privateKey = String(privateKeyBytes, StandardCharsets.US_ASCII)
            privateKeyBytes.fill(0)
            return KeyPair(Key.fromBase64(privateKey))
        }

        val generated = KeyPair()
        val privateKeyBytes = generated.privateKey.toBase64().toByteArray(StandardCharsets.US_ASCII)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, loadOrCreateAesKey())
            val encryptedBytes = cipher.doFinal(privateKeyBytes)
            val encodedCiphertext = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP)
            val encodedIv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            check(
                preferences.edit()
                    .putString(PRIVATE_KEY_CIPHERTEXT, encodedCiphertext)
                    .putString(PRIVATE_KEY_IV, encodedIv)
                    .commit()
            ) {
                "Impossible d'enregistrer l'identité WireGuard chiffrée"
            }
        } finally {
            privateKeyBytes.fill(0)
        }
        return generated
    }

    private fun loadOrCreateAesKey(): SecretKey {
        val keyStore = loadKeyStore()
        val existing = keyStore.getKey(AES_KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        check(existing == null) { "Type de clé Android Keystore inattendu" }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                AES_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
}
