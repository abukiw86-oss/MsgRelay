package com.abuki.msgrelay.core.relay

import android.content.Context
import android.util.Log
import com.abuki.msgrelay.core.database.LocalDatabase
import com.abuki.msgrelay.core.database.LocalMessage
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.core.telegram.TelegramApiClient
import com.abuki.msgrelay.core.telegram.TelegramException
import com.abuki.msgrelay.core.telegram.TelegramMessageFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
     */
    suspend fun deliver(context: Context, message: LocalMessage): DeliveryResult =
        withContext(Dispatchers.IO) {
            val db = LocalDatabase.getInstance(context)
            val vault = Vault.getInstance(context)
            val token = vault.botToken
            val chatId = vault.chatId

            if (token.isNullOrBlank() || chatId == null) {
                // Cannot deliver until the user (re)binds; keep the message queued.
                db.markStatus(message.id, LocalDatabase.STATUS_PENDING, "Device not bound to Telegram")
                return@withContext DeliveryResult.Offline("Device not bound to Telegram")
            }

            val formatted = TelegramMessageFormatter.formatSms(
                sender = message.sender,
                body = message.body,
                receivedAtMillis = message.timestamp,
                simSlot = message.simSlot
            )

            val result = TelegramApiClient.sendMessage(token, chatId, formatted.markdown)
            return@withContext result.fold(
                onSuccess = { messageId ->
                    db.markStatus(message.id, LocalDatabase.STATUS_SENT)
                    Log.i(TAG, "SMS id ${message.id} delivered to Telegram (telegram message $messageId)")
                    DeliveryResult.Delivered(messageId)
                },
                onFailure = { error ->
                    val reason = error.message ?: "Unknown delivery error"
                    db.incrementRetry(message.id)
                    Log.w(TAG, "Delivery failed for SMS id ${message.id}: $reason")

                    when (error) {
                        is TelegramException.Unauthorized -> {
                            db.markStatus(message.id, LocalDatabase.STATUS_FAILED, reason)
                            DeliveryResult.Unauthorized(reason)
                        }
                        is TelegramException.Rejected -> {
                            db.markStatus(message.id, LocalDatabase.STATUS_PENDING, reason)
                            DeliveryResult.Rejected(reason)
                        }
                        is TelegramException.RateLimited -> {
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
                        // Token is dead: sweeping keeps the engine from
                        // hammering Telegram one row at a time forever.
                        unauthorized = true
                        db.markAllPendingFailed("Telegram bot token is invalid or revoked")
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
