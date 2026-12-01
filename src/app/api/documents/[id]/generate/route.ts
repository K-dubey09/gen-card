import { z } from 'zod'
import { after } from 'next/server'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'
import { providerLabel } from '@/lib/llm'
import { generateCardSet } from '@/lib/cards/pipeline'
import { rateLimitGenerate } from '@/lib/rate-limit'
import { claimGeneration, releaseGeneration } from '@/lib/generation-registry'
import { reapStaleGenerations } from '@/lib/janitor'

const generateSchema = z.object({
  numCards: z.number().int('numCards must be an integer').optional(),
})

// POST /api/documents/:id/generate — reserve a deck and generate cards async.
export const POST = handle(
  async (req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()
    // LLM cost control (audit N-H2): 10 generations per user per hour.
    rateLimitGenerate(user)
    const body = await parseBody(req, generateSchema)

    const numCards = Math.min(
      APP.maxCardsPerGeneration,
      Math.max(APP.minCardsPerGeneration, Math.round(body.numCards ?? 8))
    )

    const document = await db.document.findFirst({
      where: { id, userId: user.id },
      select: { id: true, title: true },
    })
    if (!document) throw new ApiError(404, 'Document not found')

    // Durability net (data-design v1.2): before counting in-flight jobs,
    // close out crashed ones (mark FAILED + refund their reservations). This
    // keeps the quota honest and credits untangled after a restart.
    await reapStaleGenerations()

    // Deck quota + in-flight cap (audit N-M3): bound total decks per user and
    // prevent parallel-generation farming. Only recent PENDING/PROCESSING
    // rows count — older ones are crashed leftovers, not active jobs.
    const [deckCount, inflight] = await Promise.all([
      db.cardSet.count({ where: { userId: user.id } }),
      db.cardSet.count({
        where: {
          userId: user.id,
          status: { in: ['PENDING', 'PROCESSING'] },
          createdAt: { gte: new Date(Date.now() - APP.inFlightWindowMs) },
        },
      }),
    ])
    if (deckCount >= APP.maxCardSetsPerUser) {
      throw new ApiError(
        403,
        `Deck limit reached (${APP.maxCardSetsPerUser}) — delete an old deck first`
      )
    }
    if (inflight >= APP.maxInFlightGenerations) {
      throw new ApiError(
        429,
        `You already have ${inflight} generation(s) running — wait for them to finish`
      )
    }

    const cost = numCards * APP.creditsPerCard
    if (user.credits < cost) {
      throw new ApiError(402, `Not enough credits — this needs ${cost} credits`)
    }

    const cardSet = await db.cardSet.create({
      data: {
        userId: user.id,
        documentId: document.id,
        title: document.title,
        status: 'PENDING',
        numCardsRequested: numCards,
        model: providerLabel(),
      },
      select: { id: true, status: true },
    })

    // In-process concurrency claim (data-design v1.2): closes the
    // count-then-create race that let a double-click exceed the in-flight
    // cap. On failure the just-created row is removed so no orphan deck lingers.
    try {
      claimGeneration(user.id, cardSet.id)
    } catch (err) {
      await db.cardSet.delete({ where: { id: cardSet.id } }).catch(() => {})
      throw err
    }

    // Run the (slow) generation outside the request lifecycle; the registry
    // slot is always released when the job reaches a terminal state.
    after(async () => {
      try {
        await generateCardSet(cardSet.id)
      } finally {
        releaseGeneration(user.id, cardSet.id)
      }
    })

    return jsonOk({ cardSet }, 202)
  }
)
