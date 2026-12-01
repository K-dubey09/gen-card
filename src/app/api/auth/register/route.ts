import { z } from 'zod'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { createSession, hashPassword } from '@/lib/auth'
import { APP } from '@/lib/config'
import { rateLimitAuthIp } from '@/lib/rate-limit'
import { isDisposableEmail } from '@/lib/disposable-emails'
import { assertPasswordPolicy } from '@/lib/password-policy'

const registerSchema = z.object({
  name: z
    .string()
    .min(1, 'Name is required')
    .max(60, 'Name must be at most 60 characters'),
  email: z.email('Enter a valid email address').max(200),
  password: z.string().min(8, 'Password must be at least 8 characters'),
})

export const POST = handle(async (req: Request) => {
  // Account-farming protection (audit N-H2): tight per-IP ceilings.
  rateLimitAuthIp(req, 'register')
  const body = await parseBody(req, registerSchema)
  const email = body.email.trim().toLowerCase()
  const name = body.name.trim()

  // Disposable inboxes exist to farm the welcome credits — reject them.
  if (isDisposableEmail(email)) {
    throw new ApiError(
      400,
      'Please use a permanent email address — disposable inboxes cannot sign up'
    )
  }

  // Complexity + known-breach check (HIBP k-anonymity, fails open offline).
  await assertPasswordPolicy(body.password)

  const existing = await db.user.findUnique({ where: { email } })
  if (existing) {
    throw new ApiError(409, 'An account with this email already exists')
  }

  const passwordHash = await hashPassword(body.password)

  let user
  try {
    user = await db.$transaction(async (tx) => {
      const created = await tx.user.create({
        data: {
          email,
          name,
          passwordHash,
          role: 'USER',
          credits: APP.welcomeCredits,
        },
      })
      await tx.transaction.create({
        data: {
          userId: created.id,
          type: 'WELCOME',
          amount: APP.welcomeCredits,
          balanceAfter: APP.welcomeCredits,
          description: 'Welcome bonus',
        },
      })
      return created
    })
  } catch (err) {
    // Unique-constraint race on concurrent registrations with the same email.
    if ((err as { code?: string })?.code === 'P2002') {
      throw new ApiError(409, 'An account with this email already exists')
    }
    throw err
  }

  await createSession(user.id)

  return jsonOk(
    {
      user: {
        id: user.id,
        email: user.email,
        name: user.name,
        role: user.role,
        credits: user.credits,
      },
    },
    201
  )
})
