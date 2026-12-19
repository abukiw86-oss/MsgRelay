#!/usr/bin/env python3
"""Deploy the MsgRelay shared-bot server to Alwaysdata.

Flow (same proven path as the v1 backend):
  SFTP upload -> remote .env -> venv + deps -> create tables ->
  register Telegram webhook -> restart uWSGI -> live health checks.

All credentials are read from ./.env (gitignored). NOTHING secret is
hardcoded in this file — unlike the v1 deploy.py, which put the bot token
and SSH password in a tracked file.

Usage:
    ./venv/bin/python deploy.py

Requires (local, deploy-time only):  pip install paramiko httpx python-dotenv
"""

import os
import posixpath
import socket
import sys
import time
from pathlib import Path

import httpx
import paramiko
from dotenv import load_dotenv

SERVER_DIR = Path(__file__).resolve().parent
load_dotenv(SERVER_DIR / ".env")

# --- Configuration from .env -------------------------------------------------
REMOTE_HOST = os.getenv("REMOTE_HOST", "").strip()
FALLBACK_IP = os.getenv("FALLBACK_IP", "").strip()
REMOTE_PORT = int(os.getenv("REMOTE_PORT", "22"))
REMOTE_USER = os.getenv("REMOTE_USER", "").strip()
REMOTE_PASS = os.getenv("REMOTE_PASS", "").strip()
APP_DIR = os.getenv("APP_DIR", "").strip()
DOMAIN = os.getenv("DOMAIN", "").strip()
BOT_TOKEN = os.getenv("TELEGRAM_BOT_TOKEN", "").strip()
PUBLIC_BASE_URL = os.getenv("PUBLIC_BASE_URL", "").strip() or f"https://{DOMAIN}"
CODE_EXPIRY = os.getenv("PAIRING_CODE_EXPIRY_MINUTES", "15").strip()

# Never upload these to the server.
SKIP = {".git", "__pycache__", "venv", ".pytest_cache", ".env", "deploy.py", "data.db"}


def fail(msg: str) -> None:
    print(f"\n❌ {msg}")
    sys.exit(1)


def check_config() -> None:
    missing = [
        name
        for name, val in [
            ("REMOTE_HOST", REMOTE_HOST),
            ("REMOTE_USER", REMOTE_USER),
            ("REMOTE_PASS", REMOTE_PASS),
            ("APP_DIR", APP_DIR),
            ("DOMAIN", DOMAIN),
            ("TELEGRAM_BOT_TOKEN", BOT_TOKEN),
        ]
        if not val
    ]
    if missing:
        fail(f"Missing in server/.env: {', '.join(missing)}")
    if ":" not in BOT_TOKEN:
        fail("TELEGRAM_BOT_TOKEN does not look like a Telegram bot token.")


def redact(text: str) -> str:
    """Keep the bot token out of console/log output."""
    return text.replace(BOT_TOKEN, "<BOT_TOKEN>") if BOT_TOKEN else text


def get_connectable_host() -> str:
    try:
        socket.gethostbyname(REMOTE_HOST)
        return REMOTE_HOST
    except OSError:
        print(f"DNS for {REMOTE_HOST} failed, falling back to {FALLBACK_IP}...")
        return FALLBACK_IP


def upload_directory(sftp, local_dir: Path, remote_dir: str) -> None:
    try:
        sftp.mkdir(remote_dir)
    except IOError:
        pass

    for item in sorted(os.listdir(local_dir)):
        if item in SKIP:
            continue
        local_path = local_dir / item
        remote_path = posixpath.join(remote_dir, item)

        if local_path.is_dir():
            upload_directory(sftp, local_path, remote_path)
        else:
            print(f"  uploading {posixpath.relpath(remote_path, remote_dir)}")
            sftp.put(str(local_path), remote_path)


def run(client: paramiko.SSHClient, cmd: str, ignore_errors: bool = False) -> str:
    print(f"\n[exec] {redact(cmd)}")
    _, stdout, stderr = client.exec_command(cmd, timeout=300)
    status = stdout.channel.recv_exit_status()
    out = stdout.read().decode().strip()
    err = stderr.read().decode().strip()
    if out:
        print(redact(out))
    if err:
        print(redact(f"stderr: {err}"))
    if status != 0 and not ignore_errors:
        fail(f"Command failed (exit {status}): {redact(cmd)}")
    return out


def remote_env_content() -> str:
    """Production .env written onto Alwaysdata (new server's key names)."""
    return f"""# Written by deploy.py — production configuration on Alwaysdata
TELEGRAM_BOT_TOKEN={BOT_TOKEN}
PUBLIC_BASE_URL={PUBLIC_BASE_URL.rstrip("/")}
DATABASE_URL=sqlite:///{APP_DIR}/data.db
PAIRING_CODE_EXPIRY_MINUTES={CODE_EXPIRY}
"""


def wsgi_entry_content() -> str:
    """uWSGI entrypoint: locates the venv, loads .env, wraps the ASGI app."""
    return f"""#!/usr/bin/env python3
import glob
import os
import sys

BASE_DIR = "{APP_DIR}"

for sp in glob.glob(f"{{BASE_DIR}}/venv/lib/python*/site-packages"):
    if os.path.exists(sp) and sp not in sys.path:
        sys.path.insert(0, sp)

if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

from dotenv import load_dotenv
load_dotenv(os.path.join(BASE_DIR, ".env"))

from a2wsgi import ASGIMiddleware
from app.main import app

application = ASGIMiddleware(app)
"""


def main() -> None:
    check_config()
    host = get_connectable_host()

    print(f"Connecting to {host} as {REMOTE_USER}...")
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(hostname=host, port=REMOTE_PORT, username=REMOTE_USER,
                   password=REMOTE_PASS, timeout=25)

    try:
        # 1. Clean stale files (keep the venv — deps are reinstalled anyway).
        print("\n--- Cleaning remote app directory (venv preserved) ---")
        run(client,
            f"mkdir -p {APP_DIR} && find {APP_DIR} -mindepth 1 -maxdepth 1 "
            f"! -name venv -exec rm -rf {{}} +")

        # 2. Upload server code (never .env / venv / data.db / deploy.py).
        print("\n--- Uploading server/ ---")
        sftp = client.open_sftp()
        upload_directory(sftp, SERVER_DIR, APP_DIR)

        # 3. Write production .env + uWSGI entrypoint (same SFTP session).
        print("\n--- Writing remote .env and uWSGI entrypoint ---")
        with sftp.file(posixpath.join(APP_DIR, ".env"), "w") as f:
            f.write(remote_env_content())
        entry = f"/home/{REMOTE_USER}/backend"
        with sftp.file(entry, "w") as f:
            f.write(wsgi_entry_content())
        sftp.close()
        print("  remote .env + entrypoint written")

        # 4. venv, dependencies, tables, webhook, restart.
        print("\n--- Setting up venv, dependencies, tables, webhook ---")
        run(client, f"chmod +x {entry}")
        run(client, f"[ -d {APP_DIR}/venv ] || python3 -m venv {APP_DIR}/venv")
        run(client, f"{APP_DIR}/venv/bin/pip install -q --upgrade pip")
        run(client,
            f"{APP_DIR}/venv/bin/pip install -q -r {APP_DIR}/requirements.txt a2wsgi")
        run(client,
            f"PYTHONPATH={APP_DIR} {APP_DIR}/venv/bin/python -c "
            "\"from app.database import Base, engine; from app import models; "
            "Base.metadata.create_all(bind=engine); print('database tables verified')\"")
        run(client,
            f"curl -s -X POST 'https://api.telegram.org/bot{BOT_TOKEN}/setWebhook' "
            f"-d 'url={PUBLIC_BASE_URL.rstrip('/')}/api/v1/telegram-webhook' "
            "-d 'drop_pending_updates=false'")
        run(client, f"touch {entry}")
        run(client, "pkill -f uwsgi || true", ignore_errors=True)

        # 5. Live health checks FROM THIS MACHINE against the public domain,
        #    so the whole path (DNS -> Alwaysdata proxy -> uWSGI -> app) is tested.
        print("\n--- Live health checks ---")
        time.sleep(3)
        base = PUBLIC_BASE_URL.rstrip("/")
        checks = [
            ("GET", f"{base}/api/v1/health", None, "health"),
            ("GET", f"{base}/api/v1/config", None, "config (bot getMe)"),
            ("POST", f"{base}/api/v1/pair",
             {"pairing_code": "000000", "device_name": "deploy-check"}, "pair rejects bad code"),
        ]
        all_ok = True
        for method, url, body, label in checks:
            try:
                if method == "GET":
                    r = httpx.get(url, timeout=20)
                else:
                    r = httpx.post(url, json=body, timeout=20)
                ok = r.status_code in (200, 400)  # 400 = bad code correctly rejected
                all_ok = all_ok and ok
                print(f"  {'✅' if ok else '❌'} {label}: HTTP {r.status_code} {r.text[:200]}")
            except Exception as exc:  # noqa: BLE001 — report, don't crash
                all_ok = False
                print(f"  ❌ {label}: {exc}")

        # Unauthenticated /forward must be 401 (never 422) — the app relies on it.
        try:
            r = httpx.post(f"{base}/api/v1/forward",
                           json={"sender": "x", "body": "y"}, timeout=20)
            ok = r.status_code == 401
            all_ok = all_ok and ok
            print(f"  {'✅' if ok else '❌'} forward w/o token = 401: HTTP {r.status_code}")
        except Exception as exc:  # noqa: BLE001
            all_ok = False
            print(f"  ❌ forward auth check: {exc}")

        if not all_ok:
            fail("Deployment uploaded, but health checks failed — see above.")

        print(f"\n🎉 Deployed to {base} — all health checks passed!")
    finally:
        client.close()


if __name__ == "__main__":
    main()
