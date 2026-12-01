import { z } from 'zod'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { createSession, hashPassword, requireUser, verifyPassword } from '@/lib/auth'
import { assertPasswordPolicy } from '@/lib/password-policy'

const changeSchema = z.object({
  currentPassword: z.string().min(1, 'Current password is required'),
  newPassword: z
    .string()
    .min(8, 'New password must be at least 8 characters')
    .max(200),
})

// POST /api/auth/change-password — rotate the signed-in user's password.
// Verifies the current password, applies the same policy as sign-up, and
// revokes every existing session before issuing a fresh one for THIS device
// (so a stolen cookie stops working the moment the password changes).
export const POST = handle(async (req: Request) => {
  const sessionUser = await requireUser()
  const body = await parseBody(req, changeSchema)

  const user = await db.user.findUnique({
    where: { id: sessionUser.id },
    select: { id: true, passwordHash: true },
  })
  if (!user) throw new ApiError(401, 'Please sign in to continue')

  const currentOk = await verifyPassword(body.currentPassword, user.passwordHash)
  if (!currentOk) {
    throw new ApiError(400, 'Current password is incorrect')
  }

  await assertPasswordPolicy(body.newPassword)

  if (await verifyPassword(body.newPassword, user.passwordHash)) {
    throw new ApiError(400, 'Choose a password you have not used here before')
  }

  const passwordHash = await hashPassword(body.newPassword)

  await db.$transaction([
    db.user.update({
      where: { id: user.id },
      data: { passwordHash },
    }),
    // Invalidate every session — including the current one — atomically with
    // the credential change. createSession below issues a new one.
    db.session.deleteMany({ where: { userId: user.id } }),
  ])

  await createSession(user.id)

  return jsonOk({ ok: true })
})
