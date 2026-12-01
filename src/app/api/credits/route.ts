import { db } from '@/lib/db'
import { handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'

// GET /api/credits — current balance + last 50 transactions.
export const GET = handle(async () => {
  const user = await requireUser()
  const transactions = await db.transaction.findMany({
    where: { userId: user.id },
    orderBy: { createdAt: 'desc' },
    take: 50,
    select: {
      id: true,
      type: true,
      amount: true,
      balanceAfter: true,
      description: true,
      createdAt: true,
    },
  })
  return jsonOk({ balance: user.credits, transactions })
})
