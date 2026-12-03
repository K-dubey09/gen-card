import { db } from '@/lib/db'
import { APP } from '@/lib/config'
import { refundDeckCredits } from '@/lib/cards/pipeline'

// ─────────────────────────────────────────────────────────────────────────────
// The janitor — durability net for interrupted generations (data-design v1.2).
//
// A generation runs inside after(), outside the request lifecycle. If the
// process crashes or restarts mid-run, the deck row stays PENDING/PROCESSING
// forever and — worse — credits already reserved for it stay spent with
// nothing to show. The janitor reconciles that state:
//
//   1. finds decks stuck in PENDING/PROCESSING beyond the in-flight window
//   2. claims them atomically (updateMany guards against racing a live job)
//   3. marks them FAILED with an actionable message
//   4. refunds whatever their ledger shows was actually reserved, using the
//      same idempotent refundDeckCredits the pipeline itself uses — so the
//      total refunded per deck can never exceed the reservation, even if a
//      zombie pipeline wakes up and refunds too.
//
// Call sites: the generate route (before its in-flight count) and the
// cardsets list endpoint. Runs at most once per minute; every query is
// indexed (status + updatedAt).
// ─────────────────────────────────────────────────────────────────────────────

const INTERRUPTED_MESSAGE =
  'Generation was interrupted before it finished — any reserved credits were refunded automatically. Please try again.'

let lastRun = 0

export async function reapStaleGenerations(force = false): Promise<void> {
  const now = Date.now()
  // At most one sweep per minute across all call sites (force bypasses the
  // throttle — used by tests and operator tooling).
  if (!force && now - lastRun < 60_000) return
  lastRun = now

  const threshold = new Date(now - APP.inFlightWindowMs)

  let stale: Array<{ id: string; userId: string }>
  try {
    stale = await db.cardSet.findMany({
      where: {
        status: { in: ['PENDING', 'PROCESSING'] },
        updatedAt: { lt: threshold },
      },
      select: { id: true, userId: true },
      take: 25,
    })
  } catch (err) {
    console.error('[janitor] stale-deck query failed:', err)
    return
  }

  for (const deck of stale) {
    // Atomic claim: only succeed if the deck is still stale and unfinished.
    // A live pipeline would have bumped updatedAt, so a racing reaper and a
    // live job cannot both act on the same deck.
    const claimed = await db.cardSet
      .updateMany({
        where: {
          id: deck.id,
          status: { in: ['PENDING', 'PROCESSING'] },
          updatedAt: { lt: threshold },
        },
        data: { status: 'FAILED', error: INTERRUPTED_MESSAGE },
      })
      .catch(() => ({ count: 0 }))
    if (claimed.count === 0) continue

    // Refund exactly what the ledger says is still locked for this deck.
    // Passing MAX_SAFE_INTEGER as the target means "everything reserved",
    // while the ledger math inside refundDeckCredits caps it at the actual
    // reservation minus anything already refunded.
    try {
      await refundDeckCredits(
        deck.userId,
        deck.id,
        Number.MAX_SAFE_INTEGER,
        'interrupted generation'
      )
    } catch (err) {
      console.error(`[janitor] refund for deck ${deck.id} failed:`, err)
    }
  }
}
