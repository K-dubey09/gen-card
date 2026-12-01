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
      // Unexpected errors: full detail stays in the server log; the client
      // gets a generic message only (audit N-L2 — no Prisma/internal leaks).
      console.error('[api] unexpected error:', err)
      return jsonError(500, 'Internal server error')
    }
  }
}

// Reject oversized requests BEFORE parsing (audit N-M3). Next.js route
// handlers have no default body limit, so this header check is the first
// line of defense; the reverse proxy (Caddy request_body max_size) covers
// chunked/broken headers.
export function assertContentLength(req: Request, maxBytes: number): void {
  const header = req.headers.get('content-length')
  if (!header) return // chunked / unknown — proxy layer decides
  const len = Number(header)
  if (Number.isFinite(len) && len > maxBytes) {
    throw new ApiError(
      413,
      `Request body is too large — maximum ${Math.round(maxBytes / (1024 * 1024))} MB`
    )
  }
}

export async function parseBody<T>(
  req: Request,
  schema: ZodSchema<T>,
  maxBytes: number = 1_000_000
): Promise<T> {
  assertContentLength(req, maxBytes)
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

// Clamped limit + cursor pagination for list endpoints (audit N-M3 — no
// unbounded findMany dumps).
export function readListPagination(
  req: Request,
  defaults: { default: number; max: number }
): { limit: number; cursor: string | undefined } {
  const raw = Number(new URL(req.url).searchParams.get('limit'))
  const limit = Number.isFinite(raw) && raw > 0
    ? Math.min(defaults.max, Math.floor(raw))
    : defaults.default
  const cursorParam = new URL(req.url).searchParams.get('cursor')
  const cursor = cursorParam && cursorParam.trim() ? cursorParam.trim() : undefined
  return { limit, cursor }
}

// Standard findMany options for a cursor-paginated list.
export function paginationQuery(limit: number, cursor?: string) {
  return {
    take: limit,
    ...(cursor ? { cursor: { id: cursor }, skip: 1 } : {}),
  }
}

export function nextPageCursor<T extends { id: string }>(rows: T[], limit: number): string | null {
  return rows.length === limit ? rows[rows.length - 1].id : null
}
