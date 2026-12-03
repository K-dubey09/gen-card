import ZAI from 'z-ai-web-dev-sdk'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { rateLimitCardImage } from '@/lib/rate-limit'

// POST /api/cards/:id/image — generate (or return the cached) AI illustration
// for a card. Runs on the server only: the SDK is never imported client-side.
export const POST = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()
    // Free 1024x1024 image endpoint — 30 per user per day (audit N-H2).
    rateLimitCardImage(user)

    const card = await db.card.findUnique({
      where: { id },
      include: { cardSet: { select: { userId: true } } },
    })
    if (!card || card.cardSet.userId !== user.id) {
      throw new ApiError(404, 'Card not found')
    }

    if (card.aiImage) return jsonOk({ aiImage: card.aiImage })

    const prompt = `Educational flat illustration for a study flashcard about "${card.title}": ${card.summary}. Simple clean vector style, soft emerald and teal palette on white background, clear visual metaphor, no words, no letters, no text.`

    try {
      const zai = await ZAI.create()
      const res = await zai.images.generations.create({
        prompt,
        size: '1024x1024',
      })
      const base64 = res?.data?.[0]?.base64
      if (!base64) throw new ApiError(502, 'Image generation failed')

      const updated = await db.card.update({
        where: { id: card.id },
        data: { aiImage: base64 },
        select: { aiImage: true },
      })
      return jsonOk({ aiImage: updated.aiImage })
    } catch (err) {
      if (err instanceof ApiError) throw err
      console.error('[cards/image] generation failed:', err)
      throw new ApiError(502, 'Image generation failed')
    }
  }
)
