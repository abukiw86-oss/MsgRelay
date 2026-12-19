"""Pairing and device lifecycle endpoints."""

import secrets
import time
from collections import defaultdict, deque
from datetime import datetime

from fastapi import APIRouter, Depends, Header, HTTPException, Request
from typing import Optional
from sqlalchemy.orm import Session

from ..config import settings
from ..database import get_db
from ..models import Device, PairingCode, TelegramUser
from ..schemas import (
    DeviceStatusResponse,
    PairRequest,
    PairResponse,
    TelegramUserInfo,
)

router = APIRouter(prefix="/api/v1", tags=["Pairing"])

# ---------------------------------------------------------------------------
# Crude per-IP rate limit for /pair (defends the 6-digit code space).
# ---------------------------------------------------------------------------

_request_log: dict[str, deque] = defaultdict(deque)
PAIR_RATE_LIMIT = 20          # requests
PAIR_RATE_WINDOW = 60.0       # seconds


def _rate_limited(request: Request) -> bool:
    client_ip = request.client.host if request.client else "unknown"
    now = time.monotonic()
    log = _request_log[client_ip]
    while log and now - log[0] > PAIR_RATE_WINDOW:
        log.popleft()
    if len(log) >= PAIR_RATE_LIMIT:
        return True
    log.append(now)
    return False


def get_current_device(
    authorization: Optional[str] = Header(
        None, description="Bearer <device_token>", alias="Authorization"
    ),
    db: Session = Depends(get_db),
) -> Device:
    # Always 401 (never 422): the app treats 401 as "pairing is dead" and
    # sweeps the queue, while other 4xx would keep retrying pointlessly.
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(
            status_code=401,
            detail="Invalid authorization header. Use 'Bearer <token>'.",
        )
    token = authorization[len("Bearer ") :].strip()
    device = (
        db.query(Device)
        .filter(Device.device_token == token, Device.is_active == True)  # noqa: E712
        .first()
    )
    if not device:
        raise HTTPException(status_code=401, detail="Device not found or deactivated.")
    return device


@router.post("/pair", response_model=PairResponse)
async def pair_device(req: PairRequest, request: Request, db: Session = Depends(get_db)):
    if _rate_limited(request):
        raise HTTPException(status_code=429, detail="Too many attempts. Try again later.")

    clean_code = req.pairing_code.replace("-", "").strip()

    pairing = (
        db.query(PairingCode)
        .filter(PairingCode.code == clean_code, PairingCode.is_used == False)  # noqa: E712
        .first()
    )
    if not pairing:
        raise HTTPException(
            status_code=400, detail="Invalid or already used pairing code."
        )

    if datetime.utcnow() > pairing.expires_at:
        pairing.is_used = True
        db.commit()
        raise HTTPException(
            status_code=400,
            detail="Pairing code has expired. Send /start in the bot for a new one.",
        )

    user = pairing.user
    if not user:
        raise HTTPException(status_code=404, detail="Telegram user not found.")

    token = secrets.token_hex(32)
    device = Device(
        user_id=user.id,
        device_token=token,
        device_name=(req.device_name or "Android Phone")[:255],
        is_active=True,
        last_seen_at=datetime.utcnow(),
    )
    db.add(device)
    pairing.is_used = True
    db.commit()

    # Best-effort confirmation in the chat (the token is already issued).
    try:
        import httpx

        if settings.TELEGRAM_BOT_TOKEN:
            async with httpx.AsyncClient(timeout=5.0) as client:
                await client.post(
                    f"https://api.telegram.org/bot{settings.TELEGRAM_BOT_TOKEN}/sendMessage",
                    json={
                        "chat_id": user.telegram_chat_id,
                        "text": (
                            "🎉 *Device connected!*\n\n"
                            f"📱 *Device:* `{device.device_name}`\n"
                            f"⏰ *At:* {datetime.utcnow().strftime('%Y-%m-%d %H:%M UTC')}\n\n"
                            "Incoming SMS will now be forwarded here.\n"
                            "Commands: /status · /unpair"
                        ),
                        "parse_mode": "Markdown",
                    },
                )
    except Exception:
        pass

    return PairResponse(
        status="success",
        device_token=token,
        user=TelegramUserInfo(
            first_name=user.first_name, username=user.telegram_username
        ),
    )


@router.get("/device/status", response_model=DeviceStatusResponse)
async def get_device_status(device: Device = Depends(get_current_device)):
    return DeviceStatusResponse(
        device_name=device.device_name,
        is_active=device.is_active,
        user=TelegramUserInfo(
            first_name=device.user.first_name if device.user else None,
            username=device.user.telegram_username if device.user else None,
        ),
    )


@router.post("/device/unpair")
async def unpair_device(
    device: Device = Depends(get_current_device), db: Session = Depends(get_db)
):
    """Called by the app when the user unpairs locally."""
    device.is_active = False
    db.commit()
    return {"status": "unpaired"}
