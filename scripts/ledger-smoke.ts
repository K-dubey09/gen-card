// Smoke test for the data-design v1.2 credit ledger + janitor.
// Run (a fresh SQLite file has no tables until the baseline migration lands):
//   DATABASE_URL=file:/tmp/ledger-test.db npx prisma migrate deploy
//   DATABASE_URL=file:/tmp/ledger-test.db bun run scripts/ledger-smoke.ts
//
// Proves, against a real SQLite DB:
//   1. reserveCredits debits atomically and writes a USAGE row with ref
//   2. refundDeckCredits refunds at most what was reserved (idempotent)
//   3. repeated/over refund attempts cannot double-pay
//   4. the janitor marks stale decks FAILED and refunds their reservation
//   5. a deck that never reserved gets FAILED with no refund

import { PrismaClient } from '@prisma/client'

// Minimal inline copies of the pipeline/janitor logic under test would drift,
// so we import the real modules. bun resolves the @/ alias via tsconfig paths.
import { reserveCredits, refundDeckCredits, generateCardSet } from '@/lib/cards/pipeline'

const db = new PrismaClient()

async function check(name: string, cond: boolean) {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}`)
  if (!cond) process.exitCode = 1
}

async function main() {
  // ── fixture: user + document + deck ──
  const user = await db.user.create({
    data: { email: 'smoke@test.dev', name: 'Smoke', passwordHash: 'x', credits: 100 },
  })
  const doc = await db.document.create({
    data: {
      userId: user.id,
      title: 'Smoke doc',
      sourceType: 'PASTE',
      charCount: 500,
      textContent: 'x'.repeat(500),
    },
  })
  const deck = await db.cardSet.create({
    data: { userId: user.id, documentId: doc.id, title: 'Smoke deck', status: 'PENDING', numCardsRequested: 5 },
  })

  // ── 1. reservation ──
  await reserveCredits(user.id, 5, 'Reserved for 5 card(s) — Smoke deck', deck.id)
  let u = await db.user.findUniqueOrThrow({ where: { id: user.id } })
  await check('reserve 5 → balance 95', u.credits === 95)
  const usage = await db.transaction.findFirst({ where: { userId: user.id, type: 'USAGE', ref: deck.id } })
  await check('USAGE row carries ref=deck.id', usage?.amount === -5)

  // ── 2. partial refund of unused ──
  await refundDeckCredits(user.id, deck.id, 2, 'unused reservation refunded')
  u = await db.user.findUniqueOrThrow({ where: { id: user.id } })
  await check('refund 2 unused → balance 97', u.credits === 97)

  // ── 3. over-refund attempt: ask for 10 more, must be capped by reservation ──
  await refundDeckCredits(user.id, deck.id, 10, 'greedy retry')
  u = await db.user.findUniqueOrThrow({ where: { id: user.id } })
  const refunded = (
    await db.transaction.aggregate({ where: { userId: user.id, type: 'REFUND', ref: deck.id }, _sum: { amount: true } })
  )._sum.amount ?? 0
  await check('greedy retry capped — total refunds = reserved 5 (2 unused + 3 greedy)', u.credits === 100 && refunded === 5)

  // ── 4. janitor: stale deck with reservation → FAILED + refund already maxed ──
  await db.cardSet.update({
    where: { id: deck.id },
    data: { status: 'PROCESSING', updatedAt: new Date(Date.now() - 20 * 60_000) },
  })
  const { reapStaleGenerations } = await import('@/lib/janitor')
  await reapStaleGenerations(true)
  const reaped = await db.cardSet.findUniqueOrThrow({ where: { id: deck.id } })
  u = await db.user.findUniqueOrThrow({ where: { id: user.id } })
  await check('janitor marks stale deck FAILED', reaped.status === 'FAILED')
  await check('janitor refund respects ledger cap (no double-pay)', u.credits === 100)

  // ── 5. fresh unreserved stale deck → FAILED, no refund ──
  const deck2 = await db.cardSet.create({
    data: {
      userId: user.id,
      documentId: doc.id,
      title: 'Never reserved',
      status: 'PENDING',
      numCardsRequested: 3,
      updatedAt: new Date(Date.now() - 20 * 60_000),
    },
  })
  await reapStaleGenerations(true)
  const reaped2 = await db.cardSet.findUniqueOrThrow({ where: { id: deck2.id } })
  u = await db.user.findUniqueOrThrow({ where: { id: user.id } })
  await check('unreserved stale deck → FAILED with no refund', reaped2.status === 'FAILED' && u.credits === 100)

  // ── 6. generateCardSet is a no-op when the deck is not PENDING (atomic claim) ──
  // (uses PROCESSING directly — never touches the LLM, so the test is
  // deterministic and does not consume provider quota)
  const deck3 = await db.cardSet.create({
    data: { userId: user.id, documentId: doc.id, title: 'Already claimed', status: 'PROCESSING', numCardsRequested: 3 },
  })
  await generateCardSet(deck3.id)
  const still = await db.cardSet.findUniqueOrThrow({ where: { id: deck3.id } })
  const usage3 = await db.transaction.count({ where: { userId: user.id, type: 'USAGE', ref: deck3.id } })
  await check('generate refuses non-PENDING deck (claim guard)', still.status === 'PROCESSING' && usage3 === 0)

  // ── cleanup ──
  await db.user.delete({ where: { id: user.id } })
  console.log('Ledger smoke test complete.')
}

main()
  .catch((err) => { console.error('SMOKE ERROR:', err); process.exitCode = 1 })
  .finally(() => db.$disconnect())
