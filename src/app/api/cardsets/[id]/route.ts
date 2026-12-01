import { z } from 'zod'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { requireUser } from '@/lib/auth'

// GET /api/cardsets/:id — deck with all cards (mind-map SVG included,
// heavy base64 AI images reduced to a hasAiImage flag).
export const GET = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()

    const cardSet = await db.cardSet.findFirst({
      where: { id, userId: user.id },
      include: {
        document: { select: { id: true, title: true } },
        cards: {
          orderBy: { order: 'asc' },
          select: {
            id: true,
            order: true,
            title: true,
            category: true,
            explanation: true,
            keyPoints: true,
            summary: true,
            importance: true,
            color: true,
            visualBrief: true,
            svg: true,
            aiImage: true,
          },
        },
      },
    })
    if (!cardSet) throw new ApiError(404, 'Deck not found')

    const cards = cardSet.cards.map(({ aiImage, ...card }) => ({
      ...card,
      hasAiImage: Boolean(aiImage),
    }))

    return jsonOk({ cardSet: { ...cardSet, cards } })
  }
)

const patchSchema = z.object({
  favorite: z.boolean(),
})

// PATCH /api/cardsets/:id — toggle the favorite flag.
export const PATCH = handle(
  async (req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()
    const body = await parseBody(req, patchSchema)

    const cardSet = await db.cardSet.findFirst({
      where: { id, userId: user.id },
      select: { id: true },
    })
    if (!cardSet) throw new ApiError(404, 'Deck not found')

    const updated = await db.cardSet.update({
      where: { id },
      data: { favorite: body.favorite },
      select: { id: true, favorite: true },
    })
    return jsonOk({ cardSet: updated })
  }
)

// DELETE /api/cardsets/:id — cascade-deletes its cards and roadmaps.
export const DELETE = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()

    const cardSet = await db.cardSet.findFirst({
      where: { id, userId: user.id },
      select: { id: true },
    })
    if (!cardSet) throw new ApiError(404, 'Deck not found')

    await db.cardSet.delete({ where: { id } })
    return jsonOk({ ok: true })
  }
)
