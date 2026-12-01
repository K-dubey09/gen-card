import { handle, jsonOk } from '@/lib/api'
import { destroySession } from '@/lib/auth'

export const POST = handle(async () => {
  await destroySession()
  return jsonOk({ ok: true })
})
