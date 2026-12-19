"""Server configuration loaded from environment / .env (never hardcoded)."""

import os
from pathlib import Path

from dotenv import load_dotenv

SERVER_DIR = Path(__file__).resolve().parent.parent
ENV_FILE = SERVER_DIR / ".env"

if ENV_FILE.exists():
    load_dotenv(ENV_FILE)


class Settings:
    def __init__(self) -> None:
        self.TELEGRAM_BOT_TOKEN: str = os.getenv("TELEGRAM_BOT_TOKEN", "").strip()
        self.PUBLIC_BASE_URL: str = os.getenv("PUBLIC_BASE_URL", "").rstrip("/")
        self.DATABASE_URL: str = os.getenv(
            "DATABASE_URL", f"sqlite:///{SERVER_DIR / 'data.db'}"
        )
        self.HOST: str = os.getenv("HOST", "127.0.0.1")
        self.PORT: int = int(os.getenv("PORT", "8000"))
        self.PAIRING_CODE_EXPIRY_MINUTES: int = int(
            os.getenv("PAIRING_CODE_EXPIRY_MINUTES", "15")
        )

    @property
    def bot_configured(self) -> bool:
        return bool(self.TELEGRAM_BOT_TOKEN)


settings = Settings()
