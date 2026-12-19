# Architecture — Message on Telegram (v2, Dual-Mode)

This document describes the complete architecture of the SMS → Telegram relay: design principles, components, data flows, state machines, concurrency model, pairing protocols, security model, and failure handling.

The system runs in one of two modes, selected once at pairing time and stored as `RelayMode` in the `Vault`:

| | `SHARED_BOT` *(primary)* | `OWN_BOT` *(alternate)* |
|---|---|---|
| Pairing | open community bot → `/start` → 6-digit code → pasted into app → `POST /pair` | @BotFather token → `getMe` → local code → `/start <code>` → long-poll |
| Transport | device → validation server (`server/`) → Telegram | device → `api.telegram.org`, direct TLS |
| Bot commands | answered by the server | answered on-device by `CommandPoller` |
| Server needed | yes (Alwaysdata deployment) | none — fully serverless |
| Secrets held | server-issued `device_token` | user's `bot_token` + `chat_id` |

Everything below the mode switch — the zero-loss queue, atomic claims, sync engine, state machine, dashboard — is **shared by both modes**.

---

## 1. Design Principles

1. **Two transports, one pipeline.** The mode decides only *where a message goes* (`MessageDispatcher` branches on `RelayMode`); queueing, claiming, retry classification, and recovery are identical for both.
2. **Zero-loss over everything.** Every SMS is written to durable local storage *before* any delivery attempt. A message only leaves `PENDING` when the destination has accepted it (or when credentials are provably dead).
3. **Single delivery pipeline.** All dispatch paths share one code path (`MessageDispatcher`) with one classification of outcomes — no divergent behavior between receiver, worker, and service.
4. **Claim-before-send.** Rows are atomically claimed (`PENDING → SENDING`) before transmission, making concurrent dispatch paths mutually exclusive per message. This eliminates duplicate Telegram messages by construction.
5. **Secrets never leave the device.** Whichever mode is active, its credential (server-issued `device_token`, or the user's `bot_token` + `chat_id`) is sealed with hardware-backed encryption and never compiled into the APK or written in plaintext.
6. **Zero-storage in shared mode.** The validation server relays message bodies to Telegram and never persists them; it stores only users, pairing codes, and device tokens. In own-bot mode no server exists at all, so the same property holds trivially.
7. **Honest failure classification.** Real HTTP semantics drive the queue state machine: auth failures (Telegram 401/403/404 **or** server 401) are terminal (`FAILED`), connectivity/rate problems are transient (`PENDING`), message-specific rejections are isolated (queue keeps moving).

---

## 2. High-Level View

```
┌────────────────────────────────── YOUR PHONE ──────────────────────────────────┐
│                                                                               │
│  INBOUND (SMS)                     STATE                                      │
│  ─────────────                     ─────                                      │
│  SmsReceiver ──insert──► SQLite queue (PENDING)                               │
│                              │                                                │
│                              │ claim (atomic UPDATE)                          │
│                              ▼                                                │
│                       SENDING ── MessageDispatcher ── branches on RelayMode ───┤
│                          │            (shared)                                │
│                ┌─────────┴──────────┐                                         │
│                ▼                    ▼                                         │
│             SENT                 PENDING ◄── retryable                        │
│          (delivered)              │                                           │
│                                  FAILED (creds dead, manual retry)            │
│                                                                               │
│  INBOUND (commands)   own-bot mode only                                       │
│  ──────────────────                                                            │
│  CommandPoller ── long-poll getUpdates ── /start <code> · /status · /unpair    │
│       ▲                                                                        │
│       │ polled by: pairing screen (live) · SyncWorker (piggyback) ·            │
│       │ CommandPollWorker (events + 15-min safety net)                         │
│                                                                               │
│  SECRETS                                                                       │
│  ───────                                                                       │
│  Vault: mode + (device_token | bot_token + chat_id) ← AES-256-GCM in Keystore │
│  PreferencesManager: settings, serverUrl, pairing session, getUpdates offset   │
└───────────────────────────────────────────────────────────────────────────────┘
                    │                                        │
                    │ SHARED_BOT: TLS                        │ OWN_BOT: TLS
                    ▼                                        ▼
        ┌───────────────────────┐                 ┌─────────────────────────┐
        │  validation server    │                 │   api.telegram.org      │
        │  (server/ · Alwaysdata│ ──format+send─► │  (Bot API, stateless)   │
        │   zero-storage)       │                 └───────────┬─────────────┘
        └───────────┬───────────┘                             ▼
                    │ /start → 6-digit code        Your private Telegram chat
                    ▼
        shared bot in Telegram (your chat)
```

**The only difference between modes is the outbound hop.** Queueing, claiming, retries, and recovery are identical; `MessageDispatcher` picks the transport from `Vault.mode`.

---

## 3. Module Map

```
com.abuki.msgrelay
├── MainActivity.kt                Navigation: Splash → Pairing → Dashboard; permissions,
│                                  battery exemption, engine bootstrapping on resume
├── SmsRelayApp.kt                 Process start: crash recovery, periodic workers,
│                                  app-lifetime NetworkCallback (instant queue flush)
│
├── core/                          ── framework-agnostic-ish domain layer ──
│   ├── relay/RelayMode.kt         SHARED_BOT | OWN_BOT — the mode switch
│   ├── relay/MessageDispatcher.kt The one delivery pipeline (claim → branch → record)
│   ├── server/ServerApiClient.kt  Validation-server client (pair · forward · unpair)
│   ├── security/Vault.kt          Sealed storage: mode + device_token or bot_token+chat_id
│   ├── telegram/
│   │   ├── TelegramApiClient.kt   Direct Bot API: getMe · sendMessage · getUpdates
│   │   └── TelegramMessageFormatter.kt  OTP extraction + Markdown/plain layouts
│   ├── commands/CommandPoller.kt  On-device command handling (own-bot mode only)
│   ├── database/LocalDatabase.kt  Zero-loss queue, atomic claims, status counts
│   └── preferences/PreferencesManager.kt  Non-secret settings (serverUrl, offset, pairing)
│
├── worker/
│   ├── SyncWorker.kt              Expedited one-shot + 15-min periodic queue drain
│   ├── SyncForegroundService.kt   15-second real-time retry loop (stops when empty)
│   └── CommandPollWorker.kt       Event-driven + 15-min periodic command polling
│
├── receiver/
│   ├── SmsReceiver.kt             SMS_RECEIVED → queue → immediate dispatch attempt
│   ├── BootReceiver.kt            Re-arm all engines after reboot
│   ├── NetworkChangeReceiver.kt   CONNECTIVITY_CHANGE → flush + command catch-up
│   └── SyncAlarmReceiver.kt       Exact-alarm backup wake-up (inexact fallback)
│
└── presentation/ui/
    ├── SplashScreen.kt            Branding splash (1.6 s)
    ├── PairingScreen.kt           Mode chooser → shared code entry | token → code confirm
    └── DashboardScreen.kt         Queue visualization, filters, retry/delete, unpair
```

**Companion server (`server/`, Python/FastAPI):** `app/main.py` (webhook + REST), `app/telegram_bot.py` (shared `/start` → code, `/status`, `/unpair`, SMS formatting), `app/routers/pair.py` (rate-limited `/pair`, 401 device auth), `app/routers/forward.py` (zero-storage relay). Deployable to Alwaysdata; see `server/README.md`.

**Dependency rule:** `presentation → worker/receiver → core`. The `core` layer never references UI; `core/telegram` and `core/server` never reference `core/database`; `core/relay` composes `telegram` + `server` + `database` + `security`. Secrets flow only through `Vault`.

---

## 4. Data Flow: Incoming SMS

```
1.  SmsReceiver.onReceive (broadcast, priority 999)
      ├─ guard: vault.isBound && forwarding enabled          → else drop (never queued unbound)
      ├─ assemble multi-part SMS per sender (existing logic)
      └─ db.insertMessage(...) → row PENDING                 ← durability point #1
2.  Immediate attempt (goAsync, IO dispatcher)
      ├─ db.claimMessage(id)         atomic PENDING→SENDING  ← exclusivity point
      ├─ MessageDispatcher.deliver()
      │     ├─ branch on vault.mode
      │     │    SHARED_BOT: ServerApiClient.forward(serverUrl, deviceToken, raw fields)
      │     │                 → server formats + relays via shared bot (zero-storage)
      │     │    OWN_BOT:    format on-device → TelegramApiClient.sendMessage(token, chatId, …)
      │     ├─ success → SENT + "relayed" notification
      │     ├─ Unauthorized (Telegram 401/403/404 or server 401) → FAILED + (sweep below)
      │     └─ other → PENDING + error + arm fallbacks
      └─ on any failure → SyncForegroundService + exact alarm + SyncWorker
3.  Background drain (whichever fires first; claims prevent overlap)
      ├─ SyncForegroundService loop: drain → if empty stop, else wait 15 s
      ├─ SyncWorker: drain → retry/backoff + alarm + service
      │        (+ piggyback CommandPoller.pollOnce — own-bot mode only)
      ├─ SyncAlarmReceiver: wake from Doze → service + worker
      └─ NetworkCallback / CONNECTIVITY_CHANGE: flush < 1 s after reconnect
```

**Sweep rule:** when `deliver()` returns `Unauthorized` mid-drain, the drain marks *all* remaining `PENDING` rows `FAILED` in one statement — the engine stops hammering dead credentials, rows stay visible in the dashboard, and manual retry (or re-pair + retry-all) recovers them.

---

## 5. Message State Machine

```
                 insert
                   │
                   ▼
              ┌─────────┐  claim (atomic)   ┌──────────┐
              │ PENDING │ ────────────────► │ SENDING  │
              └─────────┘                   └──────────┘
                   ▲                            │  │  │
                   │   retryable failure        │  │  └──────────────┐
                   └────────────────────────────┘  │                 │
                                                   │                 │
                     process death mid-send ───────┘                 │
                     (recovered at process start:                    │
                      SENDING → PENDING)                             ▼
                                                              ┌─────────────┐
              creds dead (Telegram 401/403/404 or server 401)                        │    SENT     │
              ┌──────────────────────────────────────────────►└─────────────┘
              ▼                                                  (terminal)
        ┌──────────┐   manual retry / retry-all    ┌─────────┐
        │  FAILED  │ ─────────────────────────────►│ PENDING │
        └──────────┘                               └─────────┘
```

| Status | Meaning | Who writes it |
|---|---|---|
| `PENDING` | Queued, will be retried | insert, retryable failure, recovery, manual retry |
| `SENDING` | Claimed by exactly one in-flight sender | claim functions |
| `SENT` | Destination accepted the message (Telegram, directly or via the server) | `deliver()` success |
| `FAILED` | Terminal: dead credentials, or manual-failure sweep | `deliver()` Unauthorized / sweep |

**Recovery invariant:** `SENDING` rows may only exist while the process is alive. `SmsRelayApp.onCreate()` runs `recoverInterruptedMessages()` *before* any dispatch path can start, requeueing rows orphaned by a crash or force-stop.

---

## 6. Concurrency Model

Three dispatch paths can be active simultaneously: `SmsReceiver`, `SyncWorker`, `SyncForegroundService`.

- **Per-row exclusion:** `claimMessage(id)` / `claimNextPending()` are single atomic `UPDATE … WHERE status='PENDING'` operations (the multi-row variant runs `SELECT + UPDATE` inside one SQLite transaction). Only one caller can win a row; losers skip it.
- **Why claims matter:** without them, the receiver's immediate attempt and the service's 15-second loop would both read the same `PENDING` row and the user would receive duplicate Telegram messages. This fixes a real race in v1.
- **Command polling:** `CommandPoller.pollOnce` is serialized by an in-process `Mutex`, and Telegram's `409 Conflict` (a second consumer) is treated as a benign "skip this cycle" rather than an error — defensive against any future multi-consumer situation.
- **Offset safety:** the `getUpdates` offset is persisted *before* handling each update, so a crash mid-command re-delivers at worst one already-handled command (commands are idempotent by nature: re-answered `/status` is harmless, re-bound `/start` replies "already linked").

---

## 7. Pairing Protocols

The pairing screen (`PairingScreen`) starts at a **mode chooser**, then runs one of two protocols. The chosen mode and its credential are persisted together (`Vault.saveSharedBinding` / `Vault.saveOwnBinding`).

### 7.1 SHARED_BOT (primary) — server-validated code

```
 App (unpaired)              Shared bot (Telegram)         Validation server        DB
 ──────────────              ────────────────────          ─────────────────        ──
 1. GET /api/v1/config ──────────────────────────────────► returns bot @username
    (deep-link target)          │
 2. user opens bot, sends /start│
                               │ start_command ──────────────────────────────► upsert user
                               │   issue 6-digit code, TTL 15 min             insert code
                               │ ◄─── reply with code ─── (shown to user)
 3. user pastes code into app
 4. POST /api/v1/pair ───────────────────────────────────► validate: exists?
       {pairing_code}                                          unused + unexpired?
                                                              rate limit (20/min/IP)
                                                            insert device_token (64 hex)
                                                            mark code used
 5. ◄──── device_token ───────────────────────────────────────────────────────┘
    Vault.saveSharedBinding(device_token)
    → navigate to Dashboard
```

**Trust anchor:** the code was issued *by the server* to *this chat*, and possession of it proves the person holding the phone can read that chat — the server vouches for the link (same anchor as v1).

**Anti-brute-force (server-side):** 6-digit space (~10⁶) bounded by — 15-minute TTL, one live code per chat, single-use (burned on success *or* expiry), and a **per-IP rate limit of 20 requests/minute** on `/pair`. (There is deliberately no per-code attempt counter: a wrong guess never matches a record, so there is nothing to count against — the rate limit is the real guard, and it is documented honestly in `server/README.md`.)

### 7.2 OWN_BOT (alternate) — serverless self-binding

```
 App (unpaired)                     Telegram                        Your chat
 ──────────────                     ────────                        ─────────
 1. Paste bot token
    (BotFather: /newbot)
 2. getMe(token) ────────────────► validates, returns @username
 3. prefs.startPairing()
    → local 6-digit code, TTL 15 min
    → start long-polling token
                                    4. you send "/start 492180"
                                     to your own bot ◄──────────── you type it
 5. ◄── getUpdates delivers it ───────────────────────────────────┘
    code matches + TTL valid
    attempts counter reset
    Vault.saveOwnBinding(token, chat_id)
    prefs.saveTelegramUser(...)
 6. reply "Device linked ✅"
    app navigates to Dashboard
```

**Trust anchor:** the 6-digit code proves *possession of the phone* (where the code is displayed) equals *control of the Telegram chat* (where `/start` is sent) — no server vouches for anything.

**Anti-brute-force (on-device):** a 6-digit space is only ~10⁶, and anyone who knows the bot's username can message it. Mitigations:
- 15-minute code TTL;
- wrong `/start` attempts are counted **on-device** — after **10 failures** the code is invalidated and the attacker gets nothing until a human taps "Generate New Code" in the app;
- invalid/expired codes get one indistinguishable reply (no oracle for "almost correct");
- the token itself is validated by `getMe` *before* the code step, so pairing never proceeds with a bad token.

**Attempt counters and codes live in `PreferencesManager`; the resulting credential lives only in the `Vault`.**

---

## 8. Command Handling

**Own-bot mode:** commands are answered *on-device* by `CommandPoller` long-polling `getUpdates` (replacing the webhook).

**Shared-bot mode:** commands are answered *on the server* by the shared bot (`server/app/telegram_bot.py`); the phone has nothing to poll, so `CommandPollWorker` / `CommandPoller` / the `SyncWorker` piggyback are all guarded to no-op when `vault.mode != OWN_BOT`.

| Command | Own bot (on-device) | Shared bot (server) |
|---|---|---|
| `/start <code>` | Unbound + valid code → bind + confirm · bound → "already linked" · otherwise → generic warning + attempt counter | – |
| `/start` | – | issues a fresh 6-digit code for this chat (invalidates older unused ones) |
| `/status` | Live counts (`getPendingCount`, `countStatus`) + forwarding state | lists paired devices + last-seen |
| `/unpair` | Reply first, then wipe `Vault`, clear pairing prefs, cancel `CommandPollWorker`, stop `SyncForegroundService` | deactivates every paired device for this chat |
| anything else | Help card (bound) · pairing hint (code active) · silence (fully unpaired) | help card |

**Poll cadence (own-bot mode only)** — commands are not the critical path, so polling is opportunistic and layered:

| Trigger | Latency | Mechanism |
|---|---|---|
| Pairing screen open | < 1 s | in-composition loop, `timeout=25` long-poll |
| App opened / resumed | ~immediate | `CommandPollWorker.enqueueOnce` |
| Network restored / boot | ~immediate | event enqueue in receivers |
| While a queue drain runs | same pass | piggybacked `pollOnce(timeout=0)` in `SyncWorker` |
| Idle background | ≤ 15 min | `CommandPollWorker` periodic |

SMS delivery never waits on polling — outbound delivery is independent of the update stream in both modes.

---

## 9. Sync Engine Matrix (what wakes the queue)

| Trigger | Source | Mechanism |
|---|---|---|
| SMS arrives, device online | `SmsReceiver` | immediate dispatch via `goAsync()` |
| SMS arrives, any failure | `SmsReceiver` | service + exact alarm + expedited worker |
| Network reconnect | `SmsRelayApp` NetworkCallback / `NetworkChangeReceiver` | flush < 1 s |
| Every 15 s while queue non-empty | `SyncForegroundService` | foreground loop + wake lock (3-min cap) |
| From Doze / deep sleep | `SyncAlarmReceiver` | `setExactAndAllowWhileIdle`, inexact fallback on Android 14+ |
| WorkManager expedited | `SyncWorker.enqueueImmediate` | 10-s linear backoff, `DATA_SYNC` foreground capability |
| 15-min safety net | `SyncWorker.enqueuePeriodic` | periodic worker |
| Device reboot | `BootReceiver` | re-arms sync + poll workers |
| App opened | `MainActivity.onResume` | service + immediate worker + poll once |

All triggers are idempotent (unique work names, `KEEP`/`REPLACE` policies, claim-based exclusivity), so overlapping triggers are safe.

---

## 10. Security Model

### 10.1 Asset inventory

| Asset | Where it lives | Protection |
|---|---|---|
| `device_token` (shared mode) | `Vault` | AES-256-GCM, key in Android Keystore (hardware-backed when available); 64-char `secrets.token_hex(32)` server-side |
| `bot_token` + `chat_id` (own mode) | `Vault` (token in memory only during pairing) | same |
| Shared bot token | server `.env` (gitignored) on Alwaysdata | never in git, never in the APK |
| Pairing code + attempt counter | `PreferencesManager` (own mode) / server DB (shared mode) | TTL + single-use + rate limit (shared) or attempt cap (own); not secret to the device owner |
| SMS bodies | SQLite `sms_relay.db` (both modes); **never** on the server | app sandbox; queue rows deleted on demand ("Clear Relayed") |
| Telegram display name | `PreferencesManager` | plain (non-secret) |

### 10.2 Threat model — removed vs. residual

| Threat | v1 (central server) | v2 shared-bot mode | v2 own-bot mode |
|---|---|---|---|
| Server/SSH compromise exposing all users | ✅ real (creds were in git) | ⚠️ limited: DB holds users/codes/tokens, **no message bodies** (zero-storage) | ❌ no server exists |
| Central DB breach (chat ids, device tokens, metadata) | ✅ real | ⚠️ same scope as above | ❌ no central store |
| Forged Telegram webhook | ✅ real (no secret validation) | ⚠️ webhook is public; bot commands only *read* DB state and issue codes — no auth bypass | ❌ no webhook |
| Pairing API brute force | ✅ real (no rate limit) | ⚠️ bounded: 15-min TTL + single-use + 20/min/IP rate limit (tested) | ❌ no pairing API; on-device attempt cap |
| Shared bot token leak from `.env`/git | ✅ real — one token for everyone | ⚠️ one token for everyone, but lives only in server `.env` (gitignored) | ❌ per-user token, never in the repo or APK |
| SMS body transiting third-party infra | ✅ always | ⚠️ device → server → Telegram (TLS both hops, **no storage**) | ❌ device → Telegram, direct TLS |
| Single point of failure | Alwaysdata down = everyone down | ⚠️ Alwaysdata down = shared mode down (own-bot unaffected) | only Telegram can be down |
| **Residual: stolen/rooted device** | — | device_token extractable → mitigate: Keystore, `/unpair` from chat | token extractable → mitigate: Keystore, app lock, instant token rotation via BotFather |
| **Residual: Telegram sees message content** | — | inherent to using Telegram (endpoint), not a regression | same |
| **Residual: background poll latency** | — | n/a (server answers instantly) | commands may take up to 15 min when idle; SMS delivery unaffected |

### 10.3 Transport & platform hardening
- TLS-only: `usesCleartextTraffic` removed; the only endpoints are `https://api.telegram.org` and the HTTPS validation server (shared mode).
- `SCHEDULE_EXACT_ALARM` declared with a runtime `SecurityException` → inexact-alarm fallback (Android 14+ can revoke exact alarms).
- `POST_NOTIFICATIONS` declared (was requested but missing from the manifest in v1).
- ProGuard/R8 keeps only the packages that rely on reflection (`Worker` subclasses, core modules); release builds strip debug logging.

---

## 11. Failure Modes & Recovery

| Failure | Detection | Response |
|---|---|---|
| No connectivity | OkHttp `UnknownHost`/`SocketTimeout` | row → `PENDING` + friendly error; drain stops (no hammering); alarm/service/worker keep retrying; network callback flushes < 1 s after reconnect |
| Telegram 429 (own mode) / server 429 (shared mode) | `RateLimited` | row → `PENDING`; drain stops; retried on next 15-s cycle |
| Telegram 400 (one bad message) | `Rejected` | row → `PENDING` + error; **drain continues** so one poison message cannot block the queue; visible in dashboard for delete/manual retry |
| Server rejects the body (4xx) | `ServerException.Rejected` | same as above — row stays `PENDING`, queue keeps moving |
| Token revoked / bot deleted (own mode) | `TelegramException.Unauthorized` (401/403/404) | row → `FAILED` + sweep all queued → `FAILED`; engines stop; dashboard shows reason; manual retry after re-pairing |
| Device unpaired / pairing revoked (shared mode) | `ServerException.Unauthorized` (server 401) | identical sweep: `FAILED` + stop; user re-pairs with a fresh `/start` code |
| Server unreachable / down (shared mode) | `IOException` from `ServerApiClient` | row → `PENDING`; drain stops and retries with the normal backoff — **no sweep**, because the pairing is still valid |
| Process killed mid-delivery | orphaned `SENDING` rows | `SmsRelayApp.onCreate` → `recoverInterruptedMessages()` requeues before any sender starts |
| Exact alarm denied (Android 14+) | `SecurityException` | fallback to `setAndAllowWhileIdle` (inexact) |
| OEM kills background processes | — | battery-optimization exemption prompt + boot receiver + WorkManager + alarms (multi-layer, as in v1) |
| Telegram `409` (second poller, own mode) | `Conflict` | treated as benign: this cycle returns zero updates |
| Invalid/corrupt vault entry | GCM auth failure | entry read as `null` (treated as unbound) instead of crashing; user re-pairs |

---

## 12. What Changed from v1 (migration record)

| v1 | v2 |
|---|---|
| FastAPI server + MariaDB + uWSGI on Alwaysdata, single shared flow | **rebuilt clean in `server/`** (FastAPI + SQLite + python-telegram-bot) as the *shared-bot* mode; the v1 code archived untracked in `backendcodes_backup/` |
| Server `pair`/`forward` was the only path | **dual mode:** shared-bot (server-relayed) *and* fully serverless own-bot, chosen in-app via `RelayMode` |
| `RelayApiClient` (server `pair`/`forward`/`health`) | `ServerApiClient` (shared mode) **+** `TelegramApiClient` (own mode: `getMe`/`sendMessage`/`getUpdates`) |
| Server-issued device token in plaintext `SharedPreferences` | device token (shared) or user's bot token (own) sealed in `Vault` (Keystore AES-GCM) |
| Telegram webhook (unauthenticated) | shared mode: server-side webhook handler · own mode: on-device `CommandPoller` long-poll |
| Server-side OTP extraction & Markdown formatting | shared mode: still server-side (zero-storage) · own mode: `TelegramMessageFormatter` on-device |
| `prefs.isPaired` / `serverUrl` / `botUsername` | `vault.isBound` + `vault.mode`; `serverUrl` restored (shared mode), `botUsername` fetched from `/api/v1/config` |
| Status strings `"PENDING"/"SENT"/"FAILED"` used loosely; `FAILED` rows still retried by queries | explicit `PENDING/SENDING/SENT/FAILED` constants; pending queries select `PENDING` only |
| No row claims (duplicate-send race) | atomic claims everywhere (§6) |
| Error classification by string matching (`"HTTP 401"` never matched) | typed `TelegramException` **and** `ServerException` hierarchies, both mapped by the dispatcher |
| `FAILED` never swept; token death retried forever | `markAllPendingFailed` sweep on `Unauthorized` (either mode) |
| Pairing API had no rate limit | shared mode: per-IP rate limit (20/min) + 15-min TTL + single-use codes (tested) |
| Manifest: no `POST_NOTIFICATIONS`, no `SCHEDULE_EXACT_ALARM`, cleartext allowed | all three fixed |
| versionName 1.0 | versionName 2.0 (versionCode 2) |

**Unchanged (deliberately):** the entire zero-loss philosophy and its machinery — SQLite queue, 15-s foreground loop, exact alarms, network callbacks, expedited + periodic workers, boot receiver, dual-SIM detection, dashboard UX.

---

## 13. Known Limitations & Deliberate Trade-offs

1. **Command latency when idle ≤ 15 minutes** (periodic safety net, own-bot mode). Chosen over a battery-costly always-on poller; SMS delivery is unaffected. Foreground/app-open/reconnect paths answer in < 1 s. Shared-bot mode has no such latency — the server answers instantly.
2. **One designated poller per token** (own-bot mode). Telegram allows a single `getUpdates` consumer; the design therefore treats the phone that pairs as *the* command device. Outbound `sendMessage` works from any number of devices if multi-device sending is ever added (each would need its own bot for inbound). Shared-bot mode sidesteps this: the server is the only consumer.
3. **`FAILED` messages retry manually.** Terminal failures are never silently dropped (product promise), but they also never retry automatically — by design, since automatic retry against dead credentials is pure waste.
4. **No delivery receipts.** "Delivered" means *the destination accepted the message* (`sendMessage` → 200 + `message_id`, or `/forward` → 200), which is the strongest signal the Bot API offers.
5. **Release keystore** is not in the repo (git-ignored by design); release builds require `app/release.jks` to be present (locally or via the CI secret).
