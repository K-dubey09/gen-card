import { NextResponse } from 'next/server'
import { ZodSchema } from 'zod'

export class ApiError extends Error {
  status: number
  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

export function jsonOk(data: unknown, status = 200) {
  return NextResponse.json(data, { status })
}

export function jsonError(status: number, message: string) {
  return NextResponse.json({ error: message }, { status })
}

// Wrap a route handler: converts ApiError / unknown errors into clean JSON.
export function handle<T extends unknown[]>(
  fn: (...args: T) => Promise<NextResponse>
) {
  return async (...args: T): Promise<NextResponse> => {
    try {
      return await fn(...args)
    } catch (err) {
      if (err instanceof ApiError) {
        return jsonError(err.status, err.message)
      }
      console.error('[api] unexpected error:', err)
      const message =
        err instanceof Error ? err.message : 'Internal server error'
      return jsonError(500, message)
    }
  }
}

export async function parseBody<T>(req: Request, schema: ZodSchema<T>): Promise<T> {
  let raw: unknown
  try {
    raw = await req.json()
  } catch {
    throw new ApiError(400, 'Invalid JSON body')
  }
  const result = schema.safeParse(raw)
  if (!result.success) {
    const issue = result.error.issues[0]
    const path = issue?.path?.join('.') || 'body'
    throw new ApiError(400, `${path}: ${issue?.message || 'invalid value'}`)
  }
  return result.data
}

export function parseIntParam(value: string | undefined | null, name: string): number {
  const n = Number(value)
  if (!Number.isFinite(n)) throw new ApiError(400, `${name} must be a number`)
  return n
}
