import { handle, jsonOk } from '@/lib/api'
import { providerLabel } from '@/lib/llm'
import { paymentsConfigured } from '@/lib/payments/stripe'

export const GET = handle(async () => {
  return jsonOk({
    ok: true,
    service: 'CardMaker',
    llm: providerLabel(),
    payments: paymentsConfigured(),
  })
})
