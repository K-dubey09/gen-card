import { ApiError } from '@/lib/api'

// ─────────────────────────────────────────────────────────────────────────────
// In-memory fixed-window rate limiter.
// The app is deployed as a single Next.js instance (SQLite, same-origin SPA),
// so an in-process Map is sufficient and dependency-free. If the deployment
// ever scales horizontally, swap this module for a Redis-backed limiter —
// the call sites (enforceRateLimit) do not need to change.
// ─────────────────────────────────────────────────────────────────────────────

type Bucket = { count: number; resetAt: number }

const buckets = new Map<string, Bucket>()

// Sweep expired buckets once a minute so the map cannot grow unbounded.
let lastSweep = Date.now()
function sweepExpired(now: number) {
  if (now - lastSweep < 60_000) return
  lastSweep = now
  for (const [key, bucket] of buckets) {
    if (bucket.resetAt <= now) buckets.delete(key)
  }
}

// Best-effort client IP. Single-server deployments (Render, Fly, Docker
// behind the platform proxy) receive x-forwarded-for from the trusted edge
// proxy, which either REPLACES the header or APPENDS the client address.
// The last entry is the one the trusted proxy wrote, so a client cannot
// rotate rate-limit keys by injecting fake first entries.
export function getClientIp(req: Request): string {
  const forwarded = req.headers.get('x-forwarded-for')
  if (forwarded) {
    const entries = forwarded.split(',')
    return entries[entries.length - 1].trim()
  }
  return req.headers.get('x-real-ip') || 'local'
}

/**
 * Throws ApiError(429) when the subject exceeds `limit` hits inside `windowMs`.
 * Counting starts fresh at the end of every window (fixed-window semantics).
 */
export function enforceRateLimit(opts: {
  req?: Request
  userId?: string
  scope: string
  limit: number
  windowMs: number
  message?: string
}): void {
  const now = Date.now()
  sweepExpired(now)

  const subject = opts.userId
    ? `user:${opts.userId}`
    : opts.req
      ? `ip:${getClientIp(opts.req)}`
      : 'global'
  const key = `${opts.scope}:${subject}`

  const bucket = buckets.get(key)
  if (!bucket || bucket.resetAt <= now) {
    buckets.set(key, { count: 1, resetAt: now + opts.windowMs })
    return
  }

  bucket.count += 1
  if (bucket.count > opts.limit) {
    const retrySeconds = Math.max(1, Math.ceil((bucket.resetAt - now) / 1000))
    throw new ApiError(
      429,
      `${opts.message || 'Too many requests'} — try again in ${retrySeconds}s`
    )
  }
}

// Convenience wrappers for the standard endpoint families.

export function rateLimitAuthIp(req: Request, kind: 'login' | 'register') {
  if (kind === 'login') {
    // Brute-force protection: short burst limit + hourly ceiling per IP.
    enforceRateLimit({ req, scope: 'auth:login', limit: 5, windowMs: 60_000 })
    enforceRateLimit({ req, scope: 'auth:login-hour', limit: 30, windowMs: 3_600_000 })
  } else {
    // Account-farming protection: 3 signups per hour, 10 per day per IP.
    enforceRateLimit({ req, scope: 'auth:register', limit: 3, windowMs: 3_600_000 })
    enforceRateLimit({ req, scope: 'auth:register-day', limit: 10, windowMs: 86_400_000 })
  }
}

export function rateLimitGenerate(user: { id: string }) {
  // LLM pipeline is expensive — 10 generations per user per hour.
  enforceRateLimit({
    userId: user.id,
    scope: 'generate',
    limit: 10,
    windowMs: 3_600_000,
    message: 'Generation limit reached (10/hour)',
  })
}

export function rateLimitRoadmap(user: { id: string }) {
  // Free LLM endpoint — throttle per user per hour (daily free cap).
  enforceRateLimit({
    userId: user.id,
    scope: 'roadmap',
    limit: 10,
    windowMs: 3_600_000,
    message: 'Roadmap limit reached (10/hour)',
  })
}

export function rateLimitCardImage(user: { id: string }) {
  // Free 1024x1024 image endpoint — 30/day per user.
  enforceRateLimit({
    userId: user.id,
    scope: 'card-image',
    limit: 30,
    windowMs: 86_400_000,
    message: 'Image generation limit reached (30/day)',
  })
}
