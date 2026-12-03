import { z } from 'zod'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { requireAdmin, revokeAllSessions } from '@/lib/auth'
import { APP } from '@/lib/config'

const patchSchema = z.object({
  role: z.enum(['USER', 'ADMIN']).optional(),
  creditsDelta: z
    .number()
    .int('creditsDelta must be an integer')
    // Data integrity (data-design v1.2): keep balances well inside Int range
    // no matter what an admin account does.
    .min(-APP.maxCreditsDelta, 'creditsDelta is out of range')
    .max(APP.maxCreditsDelta, 'creditsDelta is out of range')
    .optional(),
  reason: z.string().max(200).optional(),
})

// PATCH /api/admin/users/:id — adjust role and/or grant/deduct credits.
export const PATCH = handle(
  async (req: Request, { params }: { params: Promise<{ id: string }> }) => {
    await requireAdmin()
    const { id } = await params
    const body = await parseBody(req, patchSchema)

    const target = await db.user.findUnique({
      where: { id },
      select: { id: true },
    })
    if (!target) throw new ApiError(404, 'User not found')

    let updated = await db.user.findUniqueOrThrow({ where: { id } })

    const delta = body.creditsDelta ?? 0
    if (delta !== 0) {
      updated = await db.$transaction(async (tx) => {
        const res = await tx.user.update({
          where: { id },
          data: { credits: { increment: delta } },
        })
        if (res.credits < 0) {
          throw new ApiError(400, 'Balance cannot go negative')
        }
        await tx.transaction.create({
          data: {
            userId: id,
            type: 'ADMIN_GRANT',
            amount: delta,
            balanceAfter: res.credits,
            description: `Admin credit adjustment${body.reason ? ` — ${body.reason}` : ''}`,
          },
        })
        return res
      })
    }

    if (body.role && body.role !== updated.role) {
      updated = await db.user.update({
        where: { id },
        data: { role: body.role },
      })
      // Audit N-L4: role changes revoke the target user's sessions so the
      // old role claim cannot ride on a live cookie anywhere.
      await revokeAllSessions(id)
    }

    return jsonOk({
      user: {
        id: updated.id,
        name: updated.name,
        email: updated.email,
        role: updated.role,
        credits: updated.credits,
        createdAt: updated.createdAt,
      },
    })
  }
)
