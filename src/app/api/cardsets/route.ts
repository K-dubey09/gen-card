import { db } from '@/lib/db'
import { handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'

// GET /api/cardsets — list the signed-in user's decks (newest first).
export const GET = handle(async () => {
  const user = await requireUser()
  const cardSets = await db.cardSet.findMany({
    where: { userId: user.id },
    orderBy: { createdAt: 'desc' },
    select: {
      id: true,
      title: true,
      status: true,
      cardsGenerated: true,
      numCardsRequested: true,
      creditsUsed: true,
      favorite: true,
      error: true,
      model: true,
      createdAt: true,
      document: { select: { id: true, title: true } },
    },
  })
  return jsonOk({ cardSets })
})
