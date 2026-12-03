import { z } from 'zod'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { createSession, verifyPassword } from '@/lib/auth'
import { rateLimitAuthIp } from '@/lib/rate-limit'

const loginSchema = z.object({
  email: z.email('Enter a valid email address').max(200),
  password: z.string().min(1, 'Password is required'),
})

export const POST = handle(async (req: Request) => {
  // Brute-force protection (audit N-H2): per-IP burst + hourly ceilings.
  rateLimitAuthIp(req, 'login')
  const body = await parseBody(req, loginSchema)
  const email = body.email.trim().toLowerCase()

  const user = await db.user.findUnique({ where: { email } })
  if (!user || !(await verifyPassword(body.password, user.passwordHash))) {
    throw new ApiError(401, 'Invalid email or password')
  }

  await createSession(user.id)

  return jsonOk({
    user: {
      id: user.id,
      email: user.email,
      name: user.name,
      role: user.role,
      credits: user.credits,
    },
  })
})
