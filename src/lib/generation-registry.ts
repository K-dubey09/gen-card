import { ApiError } from '@/lib/api'
import { APP } from '@/lib/config'

// ─────────────────────────────────────────────────────────────────────────────
// In-process in-flight generation registry (data-design v1.2).
//
// The DB-level in-flight check (counting recent PENDING/PROCESSING rows) has
// a count-then-create race: two clicks fired in the same second both observe
// one running job and both pass. This registry closes that race for the
// single-process deployment: claim + capacity check happen synchronously on
// the Node event loop, so they are atomic with respect to every other
// request.
//
// Entries self-heal: any claim older than the in-flight window is swept on
// the next claim, so a lost release (process crash between claim and job
// start) can never wedge a user's generation quota permanently.
// ─────────────────────────────────────────────────────────────────────────────

// userId → (cardSetId → startedAt)
const inflight = new Map<string, Map<string, number>>()

function sweep(now: number): void {
  for (const [userId, decks] of inflight) {
    for (const [deckId, startedAt] of decks) {
      if (now - startedAt > APP.inFlightWindowMs) decks.delete(deckId)
    }
    if (decks.size === 0) inflight.delete(userId)
  }
}

/**
 * Reserve a concurrency slot for a generation. Throws 429 when the user
 * already has APP.maxInFlightGenerations jobs running. Must be paired with
 * releaseGeneration() (in a finally) once the deck reaches a terminal state.
 */
export function claimGeneration(userId: string, cardSetId: string): void {
  const now = Date.now()
  sweep(now)

  const decks = inflight.get(userId) ?? new Map<string, number>()
  if (decks.size >= APP.maxInFlightGenerations) {
    throw new ApiError(
      429,
      `You already have ${decks.size} generation(s) running — wait for them to finish`
    )
  }
  decks.set(cardSetId, now)
  inflight.set(userId, decks)
}

/** Free the slot reserved by claimGeneration. Safe to call twice. */
export function releaseGeneration(userId: string, cardSetId: string): void {
  const decks = inflight.get(userId)
  if (!decks) return
  decks.delete(cardSetId)
  if (decks.size === 0) inflight.delete(userId)
}
