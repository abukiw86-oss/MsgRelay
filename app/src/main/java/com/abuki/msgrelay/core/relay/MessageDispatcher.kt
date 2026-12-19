package com.abuki.msgrelay.core.relay

import android.content.Context
import android.util.Log
import com.abuki.msgrelay.core.database.LocalDatabase
import com.abuki.msgrelay.core.database.LocalMessage
import com.abuki.msgrelay.core.preferences.PreferencesManager
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.core.server.ServerApiClient
import com.abuki.msgrelay.core.server.ServerException
import com.abuki.msgrelay.core.telegram.TelegramApiClient
import com.abuki.msgrelay.core.telegram.TelegramException
import com.abuki.msgrelay.core.telegram.TelegramMessageFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * The single delivery pipeline shared by every dispatch path
 * (SmsReceiver immediate dispatch, SyncWorker, SyncForegroundService).
 *
 * Rows must be claimed (PENDING -> SENDING) before delivery so concurrent
 * paths can never double-send a message to Telegram.
 */
object MessageDispatcher {

    private const val TAG = "MessageDispatcher"
    private const val BATCH_LIMIT = 100

    sealed interface DeliveryResult {
        data class Delivered(val telegramMessageId: Long?) : DeliveryResult

        /** Telegram rejected this specific message; the rest of the queue can proceed. */
        data class Rejected(val error: String) : DeliveryResult

        /** No connectivity or rate limited: stop the drain and retry shortly. */
        data class Offline(val error: String) : DeliveryResult

        /** Token dead: every future attempt would fail the same way. */
        data class Unauthorized(val error: String) : DeliveryResult
    }

    data class DrainResult(val delivered: Int, val remaining: Int, val unauthorized: Boolean)

    /**
     * Delivers one already-claimed message and records the outcome.
     * Never throws: every failure is mapped onto a [DeliveryResult].
     *
     * Branches on the bound [RelayMode]:
     *  - SHARED_BOT: raw fields go to the validation server, which formats and
     *    relays via the community bot;
     *  - OWN_BOT: formatted on-device and sent straight to api.telegram.org.
     */
    suspend fun deliver(context: Context, message: LocalMessage): DeliveryResult =
        withContext(Dispatchers.IO) {
            val db = LocalDatabase.getInstance(context)
            val vault = Vault.getInstance(context)

            if (!vault.isBound) {
                // Cannot deliver until the user (re)binds; keep the message queued.
                db.markStatus(
                    message.id, LocalDatabase.STATUS_PENDING, "Device not paired"
                )
                return@withContext DeliveryResult.Offline("Device not paired")
            }

            val result = when (vault.mode) {
                RelayMode.SHARED_BOT -> deliverViaServer(context, message, vault)
                RelayMode.OWN_BOT -> deliverViaOwnBot(message, vault)
                null -> Result.failure(IOException("Device not paired"))
            }

            return@withContext result.fold(
                onSuccess = { messageId ->
                    db.markStatus(message.id, LocalDatabase.STATUS_SENT)
                    Log.i(TAG, "SMS id ${message.id} delivered (telegram message $messageId)")
                    DeliveryResult.Delivered(messageId)
                },
                onFailure = { error ->
                    val reason = error.message ?: "Unknown delivery error"
                    db.incrementRetry(message.id)
                    Log.w(TAG, "Delivery failed for SMS id ${message.id}: $reason")

                    when (error) {
                        is TelegramException.Unauthorized,
                        is ServerException.Unauthorized -> {
                            db.markStatus(message.id, LocalDatabase.STATUS_FAILED, reason)
                            DeliveryResult.Unauthorized(reason)
                        }
                        is TelegramException.Rejected,
                        is ServerException.Rejected -> {
                            db.markStatus(message.id, LocalDatabase.STATUS_PENDING, reason)
                            DeliveryResult.Rejected(reason)
                        }
                        is TelegramException.RateLimited,
                        is ServerException.RateLimited -> {
                            db.markStatus(message.id, LocalDatabase.STATUS_PENDING, reason)
                            DeliveryResult.Offline(reason)
                        }
                        else -> {
                            db.markStatus(message.id, LocalDatabase.STATUS_PENDING, reason)
                            DeliveryResult.Offline(reason)
                        }
                    }
                }
            )
        }

    /** Server-relayed path: the server owns formatting and the shared bot. */
    private suspend fun deliverViaServer(
        context: Context,
        message: LocalMessage,
        vault: Vault
    ): Result<Long?> {
        val deviceToken = vault.deviceToken
        if (deviceToken.isNullOrBlank()) {
            return Result.failure(ServerException.Unauthorized("Device not paired"))
        }
        val prefs = PreferencesManager.getInstance(context)
        return ServerApiClient.forward(
            serverUrl = prefs.serverUrl,
            deviceToken = deviceToken,
            sender = message.sender,
            body = message.body,
            receivedAtMillis = message.timestamp,
            simSlot = message.simSlot
        ).map { it.telegramMessageId }
    }

    /** Serverless path: format on-device, talk straight to the Bot API. */
    private suspend fun deliverViaOwnBot(message: LocalMessage, vault: Vault): Result<Long?> {
        val token = vault.botToken
        val chatId = vault.chatId
        if (token.isNullOrBlank() || chatId == null) {
            return Result.failure(TelegramException.Unauthorized("Device not paired"))
        }
        val formatted = TelegramMessageFormatter.formatSms(
            sender = message.sender,
            body = message.body,
            receivedAtMillis = message.timestamp,
            simSlot = message.simSlot
        )
        return TelegramApiClient.sendMessage(token, chatId, formatted.markdown)
    }

    /**
     * Claims and delivers queued messages one at a time until the queue is
     * empty, a batch limit is reached, or a queue-wide failure appears.
     *
     * Stop conditions keep the loop efficient when the network is down or the
     * token is dead: message-specific rejections keep the queue moving, while
     * connectivity/auth failures stop hammering Telegram.
     */
    suspend fun drainQueue(context: Context, limit: Int = BATCH_LIMIT): DrainResult =
        withContext(Dispatchers.IO) {
            val db = LocalDatabase.getInstance(context)
            var delivered = 0
            var unauthorized = false
            var attempts = 0

            while (attempts < limit) {
                val message = db.claimNextPending() ?: break
                attempts++

                when (deliver(context, message)) {
                    is DeliveryResult.Delivered -> delivered++
                    is DeliveryResult.Rejected -> Unit // message-specific: keep the queue moving
                    is DeliveryResult.Offline -> break  // nothing will succeed until connectivity returns
                    is DeliveryResult.Unauthorized -> {
                        // Credentials are dead: sweeping keeps the engine from
                        // hammering one row at a time forever.
                        unauthorized = true
                        db.markAllPendingFailed(
                            when (Vault.getInstance(context).mode) {
                                RelayMode.SHARED_BOT ->
                                    "Pairing revoked - reopen the app to pair again"
                                else -> "Telegram bot token is invalid or revoked"
                            }
                        )
                        break
                    }
                }
            }

            DrainResult(
                delivered = delivered,
                remaining = db.getPendingCount(),
                unauthorized = unauthorized
            )
        }
}
