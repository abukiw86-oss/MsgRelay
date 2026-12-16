# Message on Telegram (SMS to Telegram Relay)

A **privacy-focused, zero-storage, fully serverless** Android application that automatically and reliably forwards incoming phone messages (SMS/OTPs) directly to your private Telegram chat in real time.

**There is no backend server.** The app talks straight to the Telegram Bot API over HTTPS using *your own* bot token. Message bodies never touch any third-party infrastructure — the only external party in the entire pipeline is Telegram itself.

---

## 🌟 Key Features

- **100% Serverless Architecture:** No server, no database, no hosting, no webhook. The phone is the relay. See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the full design.
- **Zero-Storage Privacy:** SMS content is delivered from device → `api.telegram.org` directly. Nothing is stored anywhere except your own phone's encrypted queue.
- **Bring-Your-Own-Bot Pairing (6-digit code):** Create your own bot in 4 taps via `@BotFather`, paste the token into the app (validated live against Telegram), then confirm the link by sending `/start <code>` to your bot. The phone binds itself — no server vouches for you.
- **Secrets Sealed On-Device:** Your bot token and chat id are encrypted with an AES-256-GCM key inside the Android Keystore. They never appear in plaintext, never leave the device, and are never compiled into the APK.
- **Real-Time Sub-30s Offline Sync (One-Click, Always-On):**
  - **Zero-Loss Local Queue:** Offline messages are buffered in SQLite with status `PENDING` and are **never dropped or abandoned**.
  - **Row Claims = No Duplicate Sends:** Every message is atomically claimed (`PENDING → SENDING`) before delivery, so concurrent sync paths can never send the same SMS twice.
  - **Sub-30s Active Retry Loop:** `SyncForegroundService` retries every **15 seconds** until the queue is empty, then stops itself.
  - **Sub-Second Network Recovery:** `NetworkCallback` flushes the queue **< 1 second** after WiFi/mobile data returns.
  - **Exact Alarm Backup:** `setExactAndAllowWhileIdle()` (with graceful inexact fallback on Android 14+) guarantees wake-ups from Deep Doze.
  - **Expedited WorkManager + 15-minute periodic safety net** plus a boot receiver.
  - **Battery Saver Exemption:** One-tap prompt to survive aggressive OEM killers (Samsung, Xiaomi, Huawei, OnePlus).
- **On-Device Bot Commands:** The phone long-polls its own bot, so `/status` and `/unpair` work with no server. Pairing attempts are rate-limited on-device (max 10 wrong codes per session) so the 6-digit code cannot be brute-forced.
- **Dual SIM Slot Detection:** Incoming SMS are tagged SIM 1 / SIM 2 and shown accordingly in Telegram and the dashboard.
- **Smart OTP Extraction:** Verification codes are extracted on-device and presented as a distinct tap-to-copy block in Telegram (with automatic Markdown → plain-text fallback).
- **Delivery Honesty:** Telegram HTTP codes are classified for real — auth failures mark messages `FAILED` (visible, manually retryable), network/rate problems keep them `PENDING`.

---

## 🏗️ Architecture

```
[Phone receives SMS (online or offline)]
              │
              ▼
       [SmsReceiver] ──► SQLite queue (PENDING)   ← zero-loss guarantee
              │
              ▼  atomic claim (PENDING → SENDING)
   [MessageDispatcher]  ← single delivery pipeline
              │                (receiver + worker + service share it)
              ▼
   HTTPS POST sendMessage ──────────────► api.telegram.org ──► your chat
              ▲
              │  HTTPS long-poll getUpdates (on-device CommandPoller)
   [/start <code> · /status · /unpair]

No server. No database. No webhook. No central user data.
```

Full details, module map, state machines, and the threat model: **[`ARCHITECTURE.md`](ARCHITECTURE.md)**.

---

## 🚀 Setup & Usage

### 1. Create your own Telegram bot (once)
1. Open Telegram and chat with **@BotFather**.
2. Send `/newbot`, pick a name and username.
3. Copy the **token** it gives you (looks like `123456789:AAH...`).

### 2. Pair the app
1. Build and install the APK (below), launch the app.
2. Paste your bot token → **Validate & Continue** (checked live via `getMe`).
3. The app shows a 6-digit code and starts polling your bot.
4. Tap **Open Bot in Telegram** and send `/start <your-code>`.
5. The bot confirms: *"Device linked successfully!"* — allow SMS permissions and unrestricted background sync. Done!

### 3. Build the APK
```bash
./gradlew assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

### Commands in Telegram
| Command | Effect |
|---|---|
| `/start <code>` | Pair the phone with this chat (code shown in app) |
| `/status` | Queued / delivered / failed counts + forwarding state |
| `/unpair` | Unlink the phone from this chat (stops forwarding) |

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

| Risk | Mitigation |
|---|---|
| Server breach / central DB | **There is none** — no server exists |
| Bot token theft | Per-user token, AES-256-GCM + Android Keystore, never in the APK |
| Pairing code brute force | 15-min TTL + on-device limit of 10 attempts per session |
| Forged webhook | No webhook exists |
| Duplicate messages | Atomic SQLite row claims |
| SMS transiting third parties | Device → Telegram, direct TLS |

---

## 📁 Project Structure

```
app/src/main/java/com/abuki/msgrelay/
├── MainActivity.kt              # Splash → Pairing → Dashboard navigation
├── SmsRelayApp.kt               # Process start: crash recovery + engine boot
├── core/
│   ├── security/Vault.kt        # Keystore-sealed token + chat id
│   ├── telegram/                # Direct Bot API client + message formatting
│   ├── commands/CommandPoller.kt# On-device /start · /status · /unpair
│   ├── relay/MessageDispatcher.kt # Single claim-then-deliver pipeline
│   ├── database/LocalDatabase.kt  # Zero-loss queue + atomic claims
│   └── preferences/…            # Non-secret settings (never tokens)
├── worker/                      # SyncWorker · SyncForegroundService · CommandPollWorker
├── receiver/                    # SMS · Boot · Network · Alarm receivers
└── presentation/ui/             # Splash · Pairing · Dashboard (Compose)
```

> **Legacy backend:** The pre-v2 server (FastAPI + MySQL + webhook) was removed from the architecture and lives untracked in `backendcodes_backup/` (git-ignored) for reference only.
