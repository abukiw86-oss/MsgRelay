"""SMS relay endpoint: app -> server -> Telegram (zero-storage)."""

from datetime import datetime

from fastapi import APIRouter, Depends, HTTPException
from sqlalchemy.orm import Session

from ..database import get_db
from ..models import Device
from ..schemas import ForwardMessageRequest, ForwardMessageResponse
from ..telegram_bot import send_sms_to_telegram
from .pair import get_current_device

router = APIRouter(prefix="/api/v1", tags=["Forwarding"])


@router.post("/forward", response_model=ForwardMessageResponse)
async def forward_sms(
    req: ForwardMessageRequest,
    device: Device = Depends(get_current_device),
    db: Session = Depends(get_db),
):
    if not device.user:
        raise HTTPException(status_code=404, detail="User not found for this device.")

    device.last_seen_at = datetime.utcnow()
    db.commit()

    # Body is forwarded straight to Telegram and never written to the DB.
    try:
        msg_id = await send_sms_to_telegram(
            chat_id=device.user.telegram_chat_id,
            sender=req.sender,
            body=req.body,
            received_at=req.received_at,
            sim_slot=req.sim_slot,
        )
    except ValueError as exc:
        raise HTTPException(status_code=503, detail=str(exc))
    except Exception as exc:
        # Transient Telegram/network failure -> app retries with backoff.
        raise HTTPException(status_code=502, detail=f"Telegram delivery failed: {exc}")

    if msg_id is None:
        raise HTTPException(status_code=502, detail="Telegram rejected the message.")

    return ForwardMessageResponse(
        status="delivered",
        message="SMS forwarded to Telegram.",
        telegram_message_id=msg_id,
    )
