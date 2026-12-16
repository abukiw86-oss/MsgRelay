package com.abuki.msgrelay.core.telegram

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Typed Telegram failures so the sync engine can tell
 * "retry later" apart from "retrying will never work".
 */
sealed class TelegramException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** Token invalid/revoked or bot deleted: retrying can never succeed. */
    class Unauthorized(message: String) : TelegramException(message)

    /** Telegram asked us to slow down (HTTP 429). */
    class RateLimited(val retryAfterSeconds: Int) :
        TelegramException("Rate limited by Telegram (retry after ${retryAfterSeconds}s)")

    /** Telegram refused the call for a message-specific reason (HTTP 400). */
    class Rejected(message: String) : TelegramException(message)

    /** Another getUpdates consumer is active (HTTP 409) - benign, just skip this cycle. */
    class Conflict : TelegramException("Another getUpdates consumer is active")
}

/**
 * Direct, serverless Telegram Bot API client.
 *
 * The device talks to api.telegram.org over HTTPS - there is no intermediate
 * server, so message bodies never leave the device except on their way to
 * Telegram itself.
 */
object TelegramApiClient {

    private const val TAG = "TelegramApiClient"
    private const val BASE_URL = "https://api.telegram.org"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    // Read timeout must comfortably exceed the getUpdates long-poll window.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class BotIdentity(val id: Long, val username: String?, val firstName: String?)

    data class IncomingUpdate(
        val updateId: Long,
        val chatId: Long,
        val text: String?,
        val fromFirstName: String?,
        val fromUsername: String?
    )

    // -- Public API ----------------------------------------------------------

    /** Validates a pasted bot token and returns the bot's identity. */
    suspend fun getMe(botToken: String): Result<BotIdentity> = withContext(Dispatchers.IO) {
        try {
            val json = execute(botToken, "getMe", null)
            val result = json.optJSONObject("result")
                ?: return@withContext Result.failure(TelegramException.Rejected("Malformed getMe response"))
            Result.success(
                BotIdentity(
                    id = result.optLong("id"),
                    username = result.optString("username").takeIf { it.isNotBlank() },
                    firstName = result.optString("first_name").takeIf { it.isNotBlank() }
                )
            )
        } catch (e: TelegramException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(friendlyError(e))
        }
    }

    /**
     * Sends one formatted message and returns Telegram's message id.
     * Falls back to plain text automatically when Markdown parsing rejects
     * special characters in an SMS body.
     */
    suspend fun sendMessage(botToken: String, chatId: Long, text: String): Result<Long> =
        withContext(Dispatchers.IO) {
            try {
                val payload = JSONObject()
                    .put("chat_id", chatId)
                    .put("text", text)
                    .put("parse_mode", "Markdown")
                    .put("disable_web_page_preview", true)

                try {
                    val json = execute(botToken, "sendMessage", payload)
                    return@withContext Result.success(messageIdOf(json))
                } catch (e: TelegramException.Rejected) {
                    // Markdown failed on this body: retry once without parse_mode.
                    payload.remove("parse_mode")
                    val json = execute(botToken, "sendMessage", payload)
                    return@withContext Result.success(messageIdOf(json))
                }
            } catch (e: TelegramException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(friendlyError(e))
            }
        }

    /**
     * One getUpdates cycle (long-poll). An empty list means "no updates" or
     * "another consumer is polling" (HTTP 409) - both are harmless.
     */
    suspend fun getUpdates(botToken: String, offset: Long, timeoutSeconds: Int): Result<List<IncomingUpdate>> =
        withContext(Dispatchers.IO) {
            try {
                val payload = JSONObject()
                    .put("offset", offset)
                    .put("timeout", timeoutSeconds)
                    .put("allowed_updates", JSONArray().put("message"))

                val json = try {
                    execute(botToken, "getUpdates", payload)
                } catch (e: TelegramException.Conflict) {
                    return@withContext Result.success(emptyList())
                }

                val updates = json.optJSONArray("result") ?: JSONArray()
                val parsed = ArrayList<IncomingUpdate>(updates.length())
                for (i in 0 until updates.length()) {
                    val update = updates.optJSONObject(i) ?: continue
                    val message = update.optJSONObject("message") ?: continue
                    val chat = message.optJSONObject("chat") ?: continue
                    val from = message.optJSONObject("from")
                    parsed.add(
                        IncomingUpdate(
                            updateId = update.optLong("update_id"),
                            chatId = chat.optLong("id"),
                            text = message.optString("text").takeIf { it.isNotBlank() },
                            fromFirstName = from?.optString("first_name")?.takeIf { it.isNotBlank() },
                            fromUsername = from?.optString("username")?.takeIf { it.isNotBlank() }
                        )
                    )
                }
                Result.success(parsed)
            } catch (e: TelegramException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(friendlyError(e))
            }
        }

    // -- Internals ------------------------------------------------------------

    private fun messageIdOf(json: JSONObject): Long =
        json.optJSONObject("result")?.optLong("message_id") ?: -1L

    /** Executes a Bot API call, mapping HTTP failures onto [TelegramException]s. */
    private fun execute(botToken: String, method: String, payload: JSONObject?): JSONObject {
        val body = (payload ?: JSONObject()).toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("$BASE_URL/bot$botToken/$method")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: "{}"
            val description = descriptionOf(text)

            return when {
                response.isSuccessful -> {
                    val json = JSONObject(text)
                    if (!json.optBoolean("ok", false)) {
                        throw TelegramException.Rejected(description)
                    }
                    json
                }
                response.code == 401 || response.code == 403 || response.code == 404 ->
                    throw TelegramException.Unauthorized(description)
                response.code == 409 -> throw TelegramException.Conflict()
                response.code == 429 -> {
                    val retryAfter = runCatching {
                        JSONObject(text).optJSONObject("parameters")?.optInt("retry_after", 1)
                    }.getOrNull() ?: 1
                    throw TelegramException.RateLimited(retryAfter)
                }
                response.code in 400..499 -> throw TelegramException.Rejected(description)
                else -> throw IOException("Telegram error HTTP ${response.code}: $description")
            }
        }
    }

    private fun descriptionOf(body: String): String = try {
        JSONObject(body).optString("description").takeIf { it.isNotBlank() } ?: "Telegram API error"
    } catch (e: Exception) {
        "Telegram API error"
    }

    private fun friendlyError(e: Throwable): IOException = when (e) {
        is UnknownHostException -> IOException("No internet connection.", e)
        is SocketTimeoutException -> IOException("Telegram took too long to respond.", e)
        is IOException -> IOException("Network error while reaching Telegram.", e)
        else -> IOException("Unexpected error while contacting Telegram.", e)
    }
}
