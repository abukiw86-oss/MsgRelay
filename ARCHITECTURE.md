# Architecture — Message on Telegram (v2, Serverless)

This document describes the complete architecture of the serverless SMS → Telegram relay: design principles, components, data flows, state machines, concurrency model, pairing protocol, security model, and failure handling.

---

## 1. Design Principles

1. **No server.** The device is the entire backend. The only external dependency in the system is `api.telegram.org`. There is no domain, no hosting, no database, no webhook, no deploy pipeline, and no central store of user data.
2. **Zero-loss over everything.** Every SMS is written to durable local storage *before* any delivery attempt. A message only leaves `PENDING` when Telegram has accepted it (or when the token is provably dead).
3. **Single delivery pipeline.** All dispatch paths share one code path (`MessageDispatcher`) with one classification of outcomes — no divergent behavior between receiver, worker, and service.
4. **Claim-before-send.** Rows are atomically claimed (`PENDING → SENDING`) before transmission, making concurrent dispatch paths mutually exclusive per message. This eliminates duplicate Telegram messages by construction.
5. **Secrets never leave the device.** The user's bot token is entered at runtime, sealed with hardware-backed encryption, and never compiled into the APK or written in plaintext.
6. **Honest failure classification.** Telegram's real HTTP semantics drive the queue state machine: auth failures are terminal (`FAILED`), connectivity/rate problems are transient (`PENDING`), message-specific rejections are isolated (queue keeps moving).

---

## 2. High-Level View

```
┌────────────────────────────────── YOUR PHONE ──────────────────────────────────┐
│                                                                               │
│  INBOUND (SMS)                     STATE                 OUTBOUND (Telegram)  │
│  ─────────────                     ─────                 ───────────────────  │
│  SmsReceiver ──insert──► SQLite queue (PENDING)                               │
│                              │                                                │
│                              │ claim (atomic UPDATE)                          │
│                              ▼                                                │
│                       SENDING ── MessageDispatcher ── sendMessage ─────────────┼──► │
│                          │            (shared)            ▲                   │   │
│                ┌─────────┴──────────┐                     │                   │   │
│                ▼                    ▼                     │                   │   │
│             SENT                 PENDING ◄── retryable ────┘                   │   │
│          (delivered)              │                                           │   │
│                                  FAILED (token dead, manual retry)            │   │
│                                                                               │   │
│  INBOUND (commands)                                                            │   │
│  ──────────────────                                                            │   │
│  CommandPoller ── long-poll getUpdates ── /start · /status · /unpair           │   │
│       ▲                                                                        │   │
│       │ polled by: pairing screen (live) · SyncWorker (piggyback) ·            │   │
│       │ CommandPollWorker (events + 15-min safety net)                         │   │
│                                                                               │
│  SECRETS                                                                       │
│  ───────                                                                       │
│  Vault: bot_token + chat_id  ← AES-256-GCM, key in Android Keystore           │
│  PreferencesManager: settings, pairing session, getUpdates offset              │
└───────────────────────────────────────────────────────────────────────────────┘
                                          │
                                          │ TLS (only external link in the system)
                                          ▼
                             ┌─────────────────────────┐
                             │   api.telegram.org      │
                             │  (Bot API, stateless)   │
                             └───────────┬─────────────┘
                                         ▼
                              Your private Telegram chat
```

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
│   ├── security/Vault.kt          Sealed storage: bot token, chat id, bot username
│   ├── telegram/
│   │   ├── TelegramApiClient.kt   Direct Bot API: getMe · sendMessage · getUpdates
│   │   └── TelegramMessageFormatter.kt  OTP extraction + Markdown/plain layouts
│   ├── commands/CommandPoller.kt  On-device command handling (replaces webhook)
│   ├── relay/MessageDispatcher.kt The one delivery pipeline (claim → send → record)
│   ├── database/LocalDatabase.kt  Zero-loss queue, atomic claims, status counts
│   └── preferences/PreferencesManager.kt  Non-secret settings + pairing session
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
    ├── PairingScreen.kt           Two-step: token validation → code confirmation
    └── DashboardScreen.kt         Queue visualization, filters, retry/delete, unpair
```

**Dependency rule:** `presentation → worker/receiver → core`. The `core` layer never references UI; `core/telegram` never references `core/database`; `core/relay` composes `telegram` + `database` + `security`. Secrets flow only through `Vault`.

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
      │     ├─ format (OTP extraction, Markdown) on-device
      │     ├─ TelegramApiClient.sendMessage(token, chatId, …)
      │     ├─ success → SENT + "relayed" notification
      │     ├─ Unauthorized → FAILED + (sweep below)
      │     └─ other → PENDING + error + arm fallbacks
      └─ on any failure → SyncForegroundService + exact alarm + SyncWorker
3.  Background drain (whichever fires first; claims prevent overlap)
      ├─ SyncForegroundService loop: drain → if empty stop, else wait 15 s
      ├─ SyncWorker: drain → retry/backoff + alarm + service
      ├─ SyncAlarmReceiver: wake from Doze → service + worker
      └─ NetworkCallback / CONNECTIVITY_CHANGE: flush < 1 s after reconnect
```

**Sweep rule:** when `deliver()` returns `Unauthorized` mid-drain, the drain marks *all* remaining `PENDING` rows `FAILED` in one statement — the engine stops hammering a dead token, rows stay visible in the dashboard, and manual retry (or re-pair + retry-all) recovers them.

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
              token dead (401/403/404)                        │    SENT     │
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
| `SENT` | Telegram accepted the message | `deliver()` success |
| `FAILED` | Terminal: dead token, or manual-failure sweep | `deliver()` Unauthorized / sweep |

**Recovery invariant:** `SENDING` rows may only exist while the process is alive. `SmsRelayApp.onCreate()` runs `recoverInterruptedMessages()` *before* any dispatch path can start, requeueing rows orphaned by a crash or force-stop.

---

## 6. Concurrency Model

Three dispatch paths can be active simultaneously: `SmsReceiver`, `SyncWorker`, `SyncForegroundService`.

- **Per-row exclusion:** `claimMessage(id)` / `claimNextPending()` are single atomic `UPDATE … WHERE status='PENDING'` operations (the multi-row variant runs `SELECT + UPDATE` inside one SQLite transaction). Only one caller can win a row; losers skip it.
- **Why claims matter:** without them, the receiver's immediate attempt and the service's 15-second loop would both read the same `PENDING` row and the user would receive duplicate Telegram messages. This fixes a real race in v1.
- **Command polling:** `CommandPoller.pollOnce` is serialized by an in-process `Mutex`, and Telegram's `409 Conflict` (a second consumer) is treated as a benign "skip this cycle" rather than an error — defensive against any future multi-consumer situation.
- **Offset safety:** the `getUpdates` offset is persisted *before* handling each update, so a crash mid-command re-delivers at worst one already-handled command (commands are idempotent by nature: re-answered `/status` is harmless, re-bound `/start` replies "already linked").

---

## 7. Pairing Protocol (serverless)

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
    Vault.saveBinding(token, chat_id)
    prefs.saveTelegramUser(...)
 6. reply "Device linked ✅"
    app navigates to Dashboard
```

**Trust anchor:** the 6-digit code proves *possession of the phone* (where the code is displayed) equals *control of the Telegram chat* (where `/start` is sent) — the same anchor as v1, minus the server that used to vouch for it.

**Anti-brute-force (on-device):** a 6-digit space is only ~10⁶, and anyone who knows the bot's username can message it. Mitigations:
- 15-minute code TTL;
- wrong `/start` attempts are counted **on-device** — after **10 failures** the code is invalidated and the attacker gets nothing until a human taps "Generate New Code" in the app;
- invalid/expired codes get one indistinguishable reply (no oracle for "almost correct");
- the token itself is validated by `getMe` *before* the code step, so pairing never proceeds with a bad token.

**Attempt counters and codes live in `PreferencesManager`; the resulting token/chat-id live only in the `Vault`.**

---

## 8. Command Handling (replaces the webhook)

| Command | Behavior |
|---|---|
| `/start <code>` | Unbound + valid code → bind + confirm · bound → "already linked" · otherwise → generic warning + attempt counter |
| `/status` | Live counts (`getPendingCount`, `countStatus`) + forwarding state |
| `/unpair` | Reply first, then wipe `Vault`, clear pairing prefs, cancel `CommandPollWorker`, stop `SyncForegroundService` |
| anything else | Help card (bound) · pairing hint (code active) · silence (fully unpaired) |

**Poll cadence** — commands are not the critical path, so polling is opportunistic and layered:

| Trigger | Latency | Mechanism |
|---|---|---|
| Pairing screen open | < 1 s | in-composition loop, `timeout=25` long-poll |
| App opened / resumed | ~immediate | `CommandPollWorker.enqueueOnce` |
| Network restored / boot | ~immediate | event enqueue in receivers |
| While a queue drain runs | same pass | piggybacked `pollOnce(timeout=0)` in `SyncWorker` |
| Idle background | ≤ 15 min | `CommandPollWorker` periodic |

SMS delivery never waits on polling — outbound `sendMessage` is independent of the update stream.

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
| Bot token | `Vault` (memory only during pairing) | AES-256-GCM, key in Android Keystore (hardware-backed when available) |
| Chat id | `Vault` | same |
| Pairing code + attempt counter | `PreferencesManager` | TTL + attempt cap; not secret to the device owner |
| SMS bodies | SQLite `sms_relay.db` | app sandbox; queue rows deleted on demand ("Clear Relayed") |
| Telegram display name | `PreferencesManager` | plain (non-secret) |

### 10.2 Threat model — removed vs. residual

| Threat | v1 (central server) | v2 (serverless) |
|---|---|---|
| Server/SSH compromise exposing all users | ✅ real (creds were in git) | ❌ no server exists |
| Central DB breach (chat ids, device tokens, metadata) | ✅ real | ❌ no central store |
| Forged Telegram webhook | ✅ real (no secret validation) | ❌ no webhook |
| Pairing API brute force | ✅ real (no rate limit) | ❌ no pairing API; on-device attempt cap |
| Shared bot token leak from `.env`/git | ✅ real — one token for everyone | ❌ per-user token, never in the repo or APK |
| SMS body transiting third-party infra | ✅ always | ❌ device → Telegram, direct TLS |
| Single point of failure | Alwaysdata down = everyone down | only Telegram can be down |
| **Residual: stolen/rooted device** | — | token extractable from a rooted device → mitigate: Keystore, app lock, instant token rotation via BotFather |
| **Residual: Telegram sees message content** | — | inherent to using Telegram (endpoint), not a regression |
| **Residual: background poll latency** | — | commands may take up to 15 min when idle; SMS delivery unaffected |

### 10.3 Transport & platform hardening
- TLS-only: `usesCleartextTraffic` removed; the sole endpoint is `https://api.telegram.org`.
- `SCHEDULE_EXACT_ALARM` declared with a runtime `SecurityException` → inexact-alarm fallback (Android 14+ can revoke exact alarms).
- `POST_NOTIFICATIONS` declared (was requested but missing from the manifest in v1).
- ProGuard/R8 keeps only the packages that rely on reflection (`Worker` subclasses, core modules); release builds strip debug logging.

---

## 11. Failure Modes & Recovery

| Failure | Detection | Response |
|---|---|---|
| No connectivity | OkHttp `UnknownHost`/`SocketTimeout` | row → `PENDING` + friendly error; drain stops (no hammering); alarm/service/worker keep retrying; network callback flushes < 1 s after reconnect |
| Telegram 429 | `RateLimited(retry_after)` | row → `PENDING`; drain stops; retried on next 15-s cycle |
| Telegram 400 (one bad message) | `Rejected` | row → `PENDING` + error; **drain continues** so one poison message cannot block the queue; visible in dashboard for delete/manual retry |
| Token revoked / bot deleted | `Unauthorized` (401/403/404) | row → `FAILED` + sweep all queued → `FAILED`; engines stop; dashboard shows reason; manual retry after re-pairing |
| Process killed mid-delivery | orphaned `SENDING` rows | `SmsRelayApp.onCreate` → `recoverInterruptedMessages()` requeues before any sender starts |
| Exact alarm denied (Android 14+) | `SecurityException` | fallback to `setAndAllowWhileIdle` (inexact) |
| OEM kills background processes | — | battery-optimization exemption prompt + boot receiver + WorkManager + alarms (multi-layer, as in v1) |
| Telegram `409` (second poller) | `Conflict` | treated as benign: this cycle returns zero updates |
| Invalid/corrupt vault entry | GCM auth failure | entry read as `null` (treated as unbound) instead of crashing; user re-pairs |

---

## 12. What Changed from v1 (migration record)

| v1 | v2 |
|---|---|
| FastAPI server + MariaDB + uWSGI on Alwaysdata | **deleted** (archived untracked in `backendcodes_backup/`) |
| `RelayApiClient` (server `pair`/`forward`/`health`) | `TelegramApiClient` (direct `getMe`/`sendMessage`/`getUpdates`) |
| Server-issued device token in plaintext `SharedPreferences` | user-pasted bot token sealed in `Vault` (Keystore AES-GCM) |
| Telegram webhook (unauthenticated) | on-device `CommandPoller` long-poll |
| Server-side OTP extraction & Markdown formatting | `TelegramMessageFormatter` (client-side) |
| `prefs.isPaired` / `serverUrl` / `botUsername` | `vault.isBound`; those settings removed |
| Status strings `"PENDING"/"SENT"/"FAILED"` used loosely; `FAILED` rows still retried by queries | explicit `PENDING/SENDING/SENT/FAILED` constants; pending queries select `PENDING` only |
| No row claims (duplicate-send race) | atomic claims everywhere (§6) |
| Error classification by string matching (`"HTTP 401"` never matched) | typed `TelegramException` hierarchy |
| `FAILED` never swept; token death retried forever | `markAllPendingFailed` sweep on `Unauthorized` |
| Manifest: no `POST_NOTIFICATIONS`, no `SCHEDULE_EXACT_ALARM`, cleartext allowed | all three fixed |
| versionName 1.0 | versionName 2.0 (versionCode 2) |

**Unchanged (deliberately):** the entire zero-loss philosophy and its machinery — SQLite queue, 15-s foreground loop, exact alarms, network callbacks, expedited + periodic workers, boot receiver, dual-SIM detection, dashboard UX.

---

## 13. Known Limitations & Deliberate Trade-offs

1. **Command latency when idle ≤ 15 minutes** (periodic safety net). Chosen over a battery-costly always-on poller; SMS delivery is unaffected. Foreground/app-open/reconnect paths answer in < 1 s.
2. **One designated poller per token.** Telegram allows a single `getUpdates` consumer; the design therefore treats the phone that pairs as *the* command device. Outbound `sendMessage` works from any number of devices if multi-device sending is ever added (each would need its own bot for inbound).
3. **`FAILED` messages retry manually.** Terminal failures are never silently dropped (product promise), but they also never retry automatically — by design, since automatic retry against a dead token is pure waste.
4. **No server-side delivery receipts.** "Delivered" means *Telegram accepted the message* (`sendMessage` → 200 + `message_id`), which is the strongest signal the Bot API offers.
5. **Release keystore** is not in the repo (git-ignored by design); release builds require `app/release.keystore` to be present.
