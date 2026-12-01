# CardMaker

Turn any study material into **visual flashcards**. CardMaker is a credit-based study-card generator: paste notes, upload a PDF/TXT file or a photo of handwritten pages, and get structured flashcards with deterministic mind-map visuals, AI illustrations on demand, and phased revision roadmaps.

## Features

- **Multiple sources** — PDF text extraction (pypdfium2), plain text files, OCR for photos of handwritten notes (Tesseract), and direct paste.
- **Structured study cards** — every card has a category, plain-language explanation, 5–7 key points, a one-line summary, an exam-relevance rating (1–5) and a color accent.
- **Mind-map visuals** — each card gets a deterministic server-rendered SVG mind map (same input = byte-identical output), downloadable as `.svg`, plus an optional AI-generated illustration cached on the card.
- **Revision roadmaps** — one click turns a finished deck into a phased study plan with goals, minute budgets, technique tips and the cards assigned to each phase.
- **Credit system** — cards cost credits (1 credit = 1 card). Atomic reservation up front, automatic refund of unused credits when a generation produces fewer cards or fails. Full transaction history. Offline demo-fallback decks are always free and clearly marked (`model=demo-fallback`).
- **Billing** — Stripe Checkout credit packages with an idempotent webhook (replays are no-ops). Runs in a clearly-communicated "not configured" state without Stripe keys.
- **Admin console** — platform stats, user search, credit grants/deductions (audited as `ADMIN_GRANT` transactions) and role management. Role changes revoke the target user's sessions.
- **Self-service account management** — change password from the account menu (all other devices are signed out automatically on success).
- **Interrupted-generation recovery** — a hard 10-minute wall-clock deadline bounds every generation; a janitor reconciles decks orphaned by a crash/restart (marked FAILED with their reserved credits automatically refunded via the ledger).
- **Clean SPA architecture** — exactly one page route (`/`); every view is client-side state backed by a REST API.

## Architecture

```
Browser (SPA: src/app/page.tsx + src/components/cardmaker)
   │  fetch('/api/...')  — relative paths, cookie session
   ▼
Next.js 16 App Router (single page + /api route handlers)
   │
   ├── Prisma ORM ──────────► SQLite (keep the DB file OUTSIDE the repo; swap to Postgres in prod)
   │     models: User, Session, Document, CardSet, Card, Roadmap, Transaction
   │
   ├── z-ai-web-dev-sdk ────► card generation (chat) + card illustrations (images)
   │     (or Ollama — set LLM_PROVIDER=ollama)
   │
   └── Python AI worker ────► FastAPI on 127.0.0.1:3030
         pypdfium2 (PDF text) + Tesseract (image OCR)
         spawned lazily by the Next.js process; localhost + REQUIRED token auth
```

## Quickstart

```bash
bun install
cp .env.example .env
# generate the two required secrets:
openssl rand -hex 32   # → AUTH_SECRET
openssl rand -hex 24   # → WORKER_TOKEN (same value used by the AI worker)
# set ADMIN_PASSWORD in .env — the seed script refuses to run without it

bun run db:push            # create/update SQLite schema
bun run scripts/seed.ts    # create admin (+ demo student if STUDENT_PASSWORD is set)
bun run dev                # http://localhost:3000
```

> **No default passwords exist.** Accounts are created only from the passwords you put in `.env`, and re-running the seed never overwrites an existing account's password or role.

The Python AI worker spawns automatically on first PDF/image upload. To run it manually:

```bash
cd mini-services/ai-worker
pip install -r requirements.txt
bun run dev   # uvicorn on 127.0.0.1:3030 (requires WORKER_TOKEN in the environment)
```

## Environment variables

| Variable | Required | Description |
| --- | --- | --- |
| `DATABASE_URL` | yes | SQLite URL — keep the file **outside the repo**, e.g. `file:../cardmaker-data/app.db` (use `postgres://…` in production) |
| `AUTH_SECRET` | yes | HS256 signing key for session JWTs — generate with `openssl rand -hex 32` |
| `ADMIN_PASSWORD` | yes (seed) | Seed script admin password — no default exists |
| `ADMIN_EMAIL` | no | Seed script admin email (default `admin@cardmaker.app`) |
| `STUDENT_PASSWORD` | no | Seed script demo-student password (account only created when set) |
| `WORKER_TOKEN` | yes | Shared secret sent as `X-Worker-Token` to the AI worker — both sides must have the same value; the worker refuses requests without it |
| `APP_PUBLIC_ORIGIN` | recommended | Public origin (e.g. `https://your-domain.com`) used for Stripe success/cancel URLs — overrides `Host`/`X-Forwarded-*` headers |
| `LLM_PROVIDER` | no | `zai` (default, built-in SDK) or `ollama` |
| `OLLAMA_BASE_URL` | if ollama | e.g. `http://127.0.0.1:11434` |
| `OLLAMA_MODEL` | no | defaults to `gpt-oss:20b` |
| `AI_WORKER_PORT` | no | Python worker port, default `3030` |
| `STRIPE_SECRET_KEY` | no | Enables credit purchases (`sk_test_…` / `sk_live_…`) |
| `STRIPE_WEBHOOK_SECRET` | no | Webhook signature verification (`whsec_…`) |
| `FORCE_INSECURE_COOKIE` | no | Dev-only escape hatch to disable the `secure` cookie flag — never set in production |

## Stripe setup

1. Create the credit products/prices in the Stripe dashboard (or rely on the built-in packages: Starter $5/50, Standard $12/150, Pro $25/400 — prices are created per-checkout).
2. Set `STRIPE_SECRET_KEY` and create a webhook endpoint pointing to `https://your-domain/api/payments/webhook`.
3. Subscribe the endpoint to the **`checkout.session.completed`** event and copy the signing secret into `STRIPE_WEBHOOK_SECRET`.
4. Credits are granted from checkout **metadata** (`userId`, `credits`, `packageId`) — never from client input — and each grant records the Stripe session id on a unique column, so webhook replays and concurrent deliveries cannot double-grant.

## Switching to Ollama

```env
LLM_PROVIDER=ollama
OLLAMA_BASE_URL=http://127.0.0.1:11434
OLLAMA_MODEL=gpt-oss:20b
```

Card generation runs JSON-mode prompts against `/api/chat` with retries. The image-generation feature (AI illustrations) uses the built-in SDK regardless of provider.

## Production notes

- Swap the Prisma datasource from `sqlite` to `postgres` and run `bunx prisma generate && bun run db:push` (or migrations). No application code changes needed.
- **Schema changes** are applied with `bun run db:push` (this repo has no migration history — `db:push` is idempotent for additive changes like the v1.2 `Transaction.ref` / `Session.expiresAt index` columns).
- Rotate `AUTH_SECRET` regularly; rotating it instantly invalidates all sessions (users just sign in again).
- Move stored content (document text, card AI images) to real blob storage (S3/R2) if you scale beyond SQLite.
- Serve over same-origin HTTPS behind the provided Caddyfile (it sets HSTS, `nosniff`, `frame-deny`, referrer-policy and a 25 MB request-body cap).
- Keep the Python AI worker bound to `127.0.0.1` with `WORKER_TOKEN` set — it fails closed without it.

## Operations runbook

**Interrupted generations.** A deck that crashes mid-run (process restart, deploy) is closed out automatically: the janitor runs at most once per minute from the deck-list and generate endpoints, marks any `PENDING`/`PROCESSING` deck older than the 15-minute in-flight window as `FAILED`, and refunds exactly what its ledger shows was reserved (idempotent — a deck can never be refunded more than it cost). No manual action needed.

**Stripe refunds.** Issuing a refund in the Stripe dashboard does **not** deduct credits automatically. After refunding a payment, deduct the matching credits through Admin console (audited as `ADMIN_GRANT`) so the balance stays honest.

**Webhook deliveries.** The webhook acks an event once credits are granted (or if the buyer account no longer exists, which is logged as an error and acked to avoid a poison retry loop). Any other failure returns 5xx and Stripe retries with backoff — monitor the Stripe dashboard delivery log for gaps.

**Health checks.** `GET /api/health` runs a real `SELECT 1` against the database and returns `503 { ok: false }` when the database is unreachable — point your uptime monitor at it.

**Scaling the rate limiter.** Rate limits and the in-flight generation cap are in-process (single-instance deployment). If you ever run multiple instances, move `src/lib/rate-limit.ts` and `src/lib/generation-registry.ts` to a Redis-backed implementation — the call sites do not change.

## Security

- **Passwords** hashed with bcrypt (cost 10); never returned by any endpoint. Sign-up enforces complexity (8+ chars, upper/lower/digit), a local default-password denylist and a HaveIBeenPwned breach check (k-anonymity — only a 5-char hash prefix leaves the server; fails open offline). Disposable email domains are blocked. Password change revokes every other session.
- **No default credentials anywhere** — the seed script requires `ADMIN_PASSWORD` and never modifies existing accounts.
- **Sessions** are revocable: a JWT in an httpOnly cookie (7-day TTL) plus a `Session` row verified (and hash-compared) on every request. `POST /api/auth/logout-all` revokes every device; admin role changes revoke the target's sessions.
- **Rate limiting** on auth (5 login attempts/min/IP + hourly ceiling, 3 signups/hour/IP), generation (10/hour/user), roadmaps (10/hour/user) and AI images (30/day/user).
- **Quotas** — 50 documents and 200 decks per user, max 2 concurrent generations, clamped page sizes on every listing, 1 MB JSON bodies and a 25 MB upload/proxy body cap.
- **Ownership checks** on every resource endpoint (404 when the resource belongs to someone else; admins have separate guarded endpoints).
- **Atomic credit reservation** with `updateMany … where credits >= amount` inside a transaction; every reservation/refund carries an indexed `ref` (the deck id) so refunds are reconciled from ledger sums — deck-keyed, idempotent, and incapable of double-refunding. Demo-fallback decks are free. Seeded accounts get a `SEED` ledger row so every credit movement is traceable.
- **Idempotent Stripe webhook** — signature verified against the raw body; grants keyed by session id on a unique column; checkout origins allowlisted via `APP_PUBLIC_ORIGIN`.
- **AI worker** is localhost-only with *required* token auth (fails closed) and strict timeouts.
- **Info hygiene** — unexpected API errors return a generic 500 (details only in server logs); `/api/health` exposes nothing beyond `ok` to non-admins; generated card text is link/phone/email-stripped and LLM material is fenced as untrusted data.
- **Security headers** — CSP, HSTS, `X-Frame-Options: DENY`, `nosniff`, referrer/permissions policy set in `next.config.ts` and the Caddyfile.
- **Dependency hygiene** — Dependabot configured for npm, the AI worker and GitHub Actions; unused scaffold dependencies removed.
