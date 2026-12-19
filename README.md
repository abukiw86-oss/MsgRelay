# Message on Telegram (SMS to Telegram Relay)

A **privacy-focused, zero-storage** Android application that automatically and reliably forwards incoming phone messages (SMS/OTPs) directly to your Telegram chat in real time.

It ships in **two connection modes**, so there is a path for everyone:

| | **Shared bot** *(recommended)* | **My own bot** *(advanced)* |
|---|---|---|
| Pairing | Open our bot → `/start` → paste the 6-digit code | Create a bot with @BotFather → paste token → `/start <code>` |
| Server needed | Yes — the small validation server in [`server/`](server/) | **No — fully serverless** |
| Messages travel | Device → our server → Telegram | Device → Telegram, direct TLS |
| Who sees content | No one: the server is a **zero-storage** relay (bodies are never written to disk) | Only Telegram — the only external party |
| Best for | Non-technical users, zero setup | Privacy purists, self-hosters, no-trust users |

Both modes share the same zero-loss local queue, the same atomic row-claims, and the same sync engine. See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the full design.

---

## 🌟 Key Features

- **Dual-Mode Pairing:** A primary "connect with our bot" flow (no BotFather, no token — just a 6-digit code) and the original serverless "bring-your-own-bot" flow kept as an advanced feature.
- **Zero-Storage Privacy:** In shared mode the server relays SMS straight to Telegram and never persists a body; in own-bot mode the device talks directly to `api.telegram.org`. Nothing is stored anywhere except your own phone's encrypted queue.
- **Secrets Sealed On-Device:** The server-issued device token (shared mode) or your bot token + chat id (own-bot mode) are encrypted with an AES-256-GCM key inside the Android Keystore. They never appear in plaintext, never leave the device, and are never compiled into the APK.
- **Real-Time Sub-30s Offline Sync (One-Click, Always-On):**
  - **Zero-Loss Local Queue:** Offline messages are buffered in SQLite with status `PENDING` and are **never dropped or abandoned**.
  - **Row Claims = No Duplicate Sends:** Every message is atomically claimed (`PENDING → SENDING`) before delivery, so concurrent sync paths can never send the same SMS twice.
  - **Sub-30s Active Retry Loop:** `SyncForegroundService` retries every **15 seconds** until the queue is empty, then stops itself.
  - **Sub-Second Network Recovery:** `NetworkCallback` flushes the queue **< 1 second** after WiFi/mobile data returns.
  - **Exact Alarm Backup:** `setExactAndAllowWhileIdle()` (with graceful inexact fallback on Android 14+) guarantees wake-ups from Deep Doze.
  - **Expedited WorkManager + 15-minute periodic safety net** plus a boot receiver.
  - **Battery Saver Exemption:** One-tap prompt to survive aggressive OEM killers (Samsung, Xiaomi, Huawei, OnePlus).
- **Commands In Both Modes:** own-bot mode long-polls the bot on-device (`/status`, `/unpair`); shared-bot mode answers the same commands on the server.
- **Dual SIM Slot Detection:** Incoming SMS are tagged SIM 1 / SIM 2 and shown accordingly in Telegram and the dashboard.
- **Smart OTP Extraction:** Verification codes are extracted (on-device in own-bot mode, server-side in shared mode) and presented as a distinct tap-to-copy block in Telegram (with automatic Markdown → plain-text fallback).
- **Delivery Honesty:** Real HTTP codes are classified for real — auth failures mark messages `FAILED` (visible, manually retryable), network/rate problems keep them `PENDING`.

---

## 🏗️ Architecture

```
[Phone receives SMS (online or offline)]
              │
              ▼
       [SmsReceiver] ──► SQLite queue (PENDING)   ← zero-loss guarantee
              │
              ▼  atomic claim (PENDING → SENDING)
   [MessageDispatcher]  ← single delivery pipeline, branches on RelayMode
              │                (receiver + worker + service share it)
       ┌──────┴──────────────────────────┐
       ▼ SHARED_BOT                      ▼ OWN_BOT
  HTTPS POST /forward            HTTPS POST sendMessage
       │                                │
       ▼                                ▼
 [validation server]  ──► api.telegram.org ──► your chat
  (server/ · zero-storage)   ▲
       │                     │  HTTPS long-poll getUpdates
       │  bot /start → code   │  (own-bot mode only, on-device)
       ▼                     │
  shared bot in Telegram  [/start <code> · /status · /unpair]
```

Full details, module map, state machines, and the threat model: **[`ARCHITECTURE.md`](ARCHITECTURE.md)**.

---

## 🚀 Setup & Usage

### Option A — Connect with our bot *(recommended)*
1. Build and install the APK (below), launch the app.
2. Choose **"Connect with our bot"**.
3. Tap **Open @…** (the app fetches the bot's real username from the server) and send `/start`.
4. The bot replies with a **6-digit code** — copy it.
5. Paste the code into the app and tap **Connect**. Done — allow SMS permissions and unrestricted background sync.

> Requires the shared-bot server to be deployed — see [`server/README.md`](server/README.md). If you self-host, set the URL under **Server settings** on the shared step (or change `DEFAULT_SERVER_URL` in `PreferencesManager.kt`).

### Option B — Use your own bot *(serverless, advanced)*
1. Open Telegram and chat with **@BotFather** → send `/newbot` → copy the **token** (`123456789:AAH...`).
2. In the app choose **"Use my own bot"** and paste the token → **Validate & Continue** (checked live via `getMe`).
3. The app shows a 6-digit code and starts polling your bot.
4. Tap **Open Bot in Telegram** and send `/start <your-code>`.
5. The bot confirms: *"Device linked successfully!"* — done, no server anywhere in this path.

### Build the APK
```bash
./gradlew assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

### Commands in Telegram
| Command | Shared bot | Own bot |
|---|---|---|
| `/start` | issues a fresh 6-digit pairing code | – |
| `/start <code>` | – | pairs the phone with this chat |
| `/status` | lists paired devices + last seen | queued / delivered / failed counts + state |
| `/unpair` | deactivates every paired device | unlinks the phone (stops forwarding) |

---

## 🚀 Release & CI/CD

### Signing (secrets stay out of git)
Release credentials are **not** in `build.gradle.kts` — they are read from the environment (CI) or from gitignored `local.properties`:

```properties
# local.properties  (gitignored — never commit)
KEYSTORE_PASSWORD=<your-password>
KEY_ALIAS=releaseKey          # optional, this is the default
```

The signing key itself is `app/release.jks` (also gitignored). **Back both up somewhere safe — losing them means you can never ship an update with the same signature.**

```bash
# Signed release build: R8 code shrinking + resource shrinking + obfuscation
./gradlew assembleRelease
# output: app/build/outputs/apk/release/app-release.apk
```

### Tag-driven GitHub Releases
`.github/workflows/release.yml` runs on every pushed version tag:

```
git tag v2.0 && git push origin v2.0
        │
        ▼
  decode keystore from secret → verify tag == versionName
        → ./gradlew assembleRelease (R8) → apksigner verify
        → create GitHub Release "v2.0" with MsgRelay-v2.0.apk attached
```

Configure these repository secrets once (**Settings → Secrets and variables → Actions**):

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | `base64 -w0 app/release.jks` |
| `KEYSTORE_PASSWORD` | same password as in `local.properties` |

The workflow fails fast if the tag (e.g. `v2.1`) doesn't match `versionName` in `app/build.gradle.kts`, so releases can never ship with the wrong version label.

---

## 🔒 Security Model (short version)

| Risk | Shared-bot mode | Own-bot mode |
|---|---|---|
| Server breach / central DB | server holds only users, codes, device tokens — **never message bodies** (zero-storage) | **There is none** — no server exists |
| Bot token theft | one shared bot token lives only in the server's gitignored `.env` | per-user token, AES-256-GCM + Android Keystore, never in the APK |
| Pairing code brute force | 6-digit, 15-min TTL, single-use, per-IP rate limit (20/min) | 15-min TTL + on-device limit of 10 attempts per session |
| Forged webhook | webhook endpoint is public; bot commands are read-only text replies (no state change from unauthenticated input) | No webhook exists |
| Duplicate messages | Atomic SQLite row claims (both modes) | Atomic SQLite row claims |
| SMS transiting third parties | device → server → Telegram (TLS both hops, no storage) | Device → Telegram, direct TLS |

---

## 📁 Project Structure

```
app/src/main/java/com/abuki/msgrelay/
├── MainActivity.kt              # Splash → Pairing → Dashboard navigation
├── SmsRelayApp.kt               # Process start: crash recovery + engine boot
├── core/
│   ├── relay/RelayMode.kt       # SHARED_BOT | OWN_BOT (the mode switch)
│   ├── relay/MessageDispatcher.kt # Single claim-then-deliver pipeline (branches by mode)
│   ├── server/ServerApiClient.kt  # Validation-server client (shared mode only)
│   ├── security/Vault.kt        # Keystore-sealed device token or bot token + chat id
│   ├── telegram/                # Direct Bot API client + message formatting (own mode)
│   ├── commands/CommandPoller.kt# On-device /start · /status · /unpair (own mode)
│   ├── database/LocalDatabase.kt  # Zero-loss queue + atomic claims
│   └── preferences/…            # Non-secret settings incl. serverUrl (never tokens)
├── worker/                      # SyncWorker · SyncForegroundService · CommandPollWorker
├── receiver/                    # SMS · Boot · Network · Alarm receivers
└── presentation/ui/             # Splash · Pairing (mode chooser) · Dashboard (Compose)

server/                          # Shared-bot validation server (FastAPI, deployable to Alwaysdata)
├── app/main.py                  # webhook + REST entry point
├── app/telegram_bot.py          # /start → code · /status · · /unpair · SMS formatting
├── app/routers/pair.py          # /pair (rate-limited) · /device/* · 401 semantics
├── app/routers/forward.py       # /forward (zero-storage relay)
└── README.md                    # Alwaysdata deploy steps + security notes

backendcodes_backup/             # Archived v1 server (git-ignored, reference only)
```

> **Note:** the old v1 backend lives untracked in `backendcodes_backup/`. The current shared-bot server is a clean rebuild in `server/` and **is** tracked (only its `.env` and `data.db` are ignored).
