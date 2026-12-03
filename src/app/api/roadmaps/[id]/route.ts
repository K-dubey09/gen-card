import { db } from '@/lib/db'
import { ApiError, handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'

// DELETE /api/roadmaps/:id
export const DELETE = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()

    // Atomic ownership-scoped delete: 0 rows means "not yours or already gone"
    // (no find-then-delete race that could 500 on a concurrent double-click).
    const deleted = await db.roadmap.deleteMany({ where: { id, userId: user.id } })
    if (deleted.count === 0) throw new ApiError(404, 'Roadmap not found')
    return jsonOk({ ok: true })
  }
)
