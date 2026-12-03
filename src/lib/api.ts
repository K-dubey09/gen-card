import { NextResponse } from 'next/server'
import { ZodSchema } from 'zod'
import { APP } from '@/lib/config'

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
// handlers have no default body limit, so this header check is the first,
// cheapest line of defense. Single-server deployments (Render, Docker) run
// without a reverse proxy, so readBodyWithCap below is the real enforcement
// layer — including for chunked uploads that omit Content-Length.
export function assertContentLength(req: Request, maxBytes: number): void {
  const header = req.headers.get('content-length')
  if (!header) return // chunked / unknown — readBodyWithCap decides
  const len = Number(header)
  if (Number.isFinite(len) && len > maxBytes) {
    throw new ApiError(
      413,
      `Request body is too large — maximum ${Math.round(maxBytes / (1024 * 1024))} MB`
    )
  }
}

// Read the entire request body with a hard byte cap (audit N-M3, single-server
// edition). Works for chunked requests with no Content-Length: bytes are
// counted as they stream in and the connection is cancelled the moment the
// cap is exceeded, so a lying client can no longer buffer unbounded memory.
export async function readBodyWithCap(
  req: Request,
  maxBytes: number
): Promise<Uint8Array<ArrayBuffer>> {
  assertContentLength(req, maxBytes)

  const reader = req.body?.getReader()
  if (!reader) return new Uint8Array(0)

  const chunks: Uint8Array[] = []
  let total = 0

  const readAll = async (): Promise<void> => {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) return
      if (!value) continue
      total += value.byteLength
      if (total > maxBytes) {
        throw new ApiError(
          413,
          `Request body is too large — maximum ${Math.round(maxBytes / (1024 * 1024))} MB`
        )
      }
      chunks.push(value)
    }
  }

  try {
    await readAll()
  } catch (err) {
    // Cancel the stream so the (potentially still-open) connection is torn
    // down instead of being left half-read.
    try {
      await reader.cancel()
    } catch {
      // already closed — nothing to do
    }
    throw err
  }

  const out: Uint8Array<ArrayBuffer> = new Uint8Array(total)
  let offset = 0
  for (const chunk of chunks) {
    out.set(chunk, offset)
    offset += chunk.byteLength
  }
  return out
}

// Multipart/form-data with the same hard cap. The original content-type
// header (which carries the boundary) is preserved on the reconstructed
// request, so parsing behaves exactly like req.formData().
export async function readFormDataCapped(
  req: Request,
  maxBytes: number
): Promise<FormData> {
  const contentType = req.headers.get('content-type') || ''
  if (!contentType.toLowerCase().includes('multipart/form-data')) {
    throw new ApiError(400, 'Expected multipart form data')
  }
  const body = await readBodyWithCap(req, maxBytes)
  const inner = new Request('http://cardmaker.internal/form', {
    method: 'POST',
    headers: { 'content-type': contentType },
    body,
  })
  try {
    return await inner.formData()
  } catch {
    throw new ApiError(400, 'Expected multipart form data')
  }
}

export async function parseBody<T>(
  req: Request,
  schema: ZodSchema<T>,
  maxBytes: number = APP.maxJsonBodyBytes
): Promise<T> {
  const body = await readBodyWithCap(req, maxBytes)
  let raw: unknown
  try {
    raw = JSON.parse(new TextDecoder().decode(body))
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
