package com.abuki.msgrelay.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted at-rest storage for the relay's identity secrets.
 *
 * The architecture is serverless: the user's own Telegram bot token and the
 * bound chat id exist ONLY on this device. Values are sealed with an
 * AES-256-GCM key generated inside the Android Keystore, so key material
 * never leaves secure hardware (when available) and never appears in
 * SharedPreferences in plaintext.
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

        private const val KEY_BOT_TOKEN = "bot_token"
        private const val KEY_CHAT_ID = "chat_id"

        @Volatile
        private var INSTANCE: Vault? = null

        fun getInstance(context: Context): Vault =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Vault(context.applicationContext).also { INSTANCE = it }
            }
    }

    /** True once this device is bound to a Telegram chat with a usable bot token. */
    val isBound: Boolean
        get() = !botToken.isNullOrBlank() && chatId != null

    var botToken: String?
        get() = prefs.getString(KEY_BOT_TOKEN, null)?.let { open(it) }
        set(value) = putSecret(KEY_BOT_TOKEN, value)

    var chatId: Long?
        get() = prefs.getString(KEY_CHAT_ID, null)?.let { open(it)?.toLongOrNull() }
        set(value) = putSecret(KEY_CHAT_ID, value?.toString())

    /** Persists a confirmed device-to-chat binding. Called by the pairing flow. */
    fun saveBinding(token: String, chat: Long) {
        prefs.edit()
            .putString(KEY_BOT_TOKEN, seal(token))
            .putString(KEY_CHAT_ID, seal(chat.toString()))
            .apply()
    }

    /** Removes every secret from the device (unpair). */
    fun clear() {
        prefs.edit().clear().apply()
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
