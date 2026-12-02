import { db } from '@/lib/db'
import { ApiError, handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'

// GET /api/documents/:id — document meta + its card sets.
export const GET = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()

    const document = await db.document.findFirst({
      where: { id, userId: user.id },
      select: {
        id: true,
        title: true,
        sourceType: true,
        fileName: true,
        charCount: true,
        pageCount: true,
        createdAt: true,
        cardSets: {
          orderBy: { createdAt: 'desc' },
          select: {
            id: true,
            title: true,
            status: true,
            cardsGenerated: true,
            favorite: true,
            createdAt: true,
          },
        },
      },
    })
    if (!document) throw new ApiError(404, 'Document not found')

    return jsonOk({ document })
  }
)

// DELETE /api/documents/:id — removes the document; card sets survive (SetNull).
export const DELETE = handle(
  async (_req: Request, { params }: { params: Promise<{ id: string }> }) => {
    const { id } = await params
    const user = await requireUser()

    // Atomic ownership-scoped delete: 0 rows means "not yours or already gone".
    const deleted = await db.document.deleteMany({ where: { id, userId: user.id } })
    if (deleted.count === 0) throw new ApiError(404, 'Document not found')
    return jsonOk({ ok: true })
  }
)
