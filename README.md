# CardMaker

Turn any study material into **visual flashcards**. CardMaker is a credit-based study-card generator: paste notes, upload a PDF/TXT file or a photo of handwritten pages, and get structured flashcards with deterministic mind-map visuals, AI illustrations on demand, and phased revision roadmaps.

## Features

- **Multiple sources** — PDF text extraction (pypdfium2), plain text files, OCR for photos of handwritten notes (Tesseract), and direct paste.
- **Structured study cards** — every card has a category, plain-language explanation, 5–7 key points, a one-line summary, an exam-relevance rating (1–5) and a color accent.
- **Mind-map visuals** — each card gets a deterministic server-rendered SVG mind map (same input = byte-identical output), downloadable as `.svg`, plus an optional AI-generated illustration cached on the card.
- **Revision roadmaps** — one click turns a finished deck into a phased study plan with goals, minute budgets, technique tips and the cards assigned to each phase.
- **Credit system** — cards cost credits (1 credit = 1 card). Atomic reservation up front, automatic refund of unused credits when a generation produces fewer cards or fails. Full transaction history.
- **Billing** — Stripe Checkout credit packages with an idempotent webhook (replays are no-ops). Runs in a clearly-communicated "not configured" state without Stripe keys.
- **Admin console** — platform stats, user search, credit grants/deductions (audited as `ADMIN_GRANT` transactions) and role management.
- **Clean SPA architecture** — exactly one page route (`/`); every view is client-side state backed by a REST API.

## Architecture

```
Browser (SPA: src/app/page.tsx + src/components/cardmaker)
   │  fetch('/api/...')  — relative paths, cookie session
   ▼
Next.js 16 App Router (single page + /api route handlers)
   │
   ├── Prisma ORM ──────────► SQLite (db/custom.db; swap to Postgres in prod)
   │     models: User, Session, Document, CardSet, Card, Roadmap, Transaction
   │
   ├── z-ai-web-dev-sdk ────► card generation (chat) + card illustrations (images)
   │     (or Ollama — set LLM_PROVIDER=ollama)
   │
   └── Python AI worker ────► FastAPI on 127.0.0.1:3030
         pypdfium2 (PDF text) + Tesseract (image OCR)
         spawned lazily by the Next.js process; localhost + token auth
```

## Quickstart

```bash
bun install
cp .env.example .env
# generate a session secret:
openssl rand -hex 32   # put it in AUTH_SECRET

bun run db:push            # create/update SQLite schema
bun run scripts/seed.ts    # create admin + demo student (idempotent)
bun run dev                # http://localhost:3000
```

The Python AI worker spawns automatically on first PDF/image upload. To run it manually:

```bash
cd mini-services/ai-worker
pip install -r requirements.txt
bun run dev   # uvicorn on 127.0.0.1:3030
```

Seeded accounts (change the passwords via `.env` before deploying):

| Account | Email | Password | Notes |
| --- | --- | --- | --- |
| Admin | `admin@cardmaker.app` | `ChangeMe123!` | override with `ADMIN_EMAIL` / `ADMIN_PASSWORD` |
| Demo student | `student@cardmaker.app` | `Student123!` | 25 credits |

## Environment variables

| Variable | Required | Description |
| --- | --- | --- |
| `DATABASE_URL` | yes | SQLite URL, e.g. `file:/home/z/my-project/db/custom.db` (use `postgres://…` in production) |
| `AUTH_SECRET` | yes | HS256 signing key for session JWTs — generate with `openssl rand -hex 32` |
| `LLM_PROVIDER` | no | `zai` (default, built-in SDK) or `ollama` |
| `OLLAMA_BASE_URL` | if ollama | e.g. `http://127.0.0.1:11434` |
| `OLLAMA_MODEL` | no | defaults to `gpt-oss:20b` |
| `AI_WORKER_PORT` | no | Python worker port, default `3030` |
| `WORKER_TOKEN` | recommended | Shared secret sent as `X-Worker-Token` to the AI worker |
| `STRIPE_SECRET_KEY` | no | Enables credit purchases (`sk_test_…` / `sk_live_…`) |
| `STRIPE_WEBHOOK_SECRET` | no | Webhook signature verification (`whsec_…`) |
| `ADMIN_EMAIL` | no | Seed script admin email (default `admin@cardmaker.app`) |
| `ADMIN_PASSWORD` | recommended | Seed script admin password (default `ChangeMe123!`) |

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
- Rotate `AUTH_SECRET` regularly; rotating it instantly invalidates all sessions (users just sign in again).
- Move stored content (document text, card AI images) to real blob storage (S3/R2) if you scale beyond SQLite.
- Serve over same-origin HTTPS; the session cookie is `httpOnly`, `sameSite=lax` and `secure` in production.
- Keep the Python AI worker bound to `127.0.0.1` and set `WORKER_TOKEN` so only the Next.js server can call it.

## Security

- **Passwords** hashed with bcrypt (cost 10); never returned by any endpoint.
- **Sessions** are revocable: a JWT in an httpOnly cookie plus a `Session` row verified (and hash-compared) on every request — sign out deletes the row.
- **Ownership checks** on every resource endpoint (404 when the resource belongs to someone else; admins have separate guarded endpoints).
- **Atomic credit reservation** with `updateMany … where credits >= amount` inside a transaction; failures refund automatically with a `REFUND` ledger entry.
- **Idempotent Stripe webhook** — signature verified against the raw body; grants keyed by session id on a unique column.
- **AI worker** is localhost-only with token auth and strict timeouts.
