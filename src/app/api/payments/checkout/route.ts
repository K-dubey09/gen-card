import { z } from 'zod'
import { ApiError, handle, jsonOk, parseBody } from '@/lib/api'
import { requireUser } from '@/lib/auth'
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
  const forwardedHost = req.headers.get('x-forwarded-host')
  const forwardedProto = req.headers.get('x-forwarded-proto')
  if (forwardedHost) {
    return `${forwardedProto ?? 'https'}://${forwardedHost}`
  }
  return new URL(req.url).origin
}
