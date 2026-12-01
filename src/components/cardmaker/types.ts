// Client-side types for the CardMaker SPA (shapes returned by /api).

export type DeckSummary = {
  id: string
  title: string
  status: string
  cardsGenerated: number
  numCardsRequested: number
  creditsUsed: number
  favorite: boolean
  error?: string | null
  model?: string | null
  createdAt: string
  document?: { id: string; title: string } | null
}

export type VisualBrief = {
  central: string
  branches: { label: string; children: string[] }[]
}

export type CardData = {
  id: string
  order: number
  title: string
  category: string
  explanation: string
  keyPoints: string[]
  summary: string
  importance: number
  color: string
  visualBrief: VisualBrief
  svg: string | null
  hasAiImage: boolean
}

export type CardSetFull = DeckSummary & {
  cards: CardData[]
  document?: { id: string; title: string } | null
}

export type DocumentRow = {
  id: string
  title: string
  sourceType: string
  fileName?: string | null
  charCount: number
  pageCount?: number | null
  createdAt: string
  _count?: { cardSets: number }
}

export type DocumentFull = Omit<DocumentRow, '_count'> & {
  cardSets: Array<{
    id: string
    title: string
    status: string
    cardsGenerated: number
    favorite: boolean
    createdAt: string
  }>
}

export type RoadmapPhase = {
  name: string
  goal: string
  minutes: number
  cardIds: string[]
  tips: string[]
}

export type RoadmapData = {
  totalMinutes: number
  cardTitles: Record<string, string>
  phases: RoadmapPhase[]
}

export type RoadmapRow = {
  id: string
  title: string
  description?: string | null
  data: RoadmapData
  createdAt: string
  cardSet?: { id: string; title: string } | null
}

export type TransactionRow = {
  id: string
  type: string
  amount: number
  balanceAfter: number
  description?: string | null
  createdAt: string
}

export type AdminStats = {
  users: number
  documents: number
  cardSets: number
  cards: number
  creditsInCirculation: number
  purchases: number
  recentUsers: Array<{
    id: string
    name: string
    email: string
    role: string
    credits: number
    createdAt: string
  }>
}

export type AdminUser = {
  id: string
  name: string
  email: string
  role: string
  credits: number
  createdAt: string
  _count: { cardSets: number }
}
