# CardMaker — single-server production image.
#
# ONE container runs the WHOLE product, so it deploys to one Render web
# service (or any Docker host) as a single unit:
#   - Next.js standalone server (SPA + REST API) listening on $PORT
#   - Python AI worker (FastAPI on loopback): PDF text extraction + OCR
#   - SQLite database file on a mounted data dir (migrations applied on boot)
#
# Render → render.yaml Blueprint / Docker runtime. Locally → docker run.

# ── Stage 1: build the Next.js standalone bundle ─────────────────────────────
FROM node:22-bookworm-slim AS build
WORKDIR /app
ENV NEXT_TELEMETRY_DISABLED=1

COPY package.json package-lock.json ./
RUN npm ci

# The Prisma client must exist BEFORE `next build` type-checks and bundles
# the app (missing generated client = "PrismaClient has no exported member",
# the exact error seen on hosts that skip postinstall scripts, e.g. bun).
COPY prisma ./prisma
RUN npx prisma generate

COPY . .

# Build-time placeholders — real secrets are injected at runtime (Render env
# vars / docker run -e). They are only needed so config modules can load while
# pages are pre-rendered; nothing secret is baked into the image.
ENV DATABASE_URL=file:/tmp/build-placeholder.db \
    AUTH_SECRET=build-placeholder-secret \
    WORKER_TOKEN=build-placeholder-worker-token \
    ADMIN_PASSWORD=build-placeholder-admin
RUN npm run build

# ── Stage 2: runtime — Node app + Python AI worker in one container ──────────
FROM node:22-bookworm-slim AS runtime
ENV NODE_ENV=production \
    NEXT_TELEMETRY_DISABLED=1 \
    PYTHONUNBUFFERED=1 \
    PORT=3000 \
    AI_WORKER_PORT=3030 \
    WORKER_PYTHON_BIN=/opt/worker-venv/bin/python \
    WORKER_DIR=/app/mini-services/ai-worker \
    DATABASE_URL=file:/var/data/cardmaker/app.db
WORKDIR /app

# Python AI worker runtime: pypdfium2 (PDF text) + Tesseract (OCR).
# Isolated venv because Debian's system python is externally managed (PEP 668).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        python3 python3-venv tesseract-ocr gosu ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && python3 -m venv /opt/worker-venv

COPY mini-services/ai-worker/requirements.txt /tmp/worker-requirements.txt
RUN /opt/worker-venv/bin/pip install --no-cache-dir -r /tmp/worker-requirements.txt \
    && rm /tmp/worker-requirements.txt

# Next.js standalone server (bundles the traced node_modules incl. the
# generated Prisma client + query engine).
COPY --from=build /app/.next/standalone /app/.next/standalone
COPY --from=build /app/.next/static /app/.next/static
COPY --from=build /app/public /app/public

# Prisma schema + baseline migrations (applied at boot by start.sh),
# the seed script and the AI worker source (spawned on loopback).
COPY prisma /app/prisma
COPY scripts/seed.mjs /app/scripts/seed.mjs
COPY mini-services/ai-worker /app/mini-services/ai-worker
COPY start.sh /app/start.sh

# Prisma CLI (migrate deploy) + @prisma/client + bcryptjs for the seed script.
# This is the "ops" node_modules; the server uses the standalone bundle's own.
COPY package.json package-lock.json /app/
RUN npm ci --omit=dev \
    && npx prisma generate \
    && npm cache clean --force \
    && groupadd -r cardmaker \
    && useradd -r -g cardmaker -d /app cardmaker \
    && chmod 0755 /app/start.sh \
    && mkdir -p /var/data/cardmaker /tmp/cardmaker-data

# Runs migrations + seed, boots the AI worker, then exec's the Next.js server.
# Started as root only so the persistent-disk mount can be chowned; the app
# itself drops to the unprivileged `cardmaker` user (see start.sh).
CMD ["/app/start.sh"]
