import type Stripe from 'stripe'
import { ApiError, handle, jsonError, jsonOk } from '@/lib/api'
import { constructStripeEvent, grantCreditsIdempotent } from '@/lib/payments/stripe'

// POST /api/payments/webhook — PUBLIC Stripe webhook endpoint.
// Verifies the signature against the raw body, then grants credits exactly
// once per checkout session (Transaction.stripeId is the idempotency key).
export const POST = handle(async (req: Request) => {
  const signature = req.headers.get('stripe-signature')
  if (!signature) return jsonError(400, 'Missing stripe-signature header')

  const payload = await req.text()

  let event: Stripe.Event
  try {
    event = constructStripeEvent(payload, signature)
  } catch (err) {
    // Unconfigured Stripe (503) is an environment problem, not a bad signature.
    if (err instanceof ApiError) throw err
    return jsonError(400, 'Invalid webhook signature')
  }

  if (event.type === 'checkout.session.completed') {
    const session = event.data.object as Stripe.Checkout.Session
    const metadata = session.metadata ?? {}
    const userId = metadata.userId
    const credits = Number(metadata.credits)
    if (userId && Number.isFinite(credits) && credits > 0) {
      await grantCreditsIdempotent(
        userId,
        credits,
        session.id,
        `Purchase — ${metadata.packageId ?? 'credits'} package`
      )
    }
  }

  return jsonOk({ received: true })
})
