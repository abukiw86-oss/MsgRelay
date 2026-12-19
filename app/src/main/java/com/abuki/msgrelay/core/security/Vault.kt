package com.abuki.msgrelay.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.abuki.msgrelay.core.relay.RelayMode
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted at-rest storage for the relay's identity secrets.
 *
 * Two binding shapes are supported (see [com.abuki.msgrelay.core.relay.RelayMode]):
 *  - SHARED_BOT: a server-issued device token for the community bot;
 *  - OWN_BOT:    the user's own Telegram bot token + bound chat id.
 *
 * Either way, secrets are sealed with an AES-256-GCM key generated inside the
 * Android Keystore: key material never leaves secure hardware (when available)
 * and never appears in SharedPreferences in plaintext.
 */
class Vault private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "relay_vault"
        private const val KEY_ALIAS = "msgrelay_vault_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val VALUE_SEPARATOR = "|"

        private const val KEY_MODE = "relay_mode"
        private const val KEY_BOT_TOKEN = "bot_token"
        private const val KEY_CHAT_ID = "chat_id"
        private const val KEY_DEVICE_TOKEN = "device_token"

        @Volatile
        private var INSTANCE: Vault? = null

        fun getInstance(context: Context): Vault =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Vault(context.applicationContext).also { INSTANCE = it }
            }
    }

    /** Which delivery mode this device is bound to, or null when unpaired. */
    var mode: RelayMode?
        get() = RelayMode.fromName(prefs.getString(KEY_MODE, null))
        private set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_MODE) else putString(KEY_MODE, value.name)
            }.apply()
        }

    /** True once this device holds usable credentials for its mode. */
    val isBound: Boolean
        get() = when (mode) {
            RelayMode.SHARED_BOT -> !deviceToken.isNullOrBlank()
            RelayMode.OWN_BOT -> !botToken.isNullOrBlank() && chatId != null
            null -> false
        }

    /** Server-issued token for the shared-bot (server-relayed) mode. */
    var deviceToken: String?
        get() = prefs.getString(KEY_DEVICE_TOKEN, null)?.let { open(it) }
        set(value) = putSecret(KEY_DEVICE_TOKEN, value)

    /** User's own bot token (serverless mode). */
    var botToken: String?
        get() = prefs.getString(KEY_BOT_TOKEN, null)?.let { open(it) }
        set(value) = putSecret(KEY_BOT_TOKEN, value)

    /** Chat the own-bot mode relays into (serverless mode). */
    var chatId: Long?
        get() = prefs.getString(KEY_CHAT_ID, null)?.let { open(it)?.toLongOrNull() }
        set(value) = putSecret(KEY_CHAT_ID, value?.toString())

    /** Persists a shared-bot binding confirmed by the validation server. */
    fun saveSharedBinding(deviceToken: String) {
        clearSecrets()
        this.mode = RelayMode.SHARED_BOT
        putSecret(KEY_DEVICE_TOKEN, deviceToken)
    }

    /** Persists an own-bot binding confirmed by /start <code>. */
    fun saveOwnBinding(token: String, chat: Long) {
        clearSecrets()
        this.mode = RelayMode.OWN_BOT
        putSecret(KEY_BOT_TOKEN, token)
        putSecret(KEY_CHAT_ID, chat.toString())
    }

    /** Removes every secret and the mode from the device (unpair). */
    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun clearSecrets() {
        prefs.edit()
            .remove(KEY_DEVICE_TOKEN)
            .remove(KEY_BOT_TOKEN)
            .remove(KEY_CHAT_ID)
            .apply()
    }

    // -- Keystore-backed AES-256-GCM sealing ---------------------------------

    private fun putSecret(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, seal(value))
        }.apply()
    }

    private fun seal(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, obtainKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) +
            VALUE_SEPARATOR +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun open(sealed: String): String? = try {
        val parts = sealed.split(VALUE_SEPARATOR, limit = 2)
        require(parts.size == 2) { "Malformed vault entry" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            obtainKey(),
            GCMParameterSpec(GCM_TAG_BITS, Base64.decode(parts[0], Base64.NO_WRAP))
        )
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (e: Exception) {
        // Key invalidated or entry corrupted: treat as absent rather than crash.
        null
    }

    private fun obtainKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
