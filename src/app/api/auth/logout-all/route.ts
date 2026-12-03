import { handle, jsonOk } from '@/lib/api'
import { logoutEverywhere } from '@/lib/auth'

// POST /api/auth/logout-all — revoke every session of the signed-in user
// across all devices (audit N-L4).
export const POST = handle(async () => {
  await logoutEverywhere()
  return jsonOk({ ok: true })
})
