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
  const [cardSets, totals] = await Promise.all([
    db.cardSet.findMany({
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
    }),
    // Exact totals alongside the page: the dashboard's counters and "Load
    // more" affordances must stay correct no matter how many pages exist.
    db.cardSet.aggregate({
      where: { userId: user.id },
      _count: { _all: true },
      _sum: { cardsGenerated: true },
    }),
  ])
  return jsonOk({
    cardSets,
    nextCursor: nextPageCursor(cardSets, limit),
    total: totals._count._all,
    cardsTotal: totals._sum.cardsGenerated ?? 0,
  })
})
