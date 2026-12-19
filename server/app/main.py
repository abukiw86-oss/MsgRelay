"""FastAPI entry point for the MsgRelay shared-bot server.

Runs two things in one process:
  * REST API  - /api/v1/pair, /api/v1/forward, /api/v1/config, /api/v1/health
  * the shared Telegram bot, fed either by webhook (Alwaysdata / uWSGI) or
    long-polling (local development).
"""

import logging
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from telegram import Update

from .config import settings
from .database import Base, engine
from .routers import forward, pair
from .telegram_bot import create_bot_app, refresh_bot_identity

logging.basicConfig(
    level=logging.INFO, format="%(asctime)s - %(name)s - %(levelname)s - %(message)s"
)
logger = logging.getLogger("msgrelay")

try:
    Base.metadata.create_all(bind=engine)
    logger.info("Database tables verified.")
except Exception as exc:
    logger.error("Database initialization failed: %s", exc)

bot_application = None


async def get_or_create_bot_app():
    global bot_application
    if bot_application is None:
        bot_application = create_bot_app()
        if bot_application:
            await bot_application.initialize()
            await bot_application.start()
    return bot_application


@asynccontextmanager
async def lifespan(app: FastAPI):
    bot_app = await get_or_create_bot_app()
    if bot_app:
        # Cache bot username for /api/v1/config.
        await refresh_bot_identity(bot_app.bot)

        # Long-polling for local/dev; on Alwaysdata a webhook is registered
        # instead and polling must stay off (Telegram allows only one).
        if settings.PUBLIC_BASE_URL == "":
            try:
                await bot_app.updater.start_polling(allowed_updates=["message"])
                logger.info("Telegram bot polling started (no PUBLIC_BASE_URL set).")
            except Exception as exc:
                logger.warning("Polling not started: %s", exc)

    yield

    global bot_application
    if bot_application:
        try:
            if bot_application.updater and bot_application.updater.running:
                await bot_application.updater.stop()
            await bot_application.stop()
            await bot_application.shutdown()
            logger.info("Telegram bot stopped cleanly.")
        except Exception as exc:
            logger.warning("Error during bot shutdown: %s", exc)


app = FastAPI(
    title="MsgRelay Shared Bot API",
    version="2.0.0",
    description="Pairing + zero-storage SMS relay for the shared MsgRelay bot.",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

app.include_router(pair.router)
app.include_router(forward.router)


@app.get("/")
def root():
    return {"service": "MsgRelay Shared Bot", "status": "online", "docs": "/docs"}


@app.get("/api/v1/health")
def health():
    return {
        "status": "healthy",
        "bot_configured": settings.bot_configured,
        "database": "connected",
    }


@app.get("/api/v1/config")
async def config():
    """Lets the app show the shared bot's real @username during pairing."""
    bot_app = await get_or_create_bot_app()
    identity = await refresh_bot_identity(bot_app.bot) if bot_app else {}
    username = identity.get("username")
    return {
        "bot_username": username,
        "bot_url": f"https://t.me/{username}" if username else None,
        "pairing_code_expiry_minutes": settings.PAIRING_CODE_EXPIRY_MINUTES,
    }


@app.post("/api/v1/telegram-webhook")
async def telegram_webhook(request: Request):
    """Stateless webhook handler (works under uWSGI on Alwaysdata)."""
    bot_app = await get_or_create_bot_app()
    if not bot_app:
        return {"status": "error", "message": "Bot not configured"}

    try:
        data = await request.json()
        update = Update.de_json(data, bot_app.bot)
        await bot_app.process_update(update)
        return {"status": "ok"}
    except Exception as exc:
        logger.error("Webhook processing failed: %s", exc, exc_info=True)
        return {"status": "error", "message": str(exc)}


if __name__ == "__main__":
    import uvicorn

    uvicorn.run("app.main:app", host=settings.HOST, port=settings.PORT, reload=True)
