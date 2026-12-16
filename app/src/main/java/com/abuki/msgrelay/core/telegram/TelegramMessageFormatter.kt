package com.abuki.msgrelay.core.telegram

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Client-side port of the former backend formatting pipeline
 * (previously backend/app/telegram_bot.py): OTP extraction and the
 * Telegram message layout, produced entirely on-device.
 */
object TelegramMessageFormatter {

    data class FormattedMessage(val markdown: String, val plain: String)

    private val OTP_DIRECT = Regex(
        "(?i)(?:code|otp|código|kod|pin|is|secret|verification|password|passcode)\\b[^\\d]{0,10}(\\d{4,8})\\b"
    )
    private val SECURITY_HINT = Regex(
        "(?i)\\b(?:verification|security|login|confirm|authenticate|bank|account|two-factor|2fa|auth)\\b"
    )
    private val ANY_DIGITS = Regex("\\b(\\d{4,8})\\b")

    private val UTC_TIMESTAMP = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** Extracts a verification/OTP code from an SMS body, if present. */
    fun extractOtp(body: String): String? {
        OTP_DIRECT.find(body)?.let { return it.groupValues[1] }
        if (SECURITY_HINT.containsMatchIn(body)) {
            ANY_DIGITS.find(body)?.let { return it.groupValues[1] }
        }
        return null
    }

    /** Builds both the Markdown and plain-text variants of a relayed SMS. */
    fun formatSms(
        sender: String,
        body: String,
        receivedAtMillis: Long?,
        simSlot: Int?
    ): FormattedMessage {
        val time = try {
            receivedAtMillis?.let { UTC_TIMESTAMP.format(Date(it)) }
        } catch (e: Exception) {
            null
        } ?: UTC_TIMESTAMP.format(Date())

        val simInfo = simSlot?.let { " [SIM ${it + 1}]" } ?: ""
        val otp = extractOtp(body)

        val markdown = buildString {
            append("📩 *New SMS Received*").append(simInfo).append('\n')
            append("👤 *From:* `").append(sender).append("`\n")
            append("🕒 *Time:* ").append(time).append('\n')
            if (otp != null) {
                append("🔑 *Verification Code:* `").append(otp).append("` _(Tap to copy)_\n")
            }
            append("━━━━━━━━━━━━━━━━━━━━\n")
            append(body)
        }

        val plain = buildString {
            append("📩 New SMS Received").append(simInfo).append('\n')
            append("From: ").append(sender).append('\n')
            append("Time: ").append(time).append('\n')
            if (otp != null) {
                append("Verification Code: ").append(otp).append('\n')
            }
            append("--------------------\n")
            append(body)
        }

        return FormattedMessage(markdown = markdown, plain = plain)
    }
}
