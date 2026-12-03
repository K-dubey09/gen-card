import Stripe from 'stripe'
import { getPackage, type CreditPackage } from '@/lib/config'
import { ApiError } from '@/lib/api'
import { db } from '@/lib/db'

// Stripe credits top-up. Correctness fixes vs the old gen-card code:
// - metadata (not client input) decides how many credits a purchase grants
// - Transaction.stripeId has a unique constraint → webhook replays are no-ops
// - webhook verifies signature against the raw request body

let stripeClient: Stripe | null = null

export function getStripe(): Stripe | null {
  const key = process.env.STRIPE_SECRET_KEY
  if (!key) return null
  if (!stripeClient) stripeClient = new Stripe(key)
  return stripeClient
}

export function paymentsConfigured(): boolean {
  return Boolean(process.env.STRIPE_SECRET_KEY && process.env.STRIPE_WEBHOOK_SECRET)
}

export function resolvePackage(packageId: string): CreditPackage {
  const pkg = getPackage(packageId)
  if (!pkg) throw new ApiError(400, 'Unknown credit package')
  return pkg
}

export async function createCheckoutSession(
  user: { id: string; email: string },
  pkg: CreditPackage,
  origin: string
): Promise<string> {
  const stripe = getStripe()
  if (!stripe) {
    throw new ApiError(503, 'Payments are not configured — set STRIPE_SECRET_KEY and STRIPE_WEBHOOK_SECRET')
  }
  const session = await stripe.checkout.sessions.create({
    mode: 'payment',
    customer_email: user.email,
    client_reference_id: user.id,
    line_items: [
      {
        quantity: 1,
        price_data: {
          currency: 'usd',
          unit_amount: pkg.priceUsd * 100,
          product_data: {
            name: `CardMaker ${pkg.name}`,
            description: `${pkg.credits} generation credits`,
          },
        },
      },
    ],
    metadata: {
      userId: user.id,
      packageId: pkg.id,
      credits: String(pkg.credits),
    },
    success_url: `${origin}/?view=billing&purchase=success`,
    cancel_url: `${origin}/?view=billing&purchase=cancelled`,
  })
  if (!session.url) throw new ApiError(500, 'Stripe did not return a checkout URL')
  return session.url
}

// Grants credits exactly once per Stripe event id.
export async function grantCreditsIdempotent(
  userId: string,
  amount: number,
  stripeId: string,
  description: string
): Promise<boolean> {
  const existing = await db.transaction.findUnique({ where: { stripeId } })
  if (existing) return false
  try {
    await db.$transaction(async (tx) => {
      const user = await tx.user.update({
        where: { id: userId },
        data: { credits: { increment: amount } },
      })
      await tx.transaction.create({
        data: {
          userId,
          type: 'PURCHASE',
          amount,
          balanceAfter: user.credits,
          description,
          stripeId,
        },
      })
    })
    return true
  } catch (err) {
    // Unique-constraint race on concurrent webhook deliveries → treat as done.
    const code = (err as { code?: string })?.code
    if (code === 'P2002') return false
    // Durability (data-design v1.2): if the buyer no longer exists (account
    // deleted between checkout creation and webhook delivery), ack the event
    // instead of failing it — returning an error would make Stripe retry a
    // permanently-dead delivery forever (poison queue).
    if (code === 'P2025') {
      console.error(
        `[payments] webhook grant skipped — user ${userId} no longer exists (stripe session ${stripeId})`
      )
      return false
    }
    throw err
  }
}

export function constructStripeEvent(payload: string, signature: string) {
  const stripe = getStripe()
  const secret = process.env.STRIPE_WEBHOOK_SECRET
  if (!stripe || !secret) {
    throw new ApiError(503, 'Payments are not configured')
  }
  return stripe.webhooks.constructEvent(payload, signature, secret)
}
