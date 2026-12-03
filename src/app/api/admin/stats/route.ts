import { db } from '@/lib/db'
import { handle, jsonOk } from '@/lib/api'
import { requireAdmin } from '@/lib/auth'

// GET /api/admin/stats — platform-wide counters + newest users.
export const GET = handle(async () => {
  await requireAdmin()

  const [users, documents, cardSets, cards, creditsAgg, purchases, recentUsers] =
    await Promise.all([
      db.user.count(),
      db.document.count(),
      db.cardSet.count(),
      db.card.count(),
      db.user.aggregate({ _sum: { credits: true } }),
      db.transaction.count({ where: { type: 'PURCHASE' } }),
      db.user.findMany({
        orderBy: { createdAt: 'desc' },
        take: 5,
        select: {
          id: true,
          name: true,
          email: true,
          role: true,
          credits: true,
          createdAt: true,
        },
      }),
    ])

  return jsonOk({
    users,
    documents,
    cardSets,
    cards,
    creditsInCirculation: creditsAgg._sum.credits ?? 0,
    purchases,
    recentUsers,
  })
})
