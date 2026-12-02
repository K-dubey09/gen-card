import { db } from '@/lib/db'
import { ApiError } from '@/lib/api'
import { APP, CARD_COLORS } from '@/lib/config'
import { chatJSON, providerLabel } from '@/lib/llm'
import {
  CARD_SYSTEM_PROMPT,
  CONCEPTS_SYSTEM_PROMPT,
  buildCardsUserPrompt,
  buildConceptsUserPrompt,
} from '@/lib/llm/prompts'
import {
  llmCardsEnvelopeSchema,
  sanitizeCard,
  sanitizeConcepts,
  titleKey,
  type SanitizedCard,
  type VisualBrief,
} from '@/lib/cards/schema'
import { renderMindMapSvg } from '@/lib/mindmap/renderer'

// ─────────────────────────────────────────────────────────────────────────────
// Card generation pipeline: chunking → LLM per chunk → sanitize → dedupe →
// deterministic SVG → persist. Credits use the reservation pattern:
// reserve target cost atomically up front, refund the unused difference.
// Every reservation/refund row carries `ref = cardSetId`, so refund math is
// reconciled from indexed ledger sums — never from free-text matching.
// The job itself claims the deck atomically (PENDING → PROCESSING), runs
// under a hard wall-clock deadline, and any interruption refunds credits.
// ─────────────────────────────────────────────────────────────────────────────

export function chunkText(text: string): string[] {
  const size = APP.chunkChars
  const paragraphs = text.split(/\n{2,}/).map((p) => p.trim()).filter(Boolean)

  const pieces: string[] = []
  for (const p of paragraphs) {
    if (p.length <= size * 1.6) {
      pieces.push(p)
      continue
    }
    // Split huge paragraphs at sentence boundaries.
    const sentences = p.replace(/\s+/g, ' ').split(/(?<=[.!?])\s+/)
    let cur = ''
    for (const s of sentences) {
      if ((cur + ' ' + s).trim().length > size && cur) {
        pieces.push(cur.trim())
        cur = s
      } else {
        cur = (cur + ' ' + s).trim()
      }
    }
    if (cur.trim()) pieces.push(cur.trim())
  }

  // Merge tiny trailing pieces forward.
  const chunks: string[] = []
  for (const piece of pieces) {
    if (chunks.length > 0 && piece.length < 120) {
      chunks[chunks.length - 1] += '\n\n' + piece
    } else {
      chunks.push(piece)
    }
  }

  if (chunks.length <= APP.maxChunks) return chunks

  // Sample evenly across the document so long docs stay fully represented.
  const picked: string[] = []
  for (let i = 0; i < APP.maxChunks; i++) {
    const idx = Math.round((i * (chunks.length - 1)) / (APP.maxChunks - 1))
    picked.push(chunks[idx])
  }
  return picked
}

export function planCardsPerChunk(total: number, chunkCount: number): number[] {
  const base = Math.floor(total / chunkCount)
  const remainder = total % chunkCount
  return Array.from({ length: chunkCount }, (_, i) => base + (i < remainder ? 1 : 0))
}

// ── Credits (atomic reservation) ─────────────────────────────────────────────

export async function reserveCredits(
  userId: string,
  amount: number,
  description: string,
  ref?: string
) {
  return db.$transaction(async (tx) => {
    const res = await tx.user.updateMany({
      where: { id: userId, credits: { gte: amount } },
      data: { credits: { decrement: amount } },
    })
    if (res.count === 0) {
      throw new ApiError(402, `Not enough credits — this needs ${amount}, top up to continue`)
    }
    const user = await tx.user.findUniqueOrThrow({ where: { id: userId } })
    await tx.transaction.create({
      data: { userId, type: 'USAGE', amount: -amount, balanceAfter: user.credits, description, ref },
    })
    return user.credits
  })
}

export async function refundCredits(
  userId: string,
  amount: number,
  description: string,
  ref?: string
) {
  if (amount <= 0) return
  await db.$transaction(async (tx) => {
    const user = await tx.user.update({
      where: { id: userId },
      data: { credits: { increment: amount } },
    })
    await tx.transaction.create({
      data: { userId, type: 'REFUND', amount, balanceAfter: user.credits, description, ref },
    })
  })
}

/**
 * Idempotent deck refund (audit N-M4 + data-design v1.2). Reconciles against
 * the indexed ledger: the total refunded for one deck can never exceed what
 * was actually reserved for it (the deck's USAGE rows carry ref = cardSetId),
 * no matter how many times this runs or who calls it (pipeline failure path,
 * partial-refund path, janitor).
 *
 * Concurrency: the ledger check + refund insert are serialized per deck with
 * an in-process lock (same single-instance assumption as the rate limiter).
 * Without it, the pipeline's catch path and the janitor could refund the same
 * deck simultaneously — both would read identical "already refunded" sums
 * before either writes a REFUND row, and both would pay out. The lock makes
 * read-then-refund sequential, so the reconciliation stays exact.
 */
const deckRefundLocks = new Map<string, Promise<unknown>>()

export async function refundDeckCredits(
  userId: string,
  cardSetId: string,
  targetRefund: number,
  reason: string
) {
  const job = (deckRefundLocks.get(cardSetId) ?? Promise.resolve())
    .catch(() => {})
    .then(async () => {
      const [priorUsage, priorRefund] = await Promise.all([
        db.transaction.aggregate({
          where: { userId, type: 'USAGE', ref: cardSetId },
          _sum: { amount: true },
        }),
        db.transaction.aggregate({
          where: { userId, type: 'REFUND', ref: cardSetId },
          _sum: { amount: true },
        }),
      ])
      const reserved = -(priorUsage._sum.amount ?? 0)
      const already = priorRefund._sum.amount ?? 0
      const remaining = Math.min(targetRefund, reserved - already)
      if (remaining > 0) {
        await refundCredits(userId, remaining, `Refund deck ${cardSetId} — ${reason}`, cardSetId)
      }
    })
  deckRefundLocks.set(cardSetId, job)
  try {
    await job
  } finally {
    if (deckRefundLocks.get(cardSetId) === job) deckRefundLocks.delete(cardSetId)
  }
}

// ── Offline demo fallback (never used when a real provider responds) ─────────

function buildMockCards(chunk: string, n: number): SanitizedCard[] {
  const sentences = chunk
    .replace(/\s+/g, ' ')
    .split(/(?<=[.!?])\s+/)
    .filter((s) => s.length >= 40 && s.length <= 400)
  const cards: SanitizedCard[] = []
  if (sentences.length === 0) return cards
  const step = Math.max(1, Math.floor(sentences.length / n))
  for (let i = 0; cards.length < n && i < sentences.length; i += step) {
    const s = sentences[i]
    const next = sentences[i + 1] || ''
    const words = s.split(' ')
    const title = words.slice(0, Math.min(7, words.length)).join(' ').replace(/[,;:.!?]+$/, '')
    const keyPoints = [s, next]
      .flatMap((t) => t.split(/(?<=[.!?])\s+/))
      .map((t) => t.split(' ').slice(0, 13).join(' '))
      .filter((t) => t.length > 8)
      .slice(0, 5)
    cards.push({
      title,
      category: 'Concept',
      explanation: (s + ' ' + next).slice(0, 600),
      keyPoints,
      summary: words.slice(0, 18).join(' '),
      importance: 3,
      color: CARD_COLORS[cards.length % CARD_COLORS.length],
      visualBrief: {
        central: words.slice(0, 3).join(' '),
        branches: keyPoints.slice(0, 4).map((k) => ({
          label: k.split(' ').slice(0, 3).join(' '),
          children: [],
        })),
      },
    })
  }
  return cards
}

// ── Main orchestration ───────────────────────────────────────────────────────

/** Thrown when the generation exceeds APP.generationDeadlineMs. */
export class GenerationDeadlineError extends Error {}

export async function generateCardSet(cardSetId: string): Promise<void> {
  const cardSet = await db.cardSet.findUnique({
    where: { id: cardSetId },
    include: { document: true },
  })
  if (!cardSet) return
  if (!cardSet.document) {
    await db.cardSet
      .updateMany({
        where: { id: cardSetId, status: { in: ['PENDING', 'PROCESSING'] } },
        data: { status: 'FAILED', error: 'Source document is missing' },
      })
      .catch(() => {})
    return
  }

  // Atomic job claim (data-design v1.2): exactly one executor can move the
  // deck out of PENDING. A second dispatch (double invocation, retry after a
  // crash race) sees count 0 and returns without touching credits.
  const claim = await db.cardSet.updateMany({
    where: { id: cardSetId, status: 'PENDING' },
    data: { status: 'PROCESSING' },
  })
  if (claim.count === 0) return

  const target = Math.min(
    APP.maxCardsPerGeneration,
    Math.max(1, cardSet.numCardsRequested)
  )
  const costPerCard = APP.creditsPerCard
  const reserveCost = target * costPerCard

  // Fast balance check for a clean failure before any work.
  const owner = await db.user.findUnique({ where: { id: cardSet.userId } })
  if (!owner || owner.credits < reserveCost) {
    await db.cardSet
      .update({
        where: { id: cardSetId },
        data: {
          status: 'FAILED',
          error: `Not enough credits — this generation needs ${reserveCost}`,
        },
      })
      .catch(() => {})
    return
  }

  await reserveCredits(
    cardSet.userId,
    reserveCost,
    `Reserved for ${target} card(s) — ${cardSet.title}`,
    cardSetId
  )

  // Hard wall-clock deadline for the whole run (data-design v1.2): a hung
  // LLM provider can never hold reserved credits hostage indefinitely. The
  // workers check between jobs, the whole card phase is raced, and the catch
  // path below refunds whatever was reserved.
  const deadline = Date.now() + APP.generationDeadlineMs
  const checkDeadline = () => {
    if (Date.now() > deadline) {
      throw new GenerationDeadlineError(
        'Generation timed out — the AI service was too slow'
      )
    }
  }

  try {
    const text = cardSet.document.textContent
    if (!text || text.trim().length < 40) {
      throw new Error('The document text is too short to generate cards')
    }
    const chunks = chunkText(text)
    const plan = planCardsPerChunk(target, chunks.length)
    const title = cardSet.document.title

    // Two-phase generation:
    //   Phase 1 — one cheap "outline" call per chunk lists the distinct
    //   concepts worth one card each (guarantees card diversity).
    //   Phase 2 — one LLM call per concept slot, run with bounded
    //   concurrency; failures isolate to a single card.
    interface Job {
      chunkIndex: number
      concept?: string
    }
    const jobs: Job[] = []
    const avoid: string[] = []
    for (let i = 0; i < chunks.length; i++) {
      const want = Math.min(plan[i], target - jobs.length)
      if (want <= 0) continue
      checkDeadline()
      let concepts: string[] = []
      try {
        const raw = await chatJSON(
          CONCEPTS_SYSTEM_PROMPT,
          buildConceptsUserPrompt({
            numCards: want,
            chunkIndex: i,
            chunkCount: chunks.length,
            chunk: chunks[i],
          }),
          { retries: 2 }
        )
        concepts = sanitizeConcepts(raw, want)
      } catch (err) {
        console.warn(
          `[pipeline] concept outline for chunk ${i + 1}/${chunks.length} failed:`,
          err instanceof Error ? err.message : err
        )
      }
      for (const concept of concepts) {
        if (jobs.length >= target) break
        jobs.push({ chunkIndex: i, concept })
      }
      // Outline failed or listed too few concepts — fill with generic slots.
      while (jobs.length < Math.min(target, jobs.length + (want - concepts.length))) {
        jobs.push({ chunkIndex: i })
      }
    }

    const results: (SanitizedCard | null)[] = new Array(jobs.length).fill(null)
    let cursor = 0

    const llmCardLoose = llmCardsEnvelopeSchema
    const worker = async () => {
      while (cursor < jobs.length) {
        checkDeadline()
        const idx = cursor++
        const job = jobs[idx]
        try {
          const raw = await chatJSON(
            CARD_SYSTEM_PROMPT,
            buildCardsUserPrompt({
              numCards: 1,
              chunkIndex: job.chunkIndex,
              chunkCount: chunks.length,
              documentTitle: title,
              chunk: chunks[job.chunkIndex],
              concept: job.concept,
              avoidTitles: avoid.slice(-8),
            }),
            { retries: 2 }
          )
          // Accept either {"cards":[...]} or a bare card object.
          const asEnvelope = llmCardLoose.safeParse(raw)
          const rawCards: unknown[] =
            asEnvelope.success && Array.isArray(asEnvelope.data.cards)
              ? asEnvelope.data.cards
              : raw && typeof raw === 'object' &&
                  (('title' in (raw as object)) || ('explanation' in (raw as object)))
                ? [raw]
                : []
          const sanitized = rawCards
            .map((c) => sanitizeCard(c))
            .filter((c): c is SanitizedCard => c !== null)
          results[idx] = sanitized[0] ?? null
          if (sanitized[0]) avoid.push(sanitized[0].title)
        } catch (err) {
          console.warn(
            `[pipeline] card slot ${idx + 1}/${jobs.length} failed:`,
            err instanceof Error ? err.message : err
          )
        }
      }
    }
    // Run the workers under the wall-clock deadline: whichever happens first
    // (all jobs done or the timer firing) wins the race; the timer is always
    // cleared so it can never fire after completion.
    const work = Promise.all(
      Array.from({ length: Math.min(2, Math.max(1, jobs.length)) }, () => worker())
    )
    let deadlineTimer: ReturnType<typeof setTimeout> | undefined
    const deadlineRace = new Promise<never>((_, reject) => {
      deadlineTimer = setTimeout(
        () =>
          reject(
            new GenerationDeadlineError(
              'Generation timed out — the AI service was too slow'
            )
          ),
        Math.max(1_000, deadline - Date.now())
      )
      deadlineTimer.unref?.()
    })
    try {
      await Promise.race([work, deadlineRace])
    } finally {
      clearTimeout(deadlineTimer)
    }

    const cards: SanitizedCard[] = []
    const seen = new Set<string>()
    for (const card of results) {
      if (!card || cards.length >= target) continue
      const key = titleKey(card.title)
      if (key && seen.has(key)) continue
      seen.add(key)
      cards.push(card)
    }

    let usedFallback = false
    if (cards.length === 0) {
      if (process.env.LLM_MOCK_FALLBACK === '0') {
        throw new Error('Card generation failed — the AI engine did not return usable cards')
      }
      usedFallback = true
      console.warn('[pipeline] all card slots failed — using offline demo fallback')
      cards.push(...buildMockCards(chunks.join('\n\n'), target))
    }

    // Audit N-M4(1): demo/placeholder decks are FREE. The user paid for real
    // AI-generated cards — silently billing real credits for offline mock
    // content was unfair and opaque. A fallback deck costs 0 credits.
    const actualCost = usedFallback ? 0 : cards.length * costPerCard
    const unused = reserveCost - actualCost
    if (unused > 0) {
      await refundDeckCredits(
        cardSet.userId,
        cardSetId,
        unused,
        'unused reservation refunded'
      )
    }

    await db.$transaction(async (tx) => {
      let order = 0
      for (const card of cards) {
        const brief: VisualBrief = card.visualBrief
        await tx.card.create({
          data: {
            cardSetId,
            order: order++,
            title: card.title,
            category: card.category,
            explanation: card.explanation,
            keyPoints: card.keyPoints,
            summary: card.summary,
            importance: card.importance,
            color: card.color,
            visualBrief: brief,
            svg: renderMindMapSvg(brief, card.color),
          },
        })
      }
      await tx.cardSet.update({
        where: { id: cardSetId },
        data: {
          status: 'READY',
          cardsGenerated: cards.length,
          creditsUsed: actualCost,
          model: usedFallback ? 'demo-fallback' : providerLabel(),
          error: null,
        },
      })
    })
  } catch (err) {
    const message =
      err instanceof GenerationDeadlineError
        ? err.message
        : err instanceof Error
          ? err.message
          : 'Card generation failed'
    // Audit N-M4(2): idempotent full refund — the ledger reconciliation inside
    // refundDeckCredits subtracts anything an earlier partial refund already
    // returned for this deck, so the total can never exceed what was reserved.
    await refundDeckCredits(
      cardSet.userId,
      cardSetId,
      reserveCost,
      'generation failed — full refund'
    ).catch((refundErr: unknown) => {
      console.error('[pipeline] refund after failure failed:', refundErr)
    })
    // The deck row may have been deleted mid-generation — never let this
    // housekeeping failure escape into the after() background job.
    await db.cardSet
      .update({
        where: { id: cardSetId },
        data: { status: 'FAILED', error: message },
      })
      .catch(() => {})
  }
}
