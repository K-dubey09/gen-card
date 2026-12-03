import { z } from 'zod'
import { CARD_COLORS, type CardColor } from '@/lib/config'

// ── Lenient schemas: parse what the LLM gives us, then sanitize hard. ────────

export const visualBriefLooseSchema = z.object({
  central: z.string().catch(''),
  branches: z
    .array(
      z.object({
        label: z.string().catch(''),
        children: z.array(z.string().catch('')).catch([]),
      })
    )
    .catch([]),
})

export const llmCardLooseSchema = z.object({
  title: z.string().catch(''),
  category: z.string().catch(''),
  explanation: z.string().catch(''),
  keyPoints: z.array(z.string().catch('')).catch([]),
  summary: z.string().catch(''),
  importance: z.coerce.number().catch(3),
  color: z.string().catch(''),
  visualBrief: visualBriefLooseSchema,
})

export const llmCardsEnvelopeSchema = z.object({
  cards: z.array(llmCardLooseSchema),
})

export const roadmapLooseSchema = z.object({
  title: z.string().catch(''),
  description: z.string().catch(''),
  totalMinutes: z.coerce.number().catch(0),
  phases: z
    .array(
      z.object({
        name: z.string().catch(''),
        goal: z.string().catch(''),
        minutes: z.coerce.number().catch(0),
        cardIds: z.array(z.string().catch('')).catch([]),
        tips: z.array(z.string().catch('')).catch([]),
      })
    )
    .catch([]),
})

export const conceptsEnvelopeSchema = z.object({
  concepts: z.array(z.string().catch('')).catch([]),
})

// Phase-1 output: distinct concept names for card slots.
export function sanitizeConcepts(raw: unknown, want: number): string[] {
  const parsed = conceptsEnvelopeSchema.safeParse(raw)
  if (!parsed.success) return []
  const out: string[] = []
  const seen = new Set<string>()
  for (const rawName of parsed.data.concepts) {
    const name = rawName.replace(/\s+/g, ' ').trim().slice(0, 80)
    if (name.length < 2) continue
    const key = titleKey(name)
    if (key && seen.has(key)) continue
    seen.add(key)
    out.push(name)
    if (out.length >= want) break
  }
  return out
}

export type VisualBrief = {
  central: string
  branches: { label: string; children: string[] }[]
}

export type SanitizedCard = {
  title: string
  category: string
  explanation: string
  keyPoints: string[]
  summary: string
  importance: number
  color: CardColor
  visualBrief: VisualBrief
}

function clean(s: string, max: number) {
  return stripLinks(s.replace(/\s+/g, ' ').trim().slice(0, max))
}

// Audit N-L5: generated card text must never carry links/phone/email-style
// contact points (a prompt-injected model could try to steer students to
// external destinations). URLs are replaced with a neutral marker.
const LINK_PATTERN = /(?:https?:\/\/|www\.)\S+|\b[\w.+-]+@[\w-]+\.[\w.]{2,}\b/gi
function stripLinks(s: string): string {
  return s.replace(LINK_PATTERN, '[link removed]').replace(/\s{2,}/g, ' ').trim()
}

function clampInt(n: number, min: number, max: number, fallback: number) {
  if (!Number.isFinite(n)) return fallback
  return Math.min(max, Math.max(min, Math.round(n)))
}

function stableHash(s: string) {
  let h = 0
  for (let i = 0; i < s.length; i++) {
    h = (h * 31 + s.charCodeAt(i)) | 0
  }
  return Math.abs(h)
}

export function titleKey(title: string) {
  return title.toLowerCase().replace(/[^a-z0-9 ]/g, '').replace(/\s+/g, ' ').trim()
}

// Enforces every field limit the prompts promise, repairs common defects.
export function sanitizeCard(raw: unknown): SanitizedCard | null {
  const parsed = llmCardLooseSchema.safeParse(raw)
  if (!parsed.success) return null
  const c = parsed.data

  const title = clean(c.title, 120) || 'Untitled concept'
  const category = clean(c.category, 40) || 'Concept'
  const explanation = stripLinks(c.explanation.replace(/\s*\n\s*/g, ' ').trim().slice(0, 1500))

  let keyPoints = Array.from(
    new Set(c.keyPoints.map((k) => clean(k, 120)).filter((k) => k.length > 2))
  ).slice(0, 7)
  if (keyPoints.length < 4 && explanation) {
    // Repair: derive points from the explanation's sentences.
    const sentences = explanation.split(/(?<=[.!?])\s+/).filter((s) => s.length > 12)
    for (const s of sentences) {
      if (keyPoints.length >= 5) break
      const point = clean(s.replace(/^[A-Za-z ]{0,24}:\s*/, ''), 110)
      if (!keyPoints.some((k) => titleKey(k) === titleKey(point))) keyPoints.push(point)
    }
  }

  const summary = clean(c.summary, 200) || clean(explanation.split(/(?<=[.!?])\s+/)[0] || '', 200)

  const color: CardColor = (CARD_COLORS as readonly string[]).includes(c.color)
    ? (c.color as CardColor)
    : CARD_COLORS[stableHash(title) % CARD_COLORS.length]

  // Visual brief — clamp counts/lengths, repair if unusable.
  const central = clean(c.visualBrief.central, 60) || title
  let branches = c.visualBrief.branches
    .map((b) => ({
      label: clean(b.label, 50),
      children: Array.from(
        new Set(b.children.map((ch) => clean(ch, 40)).filter(Boolean))
      ).slice(0, 3),
    }))
    .filter((b) => b.label.length > 1)
    .slice(0, 6)
  if (branches.length < 3) {
    branches = keyPoints.slice(0, 5).map((k) => {
      const words = k.split(' ')
      return { label: words.slice(0, 3).join(' '), children: [] as string[] }
    })
  }

  return {
    title,
    category,
    explanation,
    keyPoints,
    summary,
    importance: clampInt(c.importance, 1, 5, 3),
    color,
    visualBrief: { central, branches },
  }
}

// Roadmap sanitizer: keep only phases with valid card ids, recompute minutes.
export function sanitizeRoadmap(
  raw: unknown,
  validCardIds: Set<string>
): {
  title: string
  description: string
  totalMinutes: number
  phases: { name: string; goal: string; minutes: number; cardIds: string[]; tips: string[] }[]
} {
  const parsed = roadmapLooseSchema.safeParse(raw)
  const data = parsed.success ? parsed.data : null

  const covered = new Set<string>()
  const phases: { name: string; goal: string; minutes: number; cardIds: string[]; tips: string[] }[] = []
  for (const phase of data?.phases ?? []) {
    const ids = Array.from(
      new Set(phase.cardIds.filter((id) => validCardIds.has(id) && !covered.has(id)))
    )
    if (ids.length === 0 && phases.length > 0) continue
    ids.forEach((id) => covered.add(id))
    phases.push({
      name: clean(phase.name, 60) || `Phase ${phases.length + 1}`,
      goal: clean(phase.goal, 200),
      minutes: clampInt(phase.minutes, 5, 600, 30),
      cardIds: ids,
      tips: phase.tips.map((t) => clean(t, 140)).filter(Boolean).slice(0, 3),
    })
  }
  // Guarantee full coverage: dump any missed cards into the last phase.
  const missing = Array.from(validCardIds).filter((id) => !covered.has(id))
  if (missing.length > 0) {
    if (phases.length === 0) {
      phases.push({ name: 'Review', goal: '', minutes: missing.length * 6, cardIds: missing, tips: [] })
    } else {
      phases[phases.length - 1].cardIds.push(...missing)
    }
  }
  const totalMinutes =
    phases.reduce((sum, p) => sum + p.minutes, 0) || phases.length * 30

  return {
    title: clean(data?.title ?? '', 100) || 'Study roadmap',
    description: clean(data?.description ?? '', 300),
    totalMinutes,
    phases,
  }
}
