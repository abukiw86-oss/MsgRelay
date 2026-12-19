# 📱 Message on Telegram — SMS to Telegram Relay

<p align="center">
  <img src="screenshots/image%20copy%204.png" alt="Message on Telegram — Offline-First SMS Relay" width="280" />
</p>

<p align="center">
  <b>A privacy-focused, zero-storage Android app that forwards your incoming SMS &amp; OTPs to Telegram in real time.</b><br/>
  Your messages. Your privacy. Your control.
</p>

<p align="center">
  <a href="https://github.com/abukiw86-oss/MsgRelay/releases/latest"><img src="https://img.shields.io/github/v/release/abukiw86-oss/MsgRelay?style=flat-square&color=6750A4&label=release" alt="Latest release" /></a>
  <a href="https://github.com/abukiw86-oss/MsgRelay/stargazers"><img src="https://img.shields.io/github/stars/abukiw86-oss/MsgRelay?style=flat-square&color=EADDFF&label=stars" alt="Stars" /></a>
  <a href="https://github.com/abukiw86-oss/MsgRelay/issues"><img src="https://img.shields.io/github/issues/abukiw86-oss/MsgRelay?style=flat-square&color=6750A4&label=issues" alt="Issues" /></a>
  <a href="https://github.com/abukiw86-oss/MsgRelay/network/members"><img src="https://img.shields.io/badge/open%20to%20collaboration-6750A4?style=flat-square" alt="Open to collaboration" /></a>
</p>

---

## ✨ What is Message on Telegram?

Message on Telegram (**MsgRelay**) watches your phone's inbox and pushes every incoming SMS — verification codes, bank alerts, 2FA OTPs, ordinary texts — straight into a private Telegram chat the moment they arrive. No email forwarding, no cloud storage, no third-party data broker: the only two parties in the loop are **your phone** and **Telegram**.

Built for two very different people:

- **Everyone else** → the *shared bot* flow. Open one Telegram bot, send `/start`, paste a 6-digit code. Done in ~30 seconds. No BotFather, no tokens, no server to think about.
- **Privacy purists** → the *own bot* flow. Bring a bot you created yourself; the phone talks **directly** to `api.telegram.org` with no server anywhere in the path.

Both flows share the same zero-loss queue, the same atomic delivery pipeline, and the same dashboard.

---

## 📸 Screenshots

| | | |
|:---:|:---:|:---:|
| <img src="screenshots/image%20copy%204.png" width="210" alt="Splash screen"/> | <img src="screenshots/image%20copy.png" width="210" alt="Connect your phone"/> | <img src="screenshots/image.png" width="210" alt="Link your bot"/> |
| *Offline-first splash* | *Choose how to connect* | *Bring-your-own-bot pairing* |
| <img src="screenshots/image%20copy%205.png" width="210" alt="Bot introduction"/> | <img src="screenshots/image%20copy%203.png" width="210" alt="Pairing in Telegram"/> | <img src="screenshots/image%20copy%202.png" width="210" alt="Live SMS relay"/> |
| *Meet the shared bot* | *6-digit pairing in chat* | *Live SMS &amp; OTP relay* |
| <img src="screenshots/image%20copy%208.png" width="210" alt="Dashboard"/> | <img src="screenshots/image%20copy%206.png" width="210" alt="Dashboard actions"/> | <img src="screenshots/image%20copy%207.png" width="210" alt="Splash loading"/> |
| *Dashboard &amp; message log* | *Pause · clear · unpair* | *Real-time link status* |

---

## 🌟 Features in Detail

### 1. 🤝 Dual-Mode Pairing — one app, two paths

The app opens on a single chooser that picks your path. Nothing else changes downstream: permissions, queue, dashboard, and relay logic are identical in both modes.

<p align="center">
  <img src="screenshots/image%20copy.png" alt="Connect your phone — choose how to connect" width="300" />
</p>

| | **Connect with our bot** *(recommended)* | **Use my own bot** *(advanced)* |
|---|---|---|
| Pairing | Open our bot → `/start` → paste the 6-digit code | @BotFather → `/newbot` → paste token → `/start <code>` |
| Server needed | Yes — the small validation server in [`server/`](server/) | **No — fully serverless** |
| Messages travel | Device → our server → Telegram | Device → Telegram, direct TLS |
| Who sees content | No one: the server is a **zero-storage** relay (bodies are never written to disk) | Only Telegram — the only external party |
| Best for | Non-technical users, zero setup | Privacy purists, self-hosters, no-trust users |

Both modes share the same zero-loss local queue, the same atomic row-claims, and the same sync engine. See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the full design.

### 2. 🌐 Shared Bot Flow — pair in ~30 seconds

The primary path. The community bot does the introduction, issues your code, and confirms the pairing — all inside Telegram, where you already are.

<p align="center">
  <img src="screenshots/image%20copy%205.png" alt="Bot introduction — what can this bot do" width="300" />
</p>

1. Launch the app → **Connect with our bot** → tap **Open @…** (the app fetches the bot's real username live from the server).
2. In Telegram, send `/start`. The bot greets you, explains what it does, and replies with a **fresh 6-digit code** valid for 15 minutes:

   <p align="center">
     <img src="screenshots/image%20copy%203.png" alt="Pairing: /start, 6-digit code, device connected, /status" width="300" />
   </p>

3. The bot confirms **🎉 Device connected!** with your device model and the exact UTC timestamp — then starts relaying.
4. Paste the code back into the app and tap **Connect**. Allow SMS permissions and unrestricted background sync, and you're live.

> The validation server is already deployed for the public bot. If you self-host, set the URL under **Server settings** on the shared step (or change `DEFAULT_SERVER_URL` in `PreferencesManager.kt`) — see [`server/README.md`](server/README.md).

### 3. 🤖 Own Bot Flow — fully serverless, advanced

Keep every byte between your phone and Telegram. The app validates your token live with `getMe`, shows a 6-digit code, and long-polls your bot **on-device** until you confirm with `/start <code>`.

<p align="center">
  <img src="screenshots/image.png" alt="Link your bot — paste your bot token" width="300" />
</p>

1. Chat with **@BotFather** → `/newbot` → copy the token (`123456789:AAH...`).
2. In the app choose **Use my own bot** and paste the token → **Validate & Continue** (checked live via `getMe`; the token is sealed with AES-256-GCM in the Android Keystore the moment you continue).
3. The app shows a 6-digit code and starts polling your bot.
4. Tap **Open Bot in Telegram** and send `/start <your-code>`.
5. The bot replies *"Device linked successfully!"* — done. No server exists anywhere in this path.

### 4. 📊 Dashboard — every message, accounted for

The home screen is a live mission-control panel for your relay: connection state at a glance, honest delivery counts, and a searchable log of everything that came in.

<p align="center">
  <img src="screenshots/image%20copy%208.png" alt="MsgRelay dashboard — relayed stats, search, tabs" width="300" />
</p>

- **Status header** — a green dot plus *Active & Forwarding* tells you the sync engine is running, with a manual refresh and overflow menu.
- **Connection card** — the linked Telegram account (`@username`) and paired device model, with an **Active** pill.
- **Relayed / Unrelayed counters** — real numbers from the SQLite queue. Green for delivered, amber-clock for anything still pending.
- **Search** — filter the log by sender number or message content, instantly.
- **Tabs** — *All · Relayed · Unrelayed* with live counts, so a failed delivery is never silently hidden.
- **Message rows** — sender, SIM slot badge (SIM 1 / SIM 2), body preview, timestamp, and a colored status chip.

The overflow menu keeps the dangerous controls one tap away but out of reach of accidental taps:

<p align="center">
  <img src="screenshots/image%20copy%206.png" alt="Dashboard menu — pause forwarding, clear history, unpair" width="300" />
</p>

- **⏸ Pause Forwarding** — keep your device paired but stop relaying (e.g. while your phone is being repaired).
- **🗑 Clear Delivered History** — wipe the local log; the queue itself is untouched.
- **🚫 Unpair Device** — revoke the device token and stop everything, from either side (the same `/unpair` works in Telegram).

### 5. 📨 Live SMS & OTP Relay — sub-second delivery

The moment an SMS lands, it's in your Telegram chat. No forwarding rules, no keyword filters — just the message, exactly as it arrived.

<p align="center">
  <img src="screenshots/image%20copy%202.png" alt="Live relay — SMS arrives in Telegram with sender, SIM and time" width="300" />
</p>

Each forwarded message carries a structured header — **New SMS Received · SIM 1 · From: +251… · Time: …UTC** — followed by the body, so bank alerts and OTPs are readable at a glance even weeks later.

- **Dual SIM detection** — every message is tagged SIM 1 / SIM 2 on arrival and shown in both Telegram and the dashboard.
- **Smart OTP extraction** — verification codes are extracted on-device (own-bot mode) or server-side (shared mode) and surfaced as a distinct tap-to-copy block, with automatic Markdown → plain-text fallback.
- **Zero-loss offline queue** — messages that arrive with no network are buffered in SQLite as `PENDING` and are *never* dropped:
  - atomic row claims (`PENDING → SENDING`) make duplicate sends impossible across concurrent sync paths;
  - `SyncForegroundService` retries every **15 s** until the queue is empty, then stops itself;
  - `NetworkCallback` flushes the queue **< 1 s** after Wi-Fi/mobile data returns;
  - an exact alarm (`setExactAndAllowWhileIdle()`, graceful inexact fallback on Android 14+) wakes the app from Deep Doze;
  - expedited WorkManager + a 15-minute periodic safety net + a boot receiver cover the rest;
  - one-tap battery-saver exemption prompt survives aggressive OEM killers (Samsung, Xiaomi, Huawei, OnePlus).
- **Delivery honesty** — real HTTP codes are classified for real: auth failures mark messages `FAILED` (visible, manually retryable); network and rate problems keep them `PENDING` for retry.

### 6. ⌨️ Commands in Telegram

Control the relay from the chat you're already in — identical verbs in both modes, answered by the server (shared) or by the on-device long-poller (own bot):

| Command | Shared bot | Own bot |
|---|---|---|
| `/start` | issues a fresh 6-digit pairing code | – |
| `/start <code>` | – | pairs the phone with this chat |
| `/status` | lists paired devices + last seen | queued / delivered / failed counts + state |
| `/unpair` | deactivates every paired device | unlinks the phone (stops forwarding) |

### 7. 🔒 Secrets Sealed On-Device

- The server-issued **device token** (shared mode) or your **bot token + chat id** (own-bot mode) are encrypted with AES-256-GCM behind a key inside the Android Keystore.
- They never appear in plaintext, never leave the device, and are never compiled into the APK.
- The shared bot's own token lives only in the server's gitignored `.env` — never in source, never in history.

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

### Build the APK

```bash
./gradlew assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

Or grab the signed release from the **[latest GitHub Release](https://github.com/abukiw86-oss/MsgRelay/releases/latest)**.

### First launch

<p align="center">
  <img src="screenshots/image%20copy%207.png" alt="Splash — real-time Telegram link" width="240" />
</p>

1. The splash screen confirms the real-time Telegram link is coming up.
2. Pick **Connect with our bot** (see Feature 2 above) or **Use my own bot** (Feature 3).
3. Grant SMS permission and allow unrestricted background sync when prompted.

### Release signing (secrets stay out of git)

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

website/                         # Node.js landing page (download · star · report issues)
screenshots/                     # Store listing & README imagery

backendcodes_backup/             # Archived v1 server (git-ignored, reference only)
```

---

## 🤝 Contributing & Collaboration

**This project is open for collaboration.** Whether you spotted a bug, have a feature idea, or want to improve the docs:

1. **Report issues** on the [GitHub Issues board](https://github.com/abukiw86-oss/MsgRelay/issues) — include your device model, Android version, and relay mode (shared/own bot) and I'll get on it.
2. **Star the repo** ⭐ if MsgRelay saves you from missed OTPs — it costs nothing and helps others find it.
3. **Open a pull request** — fork, branch, describe the change, and let's ship it together.

Every contribution — from a typo fix to a new feature — is welcome and reviewed with care.

---

## 📄 License & Contact

No license file has been chosen yet — if you'd like to use MsgRelay in your own project or contribute under a specific license, [open an issue](https://github.com/abukiw86-oss/MsgRelay/issues) and we'll sort it out. Questions? Replies are usually same-day.

---

## 👨‍💻 Developed By
Abubeker.