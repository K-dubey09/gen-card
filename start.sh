#!/bin/sh
# CardMaker single-server boot sequence (Render Docker / docker run).
#
# 1. Prepare the SQLite data directory (persistent disk mount; falls back to
#    an ephemeral dir with a loud warning when the host has no writable mount).
# 2. Apply Prisma migrations (idempotent — safe on every boot).
# 3. Enable WAL journalling for the SQLite file (crash-safe, readers never
#    block the writer).
# 4. Seed the first admin (create-only, skipped when ADMIN_PASSWORD is unset
#    or the account already exists — never overwrites anything).
# 5. Start the Python AI worker on loopback, wait for /health.
# 6. Hand over to the Next.js standalone server on $PORT (exec = PID 1 so the
#    platform's SIGTERM reaches the server).
set -eu

# Default to the directory this script lives in: /app in the Docker image,
# the repo checkout on native runtimes (e.g. Render's /opt/render/project/src).
APP_DIR="${APP_DIR:-$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)}"
DATA_DIR=/var/data/cardmaker
EPHEMERAL_DATA_DIR=/tmp/cardmaker-data
WORKER_PORT="${AI_WORKER_PORT:-3030}"

# This is the production boot path — native runtimes that reach it via
# `npm run start` may not have NODE_ENV set at all.
NODE_ENV="${NODE_ENV:-production}"
export NODE_ENV

# ── 0. Drop from root to the unprivileged app user (first run only) ─────────
# Render mounts persistent disks as root-owned, so the entrypoint starts as
# root, fixes ownership, then re-execs itself as `cardmaker`.
if [ "$(id -u)" = "0" ] && command -v gosu >/dev/null 2>&1; then
    chown -R cardmaker:cardmaker "$APP_DIR" 2>/dev/null || true
    mkdir -p "$DATA_DIR" 2>/dev/null || true
    chown -R cardmaker:cardmaker "$DATA_DIR" 2>/dev/null || true
    exec gosu cardmaker "$0"
fi

# ── 1. Data directory: persistent when possible, ephemeral when not ─────────
# Native runtimes (which never see the Docker ENV) may boot with DATABASE_URL
# unset entirely — default it here with the same rule as src/lib/db.ts so
# both entry paths always agree on the database location.
if [ -z "${DATABASE_URL:-}" ]; then
    if mkdir -p "$DATA_DIR" 2>/dev/null && [ -w "$DATA_DIR" ]; then
        DATABASE_URL="file:$DATA_DIR/app.db"
    else
        DATABASE_URL="file:$EPHEMERAL_DATA_DIR/app.db"
        echo "[start] WARNING: no DATABASE_URL and no writable $DATA_DIR."
        echo "[start] WARNING: using $EPHEMERAL_DATA_DIR — data will NOT survive restarts."
    fi
    export DATABASE_URL
fi
db_path="${DATABASE_URL#file:}"
if [ -n "$db_path" ] && [ "$db_path" != "$DATABASE_URL" ]; then
    db_dir=$(dirname "$db_path")
    if ! mkdir -p "$db_dir" 2>/dev/null || [ ! -w "$db_dir" ]; then
        echo "[start] WARNING: '$db_dir' is not writable (no persistent disk?)."
        echo "[start] WARNING: Falling back to $EPHEMERAL_DATA_DIR — data will NOT survive restarts."
        DATABASE_URL="file:$EPHEMERAL_DATA_DIR/app.db"
        export DATABASE_URL
        mkdir -p "$EPHEMERAL_DATA_DIR"
    fi
fi

cd "$APP_DIR"

# ── 2. Migrations ────────────────────────────────────────────────────────────
echo "[start] Applying database migrations..."
node node_modules/prisma/build/index.js migrate deploy

# ── 3. WAL journalling for SQLite (durable single-writer DB) ────────────────
printf 'PRAGMA journal_mode=WAL;' \
    | node node_modules/prisma/build/index.js db execute \
        --stdin --schema prisma/schema.prisma
echo "[start] Database ready: ${DATABASE_URL}"

# ── 4. Seed (create-only) ────────────────────────────────────────────────────
if [ -n "${ADMIN_PASSWORD:-}" ]; then
    echo "[start] Seeding admin account (create-only, never overwrites)..."
    node scripts/seed.mjs || echo "[start] WARNING: seed failed — check ADMIN_PASSWORD and continue anyway"
else
    echo "[start] ADMIN_PASSWORD not set — skipping seed (no admin account will exist)"
fi

# ── 5. Python AI worker (PDF extraction + OCR) on loopback ──────────────────
# Native runtimes don't ship fastapi/uvicorn (or Tesseract) — probe for them
# instead of burning the 10 s health-wait on a worker that can never boot.
if "${WORKER_PYTHON_BIN:-python3}" -c "import fastapi, uvicorn" >/dev/null 2>&1; then
    echo "[start] Starting AI worker on 127.0.0.1:${WORKER_PORT}..."
    cd "$APP_DIR/mini-services/ai-worker"
    "${WORKER_PYTHON_BIN:-python3}" -m uvicorn app:app \
        --host 127.0.0.1 --port "$WORKER_PORT" &
    WORKER_PID=$!
    cd "$APP_DIR"

    worker_healthy=0
    i=0
    while [ "$i" -lt 50 ]; do
        if python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:${WORKER_PORT}/health', timeout=1)" 2>/dev/null; then
            worker_healthy=1
            break
        fi
        i=$((i + 1))
        sleep 0.2
    done
    if [ "$worker_healthy" = "1" ]; then
        echo "[start] AI worker healthy (PID $WORKER_PID)."
    else
        echo "[start] WARNING: AI worker did not report healthy in time — the app retries lazily on the first PDF/image upload."
    fi
else
    echo "[start] WARNING: python worker deps (fastapi/uvicorn) unavailable — skipping AI worker."
    echo "[start] WARNING: PDF/image extraction degrades at request time; the Docker image ships the full worker."
fi

# ── 6. Next.js standalone server on $PORT (Render injects PORT) ─────────────
# HOSTNAME must be forced to 0.0.0.0: inside Docker the HOSTNAME env holds the
# container id, and the Next server would bind to that instead of all
# interfaces, which can break the platform's health checks and routing.
HOSTNAME=0.0.0.0
export HOSTNAME
if [ -f "$APP_DIR/.next/standalone/server.js" ]; then
    echo "[start] Starting CardMaker on 0.0.0.0:${PORT:-3000}..."
    cd "$APP_DIR/.next/standalone"
    exec node server.js
fi
# Last resort for hosts that never produced the standalone bundle.
echo "[start] standalone bundle missing — falling back to 'next start'"
cd "$APP_DIR"
exec node node_modules/next/dist/bin/next start -p "${PORT:-3000}"
