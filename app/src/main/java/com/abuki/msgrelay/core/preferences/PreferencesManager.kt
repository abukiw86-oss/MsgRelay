package com.abuki.msgrelay.core.preferences

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.security.SecureRandom

/**
 * Non-secret device settings. Secrets (bot token, chat id) live in the
 * encrypted [com.abuki.msgrelay.core.security.Vault], never here.
 */
class PreferencesManager private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "sms_relay_prefs"

        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_TG_USERNAME = "tg_username"
        private const val KEY_TG_FIRST_NAME = "tg_first_name"
        private const val KEY_FORWARDING_ENABLED = "forwarding_enabled"
        private const val KEY_UPDATE_OFFSET = "telegram_update_offset"
        private const val KEY_PAIRING_CODE = "pairing_code"
        private const val KEY_PAIRING_CODE_EXPIRES = "pairing_code_expires_at"
        private const val KEY_PAIRING_ATTEMPTS = "pairing_attempts"

        private const val PAIRING_CODE_TTL_MS = 15 * 60 * 1000L

        /** Default shared-bot server; swap after deploying (see server/README.md). */
        const val DEFAULT_SERVER_URL = "https://msgrelay.alwaysdata.net"

        @Volatile
        private var INSTANCE: PreferencesManager? = null

        fun getInstance(context: Context): PreferencesManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: PreferencesManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, defaultDeviceModel()) ?: defaultDeviceModel()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()

    /**
     * Base URL of the shared-bot validation server (Alwaysdata deployment).
     * Only used by [com.abuki.msgrelay.core.relay.RelayMode.SHARED_BOT]; the
     * own-bot mode never contacts it.
     */
    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(value) = prefs.edit()
            .putString(KEY_SERVER_URL, value.trim().removeSuffix("/"))
            .apply()

    var telegramUsername: String?
        get() = prefs.getString(KEY_TG_USERNAME, null)
        set(value) = prefs.edit().putString(KEY_TG_USERNAME, value).apply()

    var telegramFirstName: String?
        get() = prefs.getString(KEY_TG_FIRST_NAME, null)
        set(value) = prefs.edit().putString(KEY_TG_FIRST_NAME, value).apply()

    var isForwardingEnabled: Boolean
        get() = prefs.getBoolean(KEY_FORWARDING_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_FORWARDING_ENABLED, value).apply()

    /** getUpdates offset - resumes the bot's update stream across restarts. */
    var telegramUpdateOffset: Long
        get() = prefs.getLong(KEY_UPDATE_OFFSET, 0L)
        set(value) = prefs.edit().putLong(KEY_UPDATE_OFFSET, value).apply()

    // -- Pairing session -------------------------------------------------------

    val pairingCode: String?
        get() = prefs.getString(KEY_PAIRING_CODE, null)

    val pairingCodeExpiresAt: Long
        get() = prefs.getLong(KEY_PAIRING_CODE_EXPIRES, 0L)

    val pairingCodeIsValid: Boolean
        get() = pairingCode != null && System.currentTimeMillis() < pairingCodeExpiresAt

    /**
     * Starts (or resumes) a pairing session with a fresh 6-digit code valid
     * for 15 minutes. Also resets the wrong-attempt counter.
     */
    fun startPairing(): String {
        // Only resume a well-formed 6-digit code. (An earlier version of this
        // generator emitted 1,000,000 digits instead of 6, which froze the UI
        // in text layout and exhausted native memory; discard any such value.)
        pairingCode?.takeIf { pairingCodeIsValid && it.length == 6 }?.let { return it }

        val code = SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')
        prefs.edit()
            .putString(KEY_PAIRING_CODE, code)
            .putLong(KEY_PAIRING_CODE_EXPIRES, System.currentTimeMillis() + PAIRING_CODE_TTL_MS)
            .putInt(KEY_PAIRING_ATTEMPTS, 0)
            .apply()
        return code
    }

    /** Records a failed /start attempt; returns the total failures this session. */
    fun registerPairingAttempt(): Int {
        val total = prefs.getInt(KEY_PAIRING_ATTEMPTS, 0) + 1
        prefs.edit().putInt(KEY_PAIRING_ATTEMPTS, total).apply()
        return total
    }

    fun resetPairingAttempts() {
        prefs.edit().remove(KEY_PAIRING_ATTEMPTS).apply()
    }

    fun clearPairingCode() {
        prefs.edit()
            .remove(KEY_PAIRING_CODE)
            .remove(KEY_PAIRING_CODE_EXPIRES)
            .remove(KEY_PAIRING_ATTEMPTS)
            .apply()
    }

    /** Stores the Telegram display identity confirmed during binding. */
    fun saveTelegramUser(firstName: String?, username: String?) {
        prefs.edit()
            .putString(KEY_TG_FIRST_NAME, firstName)
            .putString(KEY_TG_USERNAME, username)
            .apply()
    }

    /** Unpair: clears Telegram identity, pairing state, and the update offset. */
    fun clearPairing() {
        prefs.edit()
            .remove(KEY_TG_FIRST_NAME)
            .remove(KEY_TG_USERNAME)
            .remove(KEY_UPDATE_OFFSET)
            .remove(KEY_PAIRING_CODE)
            .remove(KEY_PAIRING_CODE_EXPIRES)
            .remove(KEY_PAIRING_ATTEMPTS)
            .apply()
    }

    private fun defaultDeviceModel(): String {
        val manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL
        return if (model.startsWith(manufacturer, ignoreCase = true)) {
            model
        } else {
            "$manufacturer $model"
        }
    }
}
