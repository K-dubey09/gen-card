import { z } from 'zod'
import { db } from '@/lib/db'
import { ApiError, handle, jsonOk, nextPageCursor, paginationQuery, parseBody, readListPagination } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'
import { chatJSON } from '@/lib/llm'
import { ROADMAP_SYSTEM_PROMPT, buildRoadmapUserPrompt } from '@/lib/llm/prompts'
import { sanitizeRoadmap } from '@/lib/cards/schema'
import { rateLimitRoadmap } from '@/lib/rate-limit'

// GET /api/roadmaps — list the signed-in user's roadmaps (newest first).
export const GET = handle(async (req: Request) => {
  const user = await requireUser()
  const { limit, cursor } = readListPagination(req, APP.listPage)
  const roadmaps = await db.roadmap.findMany({
    where: { userId: user.id },
    orderBy: { createdAt: 'desc' },
    ...paginationQuery(limit, cursor),
    include: { cardSet: { select: { id: true, title: true } } },
  })
  return jsonOk({ roadmaps, nextCursor: nextPageCursor(roadmaps, limit) })
})

const createSchema = z.object({
  cardSetId: z.string().min(1, 'cardSetId is required'),
})

// POST /api/roadmaps — build a phased study plan for a READY deck via the LLM.
export const POST = handle(async (req: Request) => {
  const user = await requireUser()
  // Free LLM endpoint — throttle per user per hour (audit N-H2).
  rateLimitRoadmap(user)
  const body = await parseBody(req, createSchema)

  const cardSet = await db.cardSet.findFirst({
    where: { id: body.cardSetId, userId: user.id },
    select: { id: true, status: true, _count: { select: { cards: true } } },
  })
  if (!cardSet) throw new ApiError(404, 'Deck not found')
  if (cardSet.status !== 'READY' || cardSet._count.cards < 1) {
    throw new ApiError(400, 'Generate cards before creating a roadmap')
  }

  const cards = await db.card.findMany({
    where: { cardSetId: cardSet.id },
    orderBy: { order: 'asc' },
    select: {
      id: true,
      title: true,
      category: true,
      importance: true,
      summary: true,
    },
  })

  let raw: unknown
  try {
    raw = await chatJSON(ROADMAP_SYSTEM_PROMPT, buildRoadmapUserPrompt(cards), {
      retries: 2,
    })
  } catch {
    throw new ApiError(
      502,
      'Could not build a study plan — the AI service did not respond'
    )
  }

  const plan = sanitizeRoadmap(raw, new Set(cards.map((c) => c.id)))
  if (plan.phases.length === 0) {
    throw new ApiError(502, 'Could not build a study plan from these cards')
  }

  // Embed id -> title lookup so the client can render card chips without
  // loading the whole deck.
  const data = {
    ...plan,
    cardTitles: Object.fromEntries(cards.map((c) => [c.id, c.title])),
  }

  const roadmap = await db.roadmap.create({
    data: {
      userId: user.id,
      cardSetId: cardSet.id,
      title: plan.title,
      description: plan.description,
      data,
    },
    include: { cardSet: { select: { id: true, title: true } } },
  })

  return jsonOk({ roadmap }, 201)
})
