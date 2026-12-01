import { spawn } from 'child_process'
import path from 'path'
import { APP } from '@/lib/config'
import { ApiError } from '@/lib/api'

// Client for the Python AI worker (PDF text extraction + image OCR).
// The worker is spawned lazily on first use so it survives sandbox restarts
// (the Next.js process is system-managed; plain background shells are not).

const WORKER_TOKEN = process.env.WORKER_TOKEN || ''
const WORKER_URL = `http://127.0.0.1:${APP.worker.port}`
// Worker source dir. The standalone Next.js server chdirs into its own bundle
// directory, so process.cwd() is not stable across hosts — the single-server
// Docker image pins it via WORKER_DIR; dev falls back to the repo layout.
const WORKER_DIR =
  process.env.WORKER_DIR || path.join(process.cwd(), 'mini-services', 'ai-worker')

// Shared single-flight start (data-design v1.2): concurrent first uploads
// previously had a window where each spawned its own uvicorn; now every
// caller awaits the same startup promise.
let ensurePromise: Promise<void> | null = null

export async function ensureWorker(): Promise<void> {
  if (await healthy()) return
  if (!ensurePromise) {
    ensurePromise = (async () => {
      // Re-check inside: another caller's spawn may already be healthy.
      if (await healthy()) return
      await startWorkerProcess()
    })().finally(() => {
      ensurePromise = null
    })
  }
  return ensurePromise
}

async function healthy(timeoutMs = 1500): Promise<boolean> {
  try {
    const res = await fetch(`${WORKER_URL}/health`, {
      signal: AbortSignal.timeout(timeoutMs),
    })
    return res.ok
  } catch {
    return false
  }
}

function startWorkerProcess(): Promise<void> {
  const child = spawn(
    APP.worker.pythonBin,
    ['-m', 'uvicorn', 'app:app', '--host', '127.0.0.1', '--port', String(APP.worker.port)],
    { cwd: WORKER_DIR, detached: true, stdio: 'ignore' }
  )
  child.unref()
  const deadline = Date.now() + APP.worker.startTimeoutMs
  const poll = async (): Promise<void> => {
    while (Date.now() < deadline) {
      if (await healthy(800)) return
      await new Promise((r) => setTimeout(r, 400))
    }
    throw new ApiError(503, 'AI worker failed to start — PDF and image uploads are unavailable')
  }
  return poll()
}

function workerHeaders(): Record<string, string> {
  const h: Record<string, string> = {}
  if (WORKER_TOKEN) h['X-Worker-Token'] = WORKER_TOKEN
  return h
}

function requireWorkerToken(): string {
  // Audit N-L2: the worker rejects unauthenticated calls, so fail fast with a
  // clear configuration error instead of a confusing 503 after a round-trip.
  if (!WORKER_TOKEN) {
    throw new ApiError(
      503,
      'WORKER_TOKEN is not configured — set the same value in the app and AI-worker .env'
    )
  }
  return WORKER_TOKEN
}

export async function extractPdf(
  buffer: Buffer,
  filename: string
): Promise<{ text: string; pageCount: number }> {
  requireWorkerToken()
  await ensureWorker()
  const form = new FormData()
  form.append(
    'file',
    new Blob([new Uint8Array(buffer)]),
    filename || 'document.pdf'
  )
  let res: Response
  try {
    res = await fetch(`${WORKER_URL}/extract/pdf`, {
      method: 'POST',
      headers: workerHeaders(),
      body: form,
      signal: AbortSignal.timeout(APP.worker.requestTimeoutMs),
    })
  } catch {
    throw new ApiError(503, 'AI worker is unavailable — PDF extraction failed')
  }
  if (!res.ok) {
    const data = (await res.json().catch(() => ({}))) as { detail?: string }
    throw new ApiError(res.status, data.detail || 'PDF extraction failed')
  }
  return (await res.json()) as { text: string; pageCount: number }
}

export async function extractImage(
  buffer: Buffer,
  filename: string
): Promise<{ text: string }> {
  requireWorkerToken()
  await ensureWorker()
  const form = new FormData()
  form.append(
    'file',
    new Blob([new Uint8Array(buffer)]),
    filename || 'notes.jpg'
  )
  let res: Response
  try {
    res = await fetch(`${WORKER_URL}/extract/image`, {
      method: 'POST',
      headers: workerHeaders(),
      body: form,
      signal: AbortSignal.timeout(APP.worker.requestTimeoutMs),
    })
  } catch {
    throw new ApiError(503, 'AI worker is unavailable — OCR failed')
  }
  if (!res.ok) {
    const data = (await res.json().catch(() => ({}))) as { detail?: string }
    throw new ApiError(res.status, data.detail || 'OCR failed')
  }
  return (await res.json()) as { text: string }
}
