import { NextResponse } from 'next/server'
import { handle, jsonOk } from '@/lib/api'
import { getCurrentUser } from '@/lib/auth'
import { db } from '@/lib/db'
import { providerLabel } from '@/lib/llm'
import { paymentsConfigured } from '@/lib/payments/stripe'

// GET /api/health — public response is minimal (audit N-L2: no recon value).
// Configuration details are visible to signed-in admins only.
// Data-design v1.2: the endpoint actually verifies database reachability with
// a cheap SELECT 1, so load balancers / uptime monitors get an honest signal
// instead of "the HTTP server is up but the app is broken".
export const GET = handle(async () => {
  let databaseUp = true
  try {
    await db.$queryRaw`SELECT 1`
  } catch {
    databaseUp = false
  }

  if (!databaseUp) {
    return NextResponse.json(
      { ok: false, service: 'CardMaker', database: 'down' },
      { status: 503 }
    )
  }

  const user = await getCurrentUser()
  if (user?.role === 'ADMIN') {
    return jsonOk({
      ok: true,
      service: 'CardMaker',
      database: 'up',
      llm: providerLabel(),
      payments: paymentsConfigured(),
    })
  }
  return jsonOk({ ok: true, service: 'CardMaker' })
})
