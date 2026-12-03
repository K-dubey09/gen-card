import { z } from 'zod'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'
import { createCheckoutSession, paymentsConfigured, resolvePackage } from '@/lib/payments/stripe'

const checkoutSchema = z.object({
  packageId: z.string().min(1, 'packageId is required'),
})

// POST /api/payments/checkout — create a Stripe Checkout session for a package.
export const POST = handle(async (req: Request) => {
  const user = await requireUser()
  const body = await parseBody(req, checkoutSchema)

  const pkg = resolvePackage(body.packageId)

  if (!paymentsConfigured()) {
    throw new ApiError(
      503,
      'Payments are not configured — set STRIPE_SECRET_KEY and STRIPE_WEBHOOK_SECRET'
    )
  }

  const origin = checkoutOrigin(req)
  const url = await createCheckoutSession(user, pkg, origin)
  return jsonOk({ url })
})

function checkoutOrigin(req: Request): string {
  // Audit N-L1: x-forwarded-host is attacker-controllable on direct exposure.
  // 1. APP_PUBLIC_ORIGIN (when configured) always wins — the strict fix.
  if (APP.publicOrigin) return APP.publicOrigin

  const origin = new URL(req.url).origin
  const forwardedHost = req.headers.get('x-forwarded-host')
  if (!forwardedHost) return origin

  // 2. Only accept the forwarded host when it matches the request's own Host
  //    (i.e. a proxy merely relayed it). A spoofed x-forwarded-host pointing
  //    at a different domain is ignored.
  try {
    const candidate = new URL(
      `${req.headers.get('x-forwarded-proto') ?? 'https'}://${forwardedHost}`
    )
    if (candidate.host === new URL(origin).host) return candidate.origin
  } catch {
    // malformed header — fall through
  }
  return origin
}
