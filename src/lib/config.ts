// CardMaker central configuration.
// Server-side only (reads env). Frontend duplicates the small constants it needs.

export const APP = {
  name: 'CardMaker',
  tagline: 'Turn any study material into visual flashcards',
  creditsPerCard: 1,
  welcomeCredits: 10,
  maxCardsPerGeneration: 20,
  minCardsPerGeneration: 3,
  chunkChars: 2800,
  maxChunks: 8,
  maxUploadBytes: {
    PDF: 20 * 1024 * 1024,
    IMAGE: 10 * 1024 * 1024,
    TXT: 2 * 1024 * 1024,
  },
  maxPasteChars: 120_000,
  // Sessions live 7 days (was 30) — a stolen cookie has a much smaller window.
  sessionDays: 7,
  cookieName: 'cardmaker_session',
  // ── Abuse/DoS guards (audit N-M3 / N-H2) ─────────────────────────────────
  maxDocumentsPerUser: 50,
  maxCardSetsPerUser: 200,
  maxInFlightGenerations: 2,
  // Only generations started in this window count as "in flight"; older
  // PENDING/PROCESSING rows are crashed leftovers, not active jobs.
  inFlightWindowMs: 15 * 60_000,
  // Hard wall-clock cap for one generation run (data-design v1.2): the
  // pipeline checks the deadline between LLM calls and races the whole job,
  // so a hung provider can never hold credits hostage indefinitely. The
  // janitor reaps anything that outlives this by the in-flight window.
  generationDeadlineMs: 10 * 60_000,
  maxJsonBodyBytes: 1_000_000,
  maxUploadBodyBytes: 25 * 1024 * 1024,
  listPage: { default: 50, max: 100 },
  // Admin credit adjustments stay well inside Int range (data integrity).
  maxCreditsDelta: 1_000_000,
  // Fixed origin for Stripe success/cancel URLs (audit N-L1). When set, it
  // wins over Host/x-forwarded-host headers and kills open-redirect surfaces.
  publicOrigin: (process.env.APP_PUBLIC_ORIGIN || '').replace(/\/+$/, ''),
  worker: {
    port: Number(process.env.AI_WORKER_PORT || 3030),
    requestTimeoutMs: 60_000,
    startTimeoutMs: 20_000,
    // Interpreter used to spawn the AI worker. Plain `python3` in dev; the
    // single-server Docker image (Render) points this at the isolated venv
    // (/opt/worker-venv/bin/python) because Debian's system python is PEP 668
    // externally-managed and has no fastapi/pypdfium2 installed.
    pythonBin: process.env.WORKER_PYTHON_BIN || 'python3',
  },
} as const

export const CREDIT_PACKAGES = [
  { id: 'starter', name: 'Starter', credits: 50, priceUsd: 5 },
  { id: 'standard', name: 'Standard', credits: 150, priceUsd: 12 },
  { id: 'pro', name: 'Pro', credits: 400, priceUsd: 25 },
] as const

export type CreditPackage = (typeof CREDIT_PACKAGES)[number]

// The palette the LLM must pick from, and the renderer consumes.
export const CARD_COLORS = [
  'emerald',
  'teal',
  'amber',
  'rose',
  'violet',
  'cyan',
  'orange',
  'lime',
] as const
export type CardColor = (typeof CARD_COLORS)[number]

export const COLOR_HEX: Record<
  CardColor,
  { base: string; soft: string; ink: string }
> = {
  emerald: { base: '#059669', soft: '#ecfdf5', ink: '#064e3b' },
  teal: { base: '#0d9488', soft: '#f0fdfa', ink: '#134e4a' },
  amber: { base: '#d97706', soft: '#fffbeb', ink: '#78350f' },
  rose: { base: '#e11d48', soft: '#fff1f2', ink: '#881337' },
  violet: { base: '#7c3aed', soft: '#f5f3ff', ink: '#4c1d95' },
  cyan: { base: '#0891b2', soft: '#ecfeff', ink: '#164e63' },
  orange: { base: '#ea580c', soft: '#fff7ed', ink: '#7c2d12' },
  lime: { base: '#65a30d', soft: '#f7fee7', ink: '#365314' },
}

export const LLM_PROVIDER = (process.env.LLM_PROVIDER || 'zai') as
  | 'zai'
  | 'ollama'
export const OLLAMA_BASE_URL = process.env.OLLAMA_BASE_URL || ''
export const OLLAMA_MODEL = process.env.OLLAMA_MODEL || 'gpt-oss:20b'

export function getPackage(id: string): CreditPackage | undefined {
  return CREDIT_PACKAGES.find((p) => p.id === id)
}
