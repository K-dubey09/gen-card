import { z } from 'zod'
import { after } from 'next/server'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'
import { providerLabel } from '@/lib/llm'
import { generateCardSet } from '@/lib/cards/pipeline'

const generateSchema = z.object({
  numCards: z.number().int('numCards must be an integer').optional(),
})

// POST /api/documents/:id/generate — reserve a deck and generate cards async.
export const POST = handle(
  async (req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()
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

    // Run the (slow) generation outside the request lifecycle.
    after(async () => {
      await generateCardSet(cardSet.id)
    })

    return jsonOk({ cardSet }, 202)
  }
)
