# MsgRelay Shared-Bot Server

A small FastAPI service that powers the app's **primary pairing flow**:

```
User opens shared bot  →  /start  →  gets 6-digit code
        → pastes code into app  →  POST /api/v1/pair  →  device_token issued
        → app POSTs SMS to /api/v1/forward  →  server sends to the user's chat
```

The server is **zero-storage**: SMS bodies are relayed to Telegram and never
written to the database. It only stores users, pairing codes, and device
tokens.

> The app's other mode ("use my own bot token") is fully serverless and does
> **not** need this server — see `ARCHITECTURE.md`.

## Endpoints

| Method | Path | Auth | Purpose |
|---|---|---|---|
| GET | `/api/v1/health` | – | liveness + bot configured flag |
| GET | `/api/v1/config` | – | shared bot `@username` for the pairing UI |
| POST | `/api/v1/pair` | – | exchange pairing code → `device_token` (rate-limited) |
| POST | `/api/v1/forward` | `Bearer <device_token>` | relay one SMS to Telegram |
| GET | `/api/v1/device/status` | `Bearer <device_token>` | device info |
| POST | `/api/v1/device/unpair` | `Bearer <device_token>` | deactivate this device |
| POST | `/api/v1/telegram-webhook` | Telegram secret | bot updates (webhook mode) |

## Local development

```bash
cd server
python3 -m venv venv && source venv/bin/activate
pip install -r requirements.txt
cp .env.example .env         # fill in TELEGRAM_BOT_TOKEN
python -m app.main           # http://127.0.0.1:8000
```

With `PUBLIC_BASE_URL` left empty the bot starts in **long-polling** mode, so
`/start` works immediately without exposing a webhook.

## Deploying on Alwaysdata (same as v1)

1. Create a Python app; upload this `server/` directory.
2. `pip install -r requirements.txt` into a virtualenv.
3. Create `.env` from `.env.example` with your shared bot token and your
   Alwaysdata URL in `PUBLIC_BASE_URL`.
4. Run via **uWSGI** (module `app.main:app`) or `uvicorn app.main:app`.
5. Register the webhook once (since `PUBLIC_BASE_URL` is set, polling stays off):

```bash
curl "https://api.telegram.org/bot<TOKEN>/setWebhook" \
  -d "url=https://<your-domain>/api/v1/telegram-webhook"
```

6. Point the app at it: in the app's pairing screen set the server URL to
   `https://<your-domain>`.

## Security notes

- The shared bot token exists **only** in `.env` (gitignored).
- Pairing codes: 6 digits, 15-minute TTL, one live code per chat, single-use,
  and a **per-IP rate limit of 20 requests/minute** on `/pair`.
- Device tokens are 64-char `secrets.token_hex(32)`.
- `/pair` and `/forward` never persist message content.

> Why the rate limit is the brute-force defence: a wrong guess never matches a
> record, so there is nothing to count server-side against that code. The
> 6-digit space (10^6) is instead bounded by the 15-minute TTL, single-use
> codes, and the per-IP limit — 20 guesses/minute means a single IP cannot
> make a dent before expiry.
