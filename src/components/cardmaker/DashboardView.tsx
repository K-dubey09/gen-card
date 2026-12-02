'use client'

import { useEffect, useState } from 'react'
import { toast } from 'sonner'
import {
  BookOpen,
  ChevronRight,
  Coins,
  Layers,
  Plus,
  Sparkles,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { DeckSummary, DocumentRow } from '@/components/cardmaker/types'
import {
  EmptyState,
  ListSkeleton,
  PageShell,
  StatSkeleton,
  StatusBadge,
  formatDate,
} from '@/components/cardmaker/shared'

type CreditsResponse = { balance: number }

export function DashboardView() {
  const user = useAppStore((s) => s.user)
  const setView = useAppStore((s) => s.setView)
  const setActiveCardSetId = useAppStore((s) => s.setActiveCardSetId)
  const setActiveDocumentId = useAppStore((s) => s.setActiveDocumentId)
  const updateCredits = useAppStore((s) => s.updateCredits)

  const [decks, setDecks] = useState<DeckSummary[] | null>(null)
  const [documents, setDocuments] = useState<DocumentRow[] | null>(null)
  const [deckTotal, setDeckTotal] = useState<number | null>(null)
  const [docTotal, setDocTotal] = useState<number | null>(null)
  const [cardsTotal, setCardsTotal] = useState<number | null>(null)
  const [balance, setBalance] = useState<number | null>(null)
  const [loading, setLoading] = useState(true)

  const openDeck = (deck: DeckSummary) => {
    setActiveCardSetId(deck.id)
    setView('cardset')
  }

  const startNewDeck = () => {
    setActiveDocumentId(null)
    setView('new')
  }

  useEffect(() => {
    let alive = true
    Promise.all([
      api<{ cardSets: DeckSummary[]; total: number; cardsTotal: number }>('/api/cardsets'),
      api<{ documents: DocumentRow[]; total: number }>('/api/documents'),
      api<CreditsResponse>('/api/credits'),
    ])
      .then(([deckRes, docRes, creditRes]) => {
        if (!alive) return
        setDecks(deckRes.cardSets)
        // Exact totals (not page-size-capped) keep the counters honest.
        setDeckTotal(deckRes.total)
        setCardsTotal(deckRes.cardsTotal)
        setDocuments(docRes.documents)
        setDocTotal(docRes.total)
        setBalance(creditRes.balance)
        updateCredits(creditRes.balance)
      })
      .catch((err: unknown) => {
        if (alive) {
          toast.error(err instanceof Error ? err.message : 'Failed to load dashboard')
        }
      })
      .finally(() => {
        if (alive) setLoading(false)
      })
    return () => {
      alive = false
    }
  }, [updateCredits])

  // Workflow consistency (data-design v1.2): while any deck is still
  // generating, keep the list live so statuses/balances update without a
  // manual refresh — mirrors the polling the deck view already does.
  const hasBusyDecks = decks?.some(
    (d) => d.status === 'PENDING' || d.status === 'PROCESSING'
  )
  useEffect(() => {
    if (!hasBusyDecks) return
    const timer = setInterval(async () => {
      try {
        const res = await api<{ cardSets: DeckSummary[]; total: number; cardsTotal: number }>(
          '/api/cardsets'
        )
        setDecks(res.cardSets)
        setDeckTotal(res.total)
        setCardsTotal(res.cardsTotal)
      } catch {
        // Transient network hiccup — keep showing the previous list.
      }
    }, 5000)
    return () => clearInterval(timer)
  }, [hasBusyDecks])

  const recentDecks = decks?.slice(0, 5) ?? []

  const stats = [
    {
      label: 'Credit balance',
      value: balance,
      icon: Coins,
      action: (
        <Button
          size="sm"
          variant="outline"
          className="h-8"
          onClick={() => setView('billing')}
        >
          Top up
        </Button>
      ),
    },
    { label: 'Study decks', value: deckTotal, icon: Layers },
    { label: 'Cards generated', value: cardsTotal, icon: Sparkles },
    { label: 'Documents', value: docTotal, icon: BookOpen },
  ]

  return (
    <PageShell>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">
            Welcome back, {user?.name?.split(' ')[0] ?? 'student'}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            Ready for a revision session? Your decks are waiting.
          </p>
        </div>
        <Button size="lg" className="h-11" onClick={startNewDeck}>
          <Plus aria-hidden="true" className="mr-1.5" />
          New study deck
        </Button>
      </div>

      <section aria-label="Statistics" className="mt-6 grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
        {loading
          ? Array.from({ length: 4 }, (_, i) => <StatSkeleton key={i} />)
          : stats.map((stat) => {
              const Icon = stat.icon
              return (
                <Card key={stat.label}>
                  <CardContent className="p-6">
                    <div className="flex items-center justify-between">
                      <span className="flex items-center gap-1.5 text-sm text-muted-foreground">
                        <Icon className="h-4 w-4" aria-hidden="true" />
                        {stat.label}
                      </span>
                      {stat.action}
                    </div>
                    <p className="mt-2 text-3xl font-bold tabular-nums">
                      {stat.value ?? 0}
                    </p>
                  </CardContent>
                </Card>
              )
            })}
      </section>

      <section aria-label="Recent decks" className="mt-8">
        <div className="mb-3 flex items-center justify-between">
          <h2 className="font-semibold">Recent decks</h2>
          {decks && decks.length > 5 && (
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setView('library')}
            >
              View all
              <ChevronRight className="h-4 w-4" aria-hidden="true" />
            </Button>
          )}
        </div>

        {loading ? (
          <ListSkeleton rows={3} />
        ) : decks && decks.length > 0 ? (
          <div className="space-y-2">
            {recentDecks.map((deck) => (
              <button
                key={deck.id}
                onClick={() => openDeck(deck)}
                className="flex min-h-11 w-full items-center justify-between gap-3 rounded-xl border bg-card px-4 py-3 text-left transition hover:bg-accent/50 hover:shadow-sm"
              >
                <div className="min-w-0">
                  <p className="truncate font-medium">{deck.title}</p>
                  <p className="mt-0.5 text-xs text-muted-foreground">
                    {deck.cardsGenerated}/{deck.numCardsRequested} cards ·{' '}
                    {formatDate(deck.createdAt)}
                  </p>
                </div>
                <div className="flex shrink-0 items-center gap-3">
                  <StatusBadge status={deck.status} />
                  <ChevronRight className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
                </div>
              </button>
            ))}
          </div>
        ) : (
          <EmptyState
            icon={Layers}
            title="No decks yet"
            subtitle="Paste your notes or upload a document and CardMaker will build your first deck of flashcards."
            action={
              <Button onClick={startNewDeck} className="h-11">
                <Plus aria-hidden="true" className="mr-1.5" />
                Create your first deck
              </Button>
            }
          />
        )}
      </section>
    </PageShell>
  )
}
