import { createHash } from 'crypto'
import { ApiError } from '@/lib/api'

// ─────────────────────────────────────────────────────────────────────────────
// Password policy: minimal complexity + HaveIBeenPwned breach check.
//
// The HIBP lookup uses k-anonymity: only the first 5 characters of the
// SHA-1 hash ever leave the server (never the password itself). A network
// failure FAILS OPEN with a console warning — availability of sign-up must
// not depend on a third-party API.
// ─────────────────────────────────────────────────────────────────────────────

const HIBP_TIMEOUT_MS = 2_000
const HIBP_MIN_OCCURRENCES = 2

/** Basic complexity: 8+ chars with upper, lower and a digit. */
export function validatePasswordComplexity(password: string): string | null {
  if (password.length < 8) return 'Password must be at least 8 characters'
  if (!/[a-z]/.test(password)) return 'Password must contain a lowercase letter'
  if (!/[A-Z]/.test(password)) return 'Password must contain an uppercase letter'
  if (!/[0-9]/.test(password)) return 'Password must contain a digit'
  return null
}

// Full SHA-1 of well-known breached / default passwords, used as a local
// denylist so the most common offenders are blocked even when the HIBP API
// is unreachable. (Values computed locally; includes the old seed defaults
// so they can never be reused.)
const COMMON_BREACHED_SHA1 = new Set([
  '5baa61e4c9b93f3f0682250b6cf8331b7ee68fd8', // password
  '7c4a8d09ca3762af61e59520943dc26494f8941b', // 123456
  'f7c3bc1d808e04732adf679965ccc34ca7ae3441', // 123456789
  '7c222fb2927d828af22f592134e8932480637c0d', // 12345678
  '01b307acba4f54f55aafc33bb06bbbf6ca803e9a', // 1234567890
  'b1b3773a05c0ed0176787a4f1574ff0075f7521e', // qwerty
  '5cec175b165e3d5e62c9e13ce848ef6feac81bff', // qwerty123
  '2c4c3891e2ac6958e9810a1e49c6705784fbfa1a', // welcome123
  'f865b53623b121fd34ee5426c792e5c33af8c227', // admin123
  'b7a875fc1ea228b9061041b7cec4bd3c52ab3ce3', // letmein
  'ee8d8728f435fd550f83852aabab5234ce1da528', // iloveyou
  '6367c48dd193d56ea7b0baad25b19455e529f5ee', // abc123
  'e38ad214943daad1d64c102faec29de4afe9da3d', // password1
  'fa9beb99e4029ad5a6615399e7bbae21356086b3', // changeme
  '64438ee426438161da88554b3e2de796b0ca265e', // changeme123
  '7744cc2c7533b130abafb41fdbcc5a7dc3f27b1a', // ChangeMe123! (old seed default)
  '6b018bfa7a54ddd1bf8f6a1bdaeb107056506873', // Student123! (old seed default)
])

/**
 * Throws a 400 when the password violates the policy. The HIBP check is
 * best-effort: on timeout/network error it fails open (logs, allows).
 */
export async function assertPasswordPolicy(password: string): Promise<void> {
  const complexityError = validatePasswordComplexity(password)
  if (complexityError) throw new ApiError(400, complexityError)

  const sha1 = createHash('sha1').update(password).digest('hex').toUpperCase()
  if (COMMON_BREACHED_SHA1.has(sha1.toLowerCase())) {
    throw new ApiError(
      400,
      'This password appears in known data breaches — please choose a different one'
    )
  }

  try {
    const prefix = sha1.slice(0, 5)
    const res = await fetch(`https://api.pwnedpasswords.com/range/${prefix}`, {
      signal: AbortSignal.timeout(HIBP_TIMEOUT_MS),
      headers: { 'Add-Padding': 'true' },
    })
    if (!res.ok) return // fail open on non-200
    const body = await res.text()
    for (const line of body.split('\n')) {
      const [suffix, count] = line.trim().split(':')
      if (suffix === sha1.slice(5) && Number(count) >= HIBP_MIN_OCCURRENCES) {
        throw new ApiError(
          400,
          'This password appears in known data breaches — please choose a different one'
        )
      }
    }
  } catch (err) {
    if (err instanceof ApiError) throw err
    // Network/timeout problems must not block sign-up.
    console.warn('[register] HIBP breach check unavailable — failing open')
  }
}
