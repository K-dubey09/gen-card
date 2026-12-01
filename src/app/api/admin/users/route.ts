import { db } from '@/lib/db'
import { handle, jsonOk } from '@/lib/api'
import { requireAdmin } from '@/lib/auth'

// GET /api/admin/users?q= — list users (newest first, max 200), optional
// substring filter on email.
export const GET = handle(async (req: Request) => {
  await requireAdmin()

  const q = new URL(req.url).searchParams.get('q')?.trim() ?? ''

  const users = await db.user.findMany({
    where: q ? { email: { contains: q } } : undefined,
    orderBy: { createdAt: 'desc' },
    take: 200,
    select: {
      id: true,
      name: true,
      email: true,
      role: true,
      credits: true,
      createdAt: true,
      _count: { select: { cardSets: true } },
    },
  })

  return jsonOk({ users })
})
