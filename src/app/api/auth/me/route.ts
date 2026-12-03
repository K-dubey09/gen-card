import { handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'

export const GET = handle(async () => {
  const user = await requireUser()
  return jsonOk({ user })
})
