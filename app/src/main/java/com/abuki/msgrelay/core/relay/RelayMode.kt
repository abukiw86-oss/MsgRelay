package com.abuki.msgrelay.core.relay

/**
 * How this device delivers messages to Telegram.
 *
 * SHARED_BOT - primary flow: pairs with the community bot through the
 *              validation server (server relays SMS, zero-storage).
 * OWN_BOT    - private flow: the user's own @BotFather token, fully
 *              serverless, device talks straight to api.telegram.org.
 */
enum class RelayMode {
    SHARED_BOT,
    OWN_BOT;

    companion object {
        fun fromName(name: String?): RelayMode? =
            entries.firstOrNull { it.name == name }
    }
}
