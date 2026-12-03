'use client'

import { useCallback, useEffect, useState } from 'react'
import { toast } from 'sonner'
import {
  AlertCircle,
  ArrowLeft,
  Coins,
  Map as MapIcon,
  Star,
  Trash2,
  Wand2,
} from 'lucide-react'
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
  AlertDialogTrigger,
} from '@/components/ui/alert-dialog'
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { CardData, CardSetFull } from '@/components/cardmaker/types'
import {
  CardGridSkeleton,
  PageShell,
  Spinner,
  StatusBadge,
  formatDate,
} from '@/components/cardmaker/shared'
import { CardFace } from '@/components/cardmaker/CardFace'
import { CardDetailDialog } from '@/components/cardmaker/CardDetailDialog'

const BUSY_STATUSES = ['PENDING', 'PROCESSING']

export function CardSetView() {
  const activeCardSetId = useAppStore((s) => s.activeCardSetId)
  const setView = useAppStore((s) => s.setView)
  const setActiveCardSetId = useAppStore((s) => s.setActiveCardSetId)
  const setActiveRoadmapId = useAppStore((s) => s.setActiveRoadmapId)
  const updateCredits = useAppStore((s) => s.updateCredits)

  const [cardSet, setCardSet] = useState<CardSetFull | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [detailCard, setDetailCard] = useState<CardData | null>(null)
  const [planLoading, setPlanLoading] = useState(false)

  const load = useCallback(async () => {
    if (!activeCardSetId) return
    try {
      const res = await api<{ cardSet: CardSetFull }>(
        `/api/cardsets/${activeCardSetId}`
      )
      setCardSet(res.cardSet)
      setLoadError(null)
    } catch (err) {
      setLoadError(err instanceof Error ? err.message : 'Failed to load deck')
    }
  }, [activeCardSetId])

  useEffect(() => {
    setCardSet(null)
    setLoadError(null)
    load()
  }, [load])

  const busy = cardSet ? BUSY_STATUSES.includes(cardSet.status) : false

  // Poll while the deck is generating.
  useEffect(() => {
    if (!busy) return
    const timer = setInterval(() => {
      load()
    }, 2500)
    return () => clearInterval(timer)
  }, [busy, load])

  const toggleFavorite = async () => {
    if (!cardSet) return
    const next = !cardSet.favorite
    setCardSet({ ...cardSet, favorite: next })
    try {
      await api(`/api/cardsets/${cardSet.id}`, {
        method: 'PATCH',
        body: JSON.stringify({ favorite: next }),
      })
    } catch (err) {
      setCardSet((prev) => (prev ? { ...prev, favorite: !next } : prev))
      toast.error(err instanceof Error ? err.message : 'Could not update favorite')
    }
  }

  const createPlan = async () => {
    if (!cardSet || planLoading) return
    setPlanLoading(true)
    try {
      const res = await api<{ roadmap: { id: string } }>('/api/roadmaps', {
        method: 'POST',
        body: JSON.stringify({ cardSetId: cardSet.id }),
      })
      setActiveRoadmapId(res.roadmap.id)
      setView('roadmap')
      toast.success('Study plan created — open the Roadmap tab to follow it')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not create study plan')
    } finally {
      setPlanLoading(false)
    }
  }

  const deleteDeck = async () => {
    if (!cardSet) return
    try {
      await api(`/api/cardsets/${cardSet.id}`, { method: 'DELETE' })
      toast.success(`Deleted "${cardSet.title}"`)
      setActiveCardSetId(null)
      setView('library')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not delete deck')
    }
  }

  const goBack = () => {
    setActiveCardSetId(null)
    setView('library')
  }

  if (!activeCardSetId) {
    return (
      <PageShell>
        <Alert>
          <AlertCircle className="h-4 w-4" aria-hidden="true" />
          <AlertTitle>No deck selected</AlertTitle>
          <AlertDescription>Pick a deck from your library first.</AlertDescription>
        </Alert>
        <Button variant="outline" className="mt-4 h-11" onClick={goBack}>
          <ArrowLeft className="mr-1.5 h-4 w-4" aria-hidden="true" />
          Back to library
        </Button>
      </PageShell>
    )
  }

  const failed = (cardSet?.status ?? '') === 'FAILED' || loadError !== null
  const showSkeleton = !cardSet && !loadError

  return (
    <PageShell>
      <Button variant="ghost" size="sm" className="mb-3 -ml-2" onClick={goBack}>
        <ArrowLeft className="h-4 w-4" aria-hidden="true" />
        Back to library
      </Button>

      {showSkeleton && (
        <div className="space-y-4">
          <div className="h-9 w-72 animate-pulse rounded-lg bg-muted" />
          <CardGridSkeleton count={4} />
        </div>
      )}

      {cardSet && (
        <>
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="min-w-0">
              <div className="flex flex-wrap items-center gap-2.5">
                <h1 className="text-2xl font-bold tracking-tight">
                  {cardSet.title}
                </h1>
                <StatusBadge status={cardSet.status} />
                <button
                  onClick={toggleFavorite}
                  className="rounded-md p-1 transition hover:bg-accent"
                  aria-label={
                    cardSet.favorite
                      ? 'Remove from favorites'
                      : 'Add to favorites'
                  }
                  aria-pressed={cardSet.favorite}
                >
                  <Star
                    className={`h-5 w-5 ${
                      cardSet.favorite
                        ? 'fill-amber-400 text-amber-400'
                        : 'text-muted-foreground'
                    }`}
                    aria-hidden="true"
                  />
                </button>
              </div>
              <p className="mt-1 text-sm text-muted-foreground">
                {cardSet.model ? `Model: ${cardSet.model} · ` : ''}
                {cardSet.cardsGenerated} cards · {cardSet.creditsUsed} credits
                used · created {formatDate(cardSet.createdAt)}
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              {cardSet.status === 'READY' && (
                <Button
                  className="h-11"
                  onClick={createPlan}
                  disabled={planLoading}
                >
                  {planLoading ? (
                    <Spinner className="mr-2" />
                  ) : (
                    <MapIcon className="mr-1.5 h-4 w-4" aria-hidden="true" />
                  )}
                  Create study plan
                </Button>
              )}
              <AlertDialog>
                <AlertDialogTrigger asChild>
                  <Button
                    variant="ghost"
                    className="h-11 text-destructive hover:text-destructive"
                    aria-label="Delete deck"
                  >
                    <Trash2 className="h-4 w-4" aria-hidden="true" />
                    Delete
                  </Button>
                </AlertDialogTrigger>
                <AlertDialogContent>
                  <AlertDialogHeader>
                    <AlertDialogTitle>Delete this deck?</AlertDialogTitle>
                    <AlertDialogDescription>
                      "{cardSet.title}" and its {cardSet.cardsGenerated} cards
                      will be permanently removed.
                    </AlertDialogDescription>
                  </AlertDialogHeader>
                  <AlertDialogFooter>
                    <AlertDialogCancel className="h-10">Cancel</AlertDialogCancel>
                    <AlertDialogAction
                      className="h-10 bg-destructive text-white hover:bg-destructive/90"
                      onClick={deleteDeck}
                    >
                      Delete deck
                    </AlertDialogAction>
                  </AlertDialogFooter>
                </AlertDialogContent>
              </AlertDialog>
            </div>
          </div>

          {failed && (
            <Alert variant="destructive" className="mt-5">
              <AlertCircle className="h-4 w-4" aria-hidden="true" />
              <AlertTitle>Card generation failed</AlertTitle>
              <AlertDescription>
                {cardSet?.error || loadError}
                {cardSet?.status === 'FAILED' &&
                  ' — your credits were refunded automatically.'}
              </AlertDescription>
            </Alert>
          )}

          {busy && (
            <div className="mt-5">
              <p className="mb-3 flex items-center gap-2 text-sm text-muted-foreground">
                <Spinner />
                Generating cards with AI — usually takes under a minute…
              </p>
              <CardGridSkeleton count={4} />
            </div>
          )}

          {cardSet.status === 'READY' && cardSet.cards.length > 0 && (
            <div className="mt-5 grid gap-4 md:grid-cols-2">
              {cardSet.cards.map((card) => (
                <CardFace key={card.id} card={card} onOpen={setDetailCard} />
              ))}
            </div>
          )}

          {cardSet.status === 'READY' && cardSet.cards.length === 0 && !failed && (
            <p className="mt-6 rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground">
              This deck is marked ready but has no cards.
            </p>
          )}

          <p className="mt-8 flex items-center gap-1.5 text-xs text-muted-foreground">
            <Coins className="h-3.5 w-3.5" aria-hidden="true" />
            Tip: open any card to see its full mind map and generate an AI
            illustration.
            <Wand2 className="h-3.5 w-3.5" aria-hidden="true" />
          </p>
        </>
      )}

      <CardDetailDialog
        card={detailCard}
        open={detailCard !== null}
        onOpenChange={(openState) => {
          if (!openState) setDetailCard(null)
        }}
      />
    </PageShell>
  )
}
