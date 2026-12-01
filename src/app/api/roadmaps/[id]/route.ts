import { db } from '@/lib/db'
import { ApiError, handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'

// DELETE /api/roadmaps/:id
export const DELETE = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()

    const roadmap = await db.roadmap.findFirst({
      where: { id, userId: user.id },
      select: { id: true },
    })
    if (!roadmap) throw new ApiError(404, 'Roadmap not found')

    await db.roadmap.delete({ where: { id } })
    return jsonOk({ ok: true })
  }
)
