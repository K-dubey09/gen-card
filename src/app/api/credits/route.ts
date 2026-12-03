import { db } from '@/lib/db'
import { handle, jsonOk, nextPageCursor, paginationQuery, readListPagination } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'

// GET /api/credits — current balance + transaction history (newest first).
// Same cursor pagination contract as every other list endpoint
// (data-design v1.2 — one consistent shape across the whole API).
export const GET = handle(async (req: Request) => {
  const user = await requireUser()
  const { limit, cursor } = readListPagination(req, APP.listPage)
  const [transactions, total] = await Promise.all([
    db.transaction.findMany({
      where: { userId: user.id },
      orderBy: { createdAt: 'desc' },
      ...paginationQuery(limit, cursor),
      select: {
        id: true,
        type: true,
        amount: true,
        balanceAfter: true,
        description: true,
        createdAt: true,
      },
    }),
    // Exact total so the billing view can offer "Load more" honestly.
    db.transaction.count({ where: { userId: user.id } }),
  ])
  return jsonOk({
    balance: user.credits,
    transactions,
    nextCursor: nextPageCursor(transactions, limit),
    total,
  })
})
