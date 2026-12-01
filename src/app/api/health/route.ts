import { handle, jsonOk } from '@/lib/api'
import { getCurrentUser } from '@/lib/auth'
import { providerLabel } from '@/lib/llm'
import { paymentsConfigured } from '@/lib/payments/stripe'

// GET /api/health — public response is minimal (audit N-L2: no recon value).
// Configuration details are visible to signed-in admins only.
export const GET = handle(async () => {
  const user = await getCurrentUser()
  if (user?.role === 'ADMIN') {
    return jsonOk({
      ok: true,
      service: 'CardMaker',
      llm: providerLabel(),
      payments: paymentsConfigured(),
    })
  }
  return jsonOk({ ok: true, service: 'CardMaker' })
})
