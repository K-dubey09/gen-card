import { db } from '@/lib/db'
import { handle, jsonOk, nextPageCursor, paginationQuery, readListPagination } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'
import { reapStaleGenerations } from '@/lib/janitor'

// GET /api/cardsets — list the signed-in user's decks (newest first).
// Paginated with a clamped page size (audit N-M3). The janitor rides along
// (at most once per minute) so interrupted generations show up as FAILED
// with their credits refunded instead of spinning forever.
export const GET = handle(async (req: Request) => {
  const user = await requireUser()
  await reapStaleGenerations()
  const { limit, cursor } = readListPagination(req, APP.listPage)
  const cardSets = await db.cardSet.findMany({
    where: { userId: user.id },
    orderBy: { createdAt: 'desc' },
    ...paginationQuery(limit, cursor),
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
  return jsonOk({ cardSets, nextCursor: nextPageCursor(cardSets, limit) })
})
