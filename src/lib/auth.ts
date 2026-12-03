import { cookies } from 'next/headers'
import { SignJWT, jwtVerify } from 'jose'
import bcrypt from 'bcryptjs'
import { createHash, randomBytes, randomUUID } from 'crypto'
import { db } from '@/lib/db'
import { APP } from '@/lib/config'
import { ApiError } from '@/lib/api'

// ── Why hand-rolled: Next 16 + full session revocation + zero version risk. ──
// JWT (HS256, jose) in an httpOnly cookie + a Session row per login so any
// session can be revoked server-side. Passwords hashed with bcrypt.

const secretKey = new TextEncoder().encode(process.env.AUTH_SECRET || '')

export type SessionUser = {
  id: string
  email: string
  name: string
  role: 'USER' | 'ADMIN'
  credits: number
  createdAt: Date
}

function sha256(input: string) {
  return createHash('sha256').update(input).digest('hex')
}

export async function hashPassword(plain: string) {
  return bcrypt.hash(plain, 10)
}

export async function verifyPassword(plain: string, hash: string) {
  return bcrypt.compare(plain, hash)
}

let insecureCookieWarned = false

function cookieOptions(maxAgeSeconds: number) {
  // Audit N-L4: the insecure-cookie escape hatch must never silently ride
  // along into production — warn loudly (once) if it is set there.
  const forcedInsecure =
    process.env.NODE_ENV === 'production' &&
    process.env.FORCE_INSECURE_COOKIE === '1'
  if (forcedInsecure && !insecureCookieWarned) {
    insecureCookieWarned = true
    console.warn(
      '[auth] FORCE_INSECURE_COOKIE is set in production — session cookies will travel over plain HTTP. Remove it immediately.'
    )
  }
  return {
    httpOnly: true,
    sameSite: 'lax' as const,
    secure: process.env.NODE_ENV === 'production' && !forcedInsecure,
    path: '/',
    maxAge: maxAgeSeconds,
  }
}

// Creates a Session row + sets the cookie. Returns the JWT for testing.
export async function createSession(userId: string) {
  if (!process.env.AUTH_SECRET) {
    throw new Error('AUTH_SECRET is not set — add it to .env')
  }
  const expiresAt = new Date(Date.now() + APP.sessionDays * 86_400_000)
  // Single-statement session create (audit N-Q7): generate the id first,
  // sign the JWT bound to it, then persist the row with its real token hash.
  // No placeholder state can be left behind by a mid-way crash.
  const sessionId = randomUUID()
  const token = await new SignJWT({})
    .setProtectedHeader({ alg: 'HS256' })
    .setSubject(userId)
    .setJti(sessionId)
    .setExpirationTime(Math.floor(expiresAt.getTime() / 1000))
    .sign(secretKey)

  // Housekeeping (data-design v1.2): expired rows would otherwise accumulate
  // forever; logins are the natural low-frequency sweep point and the
  // expiresAt index keeps this cheap.
  await db.session.deleteMany({ where: { expiresAt: { lt: new Date() } } })

  await db.session.create({
    data: { id: sessionId, userId, expiresAt, tokenHash: sha256(token) },
  })

  const store = await cookies()
  store.set(APP.cookieName, token, cookieOptions(APP.sessionDays * 86_400))
  return token
}

export async function destroySession() {
  const store = await cookies()
  const token = store.get(APP.cookieName)?.value
  if (token) {
    try {
      const { payload } = await jwtVerify(token, secretKey)
      if (payload.jti) await db.session.deleteMany({ where: { id: payload.jti } })
    } catch {
      // invalid/expired token — nothing to revoke
    }
  }
  clearSessionCookie(store)
}

function clearSessionCookie(store: Awaited<ReturnType<typeof cookies>>) {
  store.set(APP.cookieName, '', cookieOptions(0))
}

// Revoke every session of a user (audit N-L4): used by "logout everywhere"
// and by admin role changes, and available for future password changes.
export async function revokeAllSessions(userId: string) {
  await db.session.deleteMany({ where: { userId } })
}

// POST /api/auth/logout-all — sign the user out of every device.
export async function logoutEverywhere() {
  const user = await getCurrentUser()
  if (user) await revokeAllSessions(user.id)
  const store = await cookies()
  clearSessionCookie(store)
}

// Returns the authenticated user or null. Verifies JWT + DB session (revocable).
// The session row and its user are fetched in ONE query (data-design v1.2):
// every authenticated request previously paid two round trips.
export async function getCurrentUser(): Promise<SessionUser | null> {
  if (!process.env.AUTH_SECRET) return null
  const store = await cookies()
  const token = store.get(APP.cookieName)?.value
  if (!token) return null
  try {
    const { payload } = await jwtVerify(token, secretKey)
    const sessionId = payload.jti as string | undefined
    const userId = payload.sub as string | undefined
    if (!sessionId || !userId) return null

    const session = await db.session.findUnique({
      where: { id: sessionId },
      include: { user: true },
    })
    if (!session || session.userId !== userId || session.expiresAt < new Date()) {
      return null
    }
    if (session.tokenHash !== sha256(token)) return null

    const user = session.user
    if (!user) return null
    return {
      id: user.id,
      email: user.email,
      name: user.name,
      role: user.role as 'USER' | 'ADMIN',
      credits: user.credits,
      createdAt: user.createdAt,
    }
  } catch {
    return null
  }
}

export async function requireUser(): Promise<SessionUser> {
  const user = await getCurrentUser()
  if (!user) throw new ApiError(401, 'Please sign in to continue')
  return user
}

export async function requireAdmin(): Promise<SessionUser> {
  const user = await requireUser()
  if (user.role !== 'ADMIN') throw new ApiError(403, 'Admin access required')
  return user
}

// For API-to-API auth of the AI worker endpoint.
export function newWorkerToken() {
  return randomBytes(24).toString('hex')
}