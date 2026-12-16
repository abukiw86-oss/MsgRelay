package com.abuki.msgrelay.core.commands

import android.content.Context
import android.util.Log
import com.abuki.msgrelay.core.database.LocalDatabase
import com.abuki.msgrelay.core.preferences.PreferencesManager
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.core.telegram.TelegramApiClient
import com.abuki.msgrelay.worker.CommandPollWorker
import com.abuki.msgrelay.worker.SyncForegroundService
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

data class PollOutcome(val updatesProcessed: Int, val bound: Boolean)

/**
 * On-device replacement for the former server webhook.
 *
 * Long-polls the user's own bot for commands (/start, /status, /unpair) and
 * applies them against local state. There is no server: the phone is the only
 * consumer of its own bot's update stream.
 */
object CommandPoller {

    private const val TAG = "CommandPoller"

    /** Wrong /start codes accepted per pairing session before the code is invalidated. */
    private const val MAX_PAIRING_ATTEMPTS = 10

    /** Telegram allows a single getUpdates consumer - serialize cycles in-process. */
    private val mutex = Mutex()

    /**
     * Runs one getUpdates cycle and handles every received command.
     * @param botToken the token to poll with (entered token during pairing,
     *                 vault token once bound)
     */
    suspend fun pollOnce(
        context: Context,
        botToken: String,
        timeoutSeconds: Int = 25
    ): PollOutcome = mutex.withLock {
        val prefs = PreferencesManager.getInstance(context)
        val vault = Vault.getInstance(context)

        val updates = TelegramApiClient.getUpdates(botToken, prefs.telegramUpdateOffset, timeoutSeconds)
            .getOrElse { error ->
                Log.w(TAG, "getUpdates failed: ${error.message}")
                return@withLock PollOutcome(0, vault.isBound)
            }

        var bound = vault.isBound
        for (update in updates) {
            // Advance the offset first: a crash mid-handling must not loop forever.
            prefs.telegramUpdateOffset = update.updateId + 1
            bound = handle(context, botToken, prefs, vault, update) || bound
        }

        PollOutcome(updates.size, bound)
    }

    // -- Command handlers ------------------------------------------------------

    /** @return true when this poll just bound the device to the chat. */
    private suspend fun handle(
        context: Context,
        botToken: String,
        prefs: PreferencesManager,
        vault: Vault,
        update: TelegramApiClient.IncomingUpdate
    ): Boolean {
        val text = update.text?.trim().orEmpty()
        if (text.isEmpty()) return vault.isBound

        return try {
            val command = text.substringBefore(' ').substringBefore('@').lowercase(Locale.US)
            val argument = text.substringAfter(' ', "").trim()

            when (command) {
                "/start" -> handleStart(botToken, prefs, vault, update, argument)
                "/status" -> handleStatus(context, prefs, vault, botToken, update)
                "/unpair" -> handleUnpair(context, prefs, vault, botToken, update)
                else -> {
                    replyHelp(botToken, prefs, vault, update)
                    false
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle incoming command: ${e.message}")
            vault.isBound
        }
    }

    private suspend fun handleStart(
        botToken: String,
        prefs: PreferencesManager,
        vault: Vault,
        update: TelegramApiClient.IncomingUpdate,
        argument: String
    ): Boolean {
        if (vault.isBound) {
            reply(
                botToken, update.chatId,
                "✅ *Already linked*\n\nThis phone is relaying SMS to this chat.\n\n" +
                    "Commands: /status · /unpair"
            )
            return true
        }

        val expected = prefs.pairingCode
        if (expected != null && prefs.pairingCodeIsValid && argument == expected) {
            prefs.resetPairingAttempts()
            prefs.saveTelegramUser(update.fromFirstName, update.fromUsername)
            prefs.clearPairingCode()
            vault.saveBinding(botToken, update.chatId)
            Log.i(TAG, "Device bound to Telegram chat ${update.chatId}")
            reply(
                botToken, update.chatId,
                "🎉 *Device linked successfully!*\n\n" +
                    "Any SMS received on this phone will now be forwarded here.\n\n" +
                    "Commands: /status · /unpair"
            )
            return true
        }

        // Wrong or missing code: rate-limit pairing attempts on-device so a
        // code cannot be brute-forced by messaging the bot.
        val failures = prefs.registerPairingAttempt()
        if (failures >= MAX_PAIRING_ATTEMPTS) {
            Log.w(TAG, "Pairing invalidated after $failures failed attempts.")
            prefs.clearPairingCode()
        }
        reply(
            botToken, update.chatId,
            "⚠️ That pairing code isn't active.\nOpen the Message on Telegram app and start pairing to get a fresh code."
        )
        return false
    }

    private suspend fun handleStatus(
        context: Context,
        prefs: PreferencesManager,
        vault: Vault,
        botToken: String,
        update: TelegramApiClient.IncomingUpdate
    ): Boolean {
        if (!vault.isBound) {
            reply(botToken, update.chatId, "ℹ️ This device is not linked yet. Open the app to pair it.")
            return false
        }

        val db = LocalDatabase.getInstance(context)
        val status = buildString {
            append("📊 *Relay Status*\n\n")
            append("⏳ Queued: ").append(db.getPendingCount()).append('\n')
            append("✅ Delivered: ").append(db.countStatus(LocalDatabase.STATUS_SENT)).append('\n')
            append("❌ Failed: ").append(db.countStatus(LocalDatabase.STATUS_FAILED)).append('\n')
            append("📡 Forwarding: ").append(if (prefs.isForwardingEnabled) "on" else "paused")
        }
        reply(botToken, update.chatId, status)
        return true
    }

    private suspend fun handleUnpair(
        context: Context,
        prefs: PreferencesManager,
        vault: Vault,
        botToken: String,
        update: TelegramApiClient.IncomingUpdate
    ): Boolean {
        if (!vault.isBound) {
            reply(botToken, update.chatId, "ℹ️ This device is not linked.")
            return false
        }

        // Reply first - the token is wiped immediately afterwards.
        reply(botToken, update.chatId, "🧹 *Device unlinked.*\n\nForwarding stopped. Pair again from the app anytime.")
        vault.clear()
        prefs.clearPairing()
        CommandPollWorker.cancel(context)
        SyncForegroundService.stop(context)
        Log.i(TAG, "Device unpaired from Telegram chat ${update.chatId}")
        return false
    }

    private suspend fun replyHelp(
        botToken: String,
        prefs: PreferencesManager,
        vault: Vault,
        update: TelegramApiClient.IncomingUpdate
    ) {
        when {
            vault.isBound -> reply(
                botToken, update.chatId,
                "🤖 *Commands*\n\n/status - relay statistics\n/unpair - disconnect this phone"
            )
            prefs.pairingCode != null -> reply(
                botToken, update.chatId,
                "⏳ Waiting for pairing.\nOpen the app and send the code it shows you as:\n`/start <code>`"
            )
            // Unpaired with no active code: stay silent.
        }
    }

    private suspend fun reply(botToken: String, chatId: Long, text: String) {
        TelegramApiClient.sendMessage(botToken, chatId, text)
            .onFailure { Log.w(TAG, "Failed to reply to command: ${it.message}") }
    }
}
