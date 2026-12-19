"""The shared Telegram bot users pair with.

Behavior mirrors the original v1 bot (archived in backendcodes_backup/):
  /start   -> issues a fresh 6-digit pairing code for this chat
  /status  -> lists paired devices
  /unpair  -> deactivates every paired device for this chat

It also owns message delivery: the server relays SMS to the user's chat
using this single shared bot token.
"""

import logging
import re
from datetime import datetime, timedelta

import httpx
from telegram import Update
from telegram.ext import Application, CommandHandler, ContextTypes

from .config import settings
from .database import SessionLocal
from .models import Device, PairingCode, TelegramUser

logger = logging.getLogger(__name__)

# Cached getMe identity so /api/v1/config can answer without a network call.
_bot_identity: dict | None = None


# ---------------------------------------------------------------------------
# Pairing codes
# ---------------------------------------------------------------------------

def generate_pairing_code(db) -> str:
    """Return a unique, currently-unused 6-digit code."""
    import secrets

    for _ in range(20):
        code = f"{secrets.randbelow(1_000_000):06d}"
        existing = (
            db.query(PairingCode)
            .filter(
                PairingCode.code == code,
                PairingCode.is_used == False,  # noqa: E712
                PairingCode.expires_at > datetime.utcnow(),
            )
            .first()
        )
        if not existing:
            return code
    raise RuntimeError("Unable to allocate a unique pairing code.")


async def start_command(update: Update, context: ContextTypes.DEFAULT_TYPE):
    """Issue a pairing code the user pastes into the app."""
    chat = update.effective_chat
    user = update.effective_user
    if not chat or not user or not update.message:
        return

    db = SessionLocal()
    try:
        db_user = (
            db.query(TelegramUser)
            .filter(TelegramUser.telegram_chat_id == chat.id)
            .first()
        )
        if not db_user:
            db_user = TelegramUser(
                telegram_chat_id=chat.id,
                telegram_username=user.username,
                first_name=user.first_name,
            )
            db.add(db_user)
            db.commit()
            db.refresh(db_user)
        else:
            db_user.telegram_username = user.username
            db_user.first_name = user.first_name
            db.commit()

        # One live code per chat: invalidate older unused ones.
        (
            db.query(PairingCode)
            .filter(
                PairingCode.user_id == db_user.id,
                PairingCode.is_used == False,  # noqa: E712
            )
            .update({"is_used": True})
        )

        code = generate_pairing_code(db)
        expires_at = datetime.utcnow() + timedelta(
            minutes=settings.PAIRING_CODE_EXPIRY_MINUTES
        )
        db.add(
            PairingCode(
                user_id=db_user.id,
                code=code,
                expires_at=expires_at,
                is_used=False,
            )
        )
        db.commit()

        await update.message.reply_text(
            f"👋 *Welcome, {user.first_name or 'there'}!*\n\n"
            "To connect your Android phone:\n"
            "1️⃣ Open the *Message on Telegram* app.\n"
            "2️⃣ Choose *Connect with our bot*.\n"
            "3️⃣ Enter this 6-digit code:\n\n"
            f"👉 `{code}` 👈\n\n"
            f"⏳ _Code expires in {settings.PAIRING_CODE_EXPIRY_MINUTES} minutes._\n"
            "Tap the code above to copy it.",
            parse_mode="Markdown",
        )
    except Exception as exc:
        logger.error("Error handling /start: %s", exc, exc_info=True)
        await update.message.reply_text(
            "⚠️ Could not generate a pairing code. Please try again."
        )
    finally:
        db.close()


async def status_command(update: Update, context: ContextTypes.DEFAULT_TYPE):
    """Show devices paired to this chat."""
    chat = update.effective_chat
    if not chat or not update.message:
        return

    db = SessionLocal()
    try:
        db_user = (
            db.query(TelegramUser)
            .filter(TelegramUser.telegram_chat_id == chat.id)
            .first()
        )
        if not db_user or not db_user.devices:
            await update.message.reply_text(
                "ℹ️ No devices paired yet. Send /start to get a pairing code."
            )
            return

        lines = ["📱 *Connected devices:*\n"]
        for idx, dev in enumerate(db_user.devices, 1):
            status = "🟢 Active" if dev.is_active else "🔴 Inactive"
            last_seen = (
                dev.last_seen_at.strftime("%Y-%m-%d %H:%M UTC")
                if dev.last_seen_at
                else "Never"
            )
            lines.append(f"{idx}. *{dev.device_name}* ({status})\n   _Last seen: {last_seen}_")

        await update.message.reply_text("\n".join(lines), parse_mode="Markdown")
    except Exception as exc:
        logger.error("Error handling /status: %s", exc, exc_info=True)
        await update.message.reply_text("⚠️ Could not retrieve device status.")
    finally:
        db.close()


async def unpair_command(update: Update, context: ContextTypes.DEFAULT_TYPE):
    """Deactivate every device paired to this chat."""
    chat = update.effective_chat
    if not chat or not update.message:
        return

    db = SessionLocal()
    try:
        db_user = (
            db.query(TelegramUser)
            .filter(TelegramUser.telegram_chat_id == chat.id)
            .first()
        )
        if not db_user:
            await update.message.reply_text("ℹ️ No devices to unpair.")
            return

        deactivated = 0
        for dev in db_user.devices:
            if dev.is_active:
                dev.is_active = False
                deactivated += 1
        db.commit()

        if deactivated:
            await update.message.reply_text(
                f"✅ Unpaired {deactivated} device(s). Forwarding has stopped.\n"
                "Send /start to pair again."
            )
        else:
            await update.message.reply_text("ℹ️ No active devices to unpair.")
    except Exception as exc:
        logger.error("Error handling /unpair: %s", exc, exc_info=True)
        await update.message.reply_text("⚠️ Could not unpair devices.")
    finally:
        db.close()


# ---------------------------------------------------------------------------
# Message delivery (zero-storage: bodies are never persisted)
# ---------------------------------------------------------------------------

def extract_otp(body: str) -> str | None:
    match = re.search(
        r"(?i)(?:code|otp|código|kod|pin|is|secret|verification|password|passcode)"
        r"\b[^\d]{0,10}(\d{4,8})\b",
        body,
    )
    if match:
        return match.group(1)
    if re.search(
        r"(?i)\b(?:verification|security|login|confirm|authenticate|bank|account|two-factor|2fa|auth)\b",
        body,
    ):
        match = re.search(r"\b(\d{4,8})\b", body)
        if match:
            return match.group(1)
    return None


async def send_sms_to_telegram(
    chat_id: int,
    sender: str,
    body: str,
    received_at: int | None = None,
    sim_slot: int | None = None,
) -> int | None:
    """Format and send one SMS to the user's chat. Returns Telegram message id."""
    if not settings.TELEGRAM_BOT_TOKEN:
        raise ValueError("TELEGRAM_BOT_TOKEN is not configured.")

    time_str = datetime.utcnow().strftime("%Y-%m-%d %H:%M:%S UTC")
    if received_at:
        try:
            dt = datetime.utcfromtimestamp(received_at / 1000.0)
            time_str = dt.strftime("%Y-%m-%d %H:%M:%S UTC")
        except Exception:
            pass

    sim_info = f" [SIM {sim_slot + 1}]" if sim_slot is not None else ""
    otp_code = extract_otp(body)
    otp_section = (
        f"\n🔑 *Verification Code:* `{otp_code}` _(Tap to copy)_\n" if otp_code else ""
    )

    markdown_text = (
        f"📩 *New SMS Received*{sim_info}\n"
        f"👤 *From:* `{sender}`\n"
        f"🕒 *Time:* {time_str}\n"
        f"{otp_section}"
        "━━━━━━━━━━━━━━━━━━━━\n"
        f"{body}"
    )

    url = f"https://api.telegram.org/bot{settings.TELEGRAM_BOT_TOKEN}/sendMessage"
    payload = {
        "chat_id": chat_id,
        "text": markdown_text,
        "parse_mode": "Markdown",
        "disable_web_page_preview": True,
    }

    async with httpx.AsyncClient(timeout=10.0) as client:
        resp = await client.post(url, json=payload)
        if resp.status_code == 200:
            return resp.json().get("result", {}).get("message_id")

        # Markdown rejected (special chars in SMS body): retry as plain text.
        plain_otp = f"\nVerification Code: {otp_code}\n" if otp_code else ""
        plain_text = (
            f"📩 New SMS Received{sim_info}\n"
            f"From: {sender}\n"
            f"Time: {time_str}\n"
            f"{plain_otp}"
            "--------------------\n"
            f"{body}"
        )
        resp2 = await client.post(
            url,
            json={
                "chat_id": chat_id,
                "text": plain_text,
                "disable_web_page_preview": True,
            },
        )
        if resp2.status_code == 200:
            return resp2.json().get("result", {}).get("message_id")

        logger.error(
            "Telegram send failed: HTTP %s - %s", resp2.status_code, resp2.text[:300]
        )
        return None


# ---------------------------------------------------------------------------
# Bot application wiring
# ---------------------------------------------------------------------------

async def refresh_bot_identity(bot) -> dict:
    """Cache getMe() so the app can show the bot's username during pairing."""
    global _bot_identity
    if _bot_identity is None:
        try:
            me = await bot.get_me()
            _bot_identity = {"id": me.id, "username": me.username}
        except Exception as exc:
            logger.warning("getMe failed: %s", exc)
            _bot_identity = {}
    return _bot_identity


def create_bot_app() -> Application | None:
    if not settings.TELEGRAM_BOT_TOKEN:
        logger.warning("No TELEGRAM_BOT_TOKEN set - shared bot will not start.")
        return None

    app = Application.builder().token(settings.TELEGRAM_BOT_TOKEN).build()
    app.add_handler(CommandHandler("start", start_command))
    app.add_handler(CommandHandler("status", status_command))
    app.add_handler(CommandHandler("unpair", unpair_command))
    return app
