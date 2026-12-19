package com.abuki.msgrelay.core.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Failures of the shared-bot validation server, mapped onto the same shape as
 * [com.abuki.msgrelay.core.telegram.TelegramException] so the delivery pipeline
 * can classify them uniformly.
 */
sealed class ServerException(message: String, cause: Throwable? = null) :
    IOException(message, cause) {

    /** Device token rejected: pairing is gone, retrying can never succeed. */
    class Unauthorized(message: String) : ServerException(message)

    /** Server asked us to slow down (HTTP 429). */
    class RateLimited(val retryAfterSeconds: Int) :
        ServerException("Rate limited (retry after ${retryAfterSeconds}s)")

    /** Request refused for a message/code-specific reason (HTTP 4xx). */
    class Rejected(message: String) : ServerException(message)
}

/**
 * Client for the shared-bot validation server (see server/README.md).
 *
 * Used only by [com.abuki.msgrelay.core.relay.RelayMode.SHARED_BOT]; the
 * own-bot mode never touches this class.
 */
object ServerApiClient {

    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class BotConfig(val botUsername: String?, val botUrl: String?)

    data class PairingSuccess(
        val deviceToken: String,
        val firstName: String?,
        val username: String?
    )

    data class ForwardSuccess(val telegramMessageId: Long?)

    // -- Public API ----------------------------------------------------------

    /** Fetches the shared bot's @username so pairing can deep-link to it. */
    suspend fun fetchConfig(serverUrl: String): Result<BotConfig> =
        withContext(Dispatchers.IO) {
            runCatching {
                val json = execute(serverUrl, "GET", "/api/v1/config", null, null)
                BotConfig(
                    botUsername = json.optString("bot_username").takeIf { it.isNotBlank() },
                    botUrl = json.optString("bot_url").takeIf { it.isNotBlank() }
                )
            }.recoverCatching { throw friendly(it) }
        }

    /** Exchanges the 6-digit code from the bot for a device token. */
    suspend fun pair(
        serverUrl: String,
        pairingCode: String,
        deviceName: String
    ): Result<PairingSuccess> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("pairing_code", pairingCode)
                .put("device_name", deviceName)
            val json = execute(serverUrl, "POST", "/api/v1/pair", payload, null)
            val user = json.optJSONObject("user")
            PairingSuccess(
                deviceToken = json.optString("device_token"),
                firstName = user?.optString("first_name")?.takeIf { it.isNotBlank() },
                username = user?.optString("username")?.takeIf { it.isNotBlank() }
            ).also {
                require(it.deviceToken.isNotBlank()) { "Server returned no device token." }
            }
        }.recoverCatching { throw friendly(it) }
    }

    /** Relays one SMS to Telegram through the shared bot (zero-storage). */
    suspend fun forward(
        serverUrl: String,
        deviceToken: String,
        sender: String,
        body: String,
        receivedAtMillis: Long?,
        simSlot: Int?
    ): Result<ForwardSuccess> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("sender", sender)
                .put("body", body)
                .put("received_at", receivedAtMillis ?: JSONObject.NULL)
                .put("sim_slot", simSlot ?: JSONObject.NULL)
            val json = execute(
                serverUrl, "POST", "/api/v1/forward", payload, deviceToken
            )
            ForwardSuccess(
                telegramMessageId = json.optLong("telegram_message_id", -1L)
                    .takeIf { it >= 0 }
            )
        }.recoverCatching { throw friendly(it) }
    }

    /** Best-effort server-side unpair when the user unpairs locally. */
    suspend fun unpair(serverUrl: String, deviceToken: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                execute(serverUrl, "POST", "/api/v1/device/unpair", JSONObject(), deviceToken)
            }.recoverCatching { throw friendly(it) }
                .map { }
        }

    // -- Internals ------------------------------------------------------------

    private fun execute(
        serverUrl: String,
        method: String,
        path: String,
        payload: JSONObject?,
        deviceToken: String?
    ): JSONObject {
        val url = serverUrl.trim().removeSuffix("/") + path
        val body = (payload ?: JSONObject()).toString().toRequestBody(JSON)

        val builder = Request.Builder().url(url)
        if (method == "POST") builder.post(body) else builder.get()
        deviceToken?.let { builder.header("Authorization", "Bearer $it") }

        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string() ?: "{}"
            val detail = detailOf(text)

            return when {
                response.isSuccessful -> {
                    val json = JSONObject(text)
                    if (json.has("detail") && !json.has("device_token") &&
                        !json.has("bot_username") && !json.has("status")
                    ) {
                        throw ServerException.Rejected(detail)
                    }
                    json
                }
                response.code == 401 ->
                    throw ServerException.Unauthorized(detail)
                response.code == 429 ->
                    throw ServerException.RateLimited(retryAfterSeconds = 30)
                response.code in 400..499 ->
                    throw ServerException.Rejected(detail)
                else ->
                    throw IOException("Server error HTTP ${response.code}: $detail")
            }
        }
    }

    private fun detailOf(body: String): String = try {
        val json = JSONObject(body)
        json.optString("detail").takeIf { it.isNotBlank() }
            ?: json.optString("message").takeIf { it.isNotBlank() }
            ?: "Request failed"
    } catch (e: Exception) {
        "Request failed"
    }

    private fun friendly(error: Throwable): IOException = when (error) {
        is ServerException -> error
        is UnknownHostException -> IOException("Cannot reach the relay server.", error)
        is SocketTimeoutException -> IOException("The relay server took too long.", error)
        is IOException -> IOException("Network error while reaching the relay server.", error)
        else -> IOException("Unexpected error contacting the relay server.", error)
    }
}
