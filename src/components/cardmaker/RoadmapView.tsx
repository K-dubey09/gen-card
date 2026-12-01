'use client'

import { useCallback, useEffect, useState } from 'react'
import { toast } from 'sonner'
import {
  ArrowLeft,
  Clock,
  Lightbulb,
  Map as MapIcon,
  Trash2,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { Badge } from '@/components/ui/badge'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { RoadmapData, RoadmapRow } from '@/components/cardmaker/types'
import {
  EmptyState,
  ListSkeleton,
  PageShell,
  Spinner,
  formatDate,
} from '@/components/cardmaker/shared'

export function RoadmapView() {
  const activeRoadmapId = useAppStore((s) => s.activeRoadmapId)
  const setActiveRoadmapId = useAppStore((s) => s.setActiveRoadmapId)
  const setView = useAppStore((s) => s.setView)
  const setActiveCardSetId = useAppStore((s) => s.setActiveCardSetId)

  const [roadmaps, setRoadmaps] = useState<RoadmapRow[] | null>(null)
  const [loading, setLoading] = useState(true)
  const [deleting, setDeleting] = useState<string | null>(null)

  const load = useCallback(async () => {
    const res = await api<{ roadmaps: RoadmapRow[] }>('/api/roadmaps')
    setRoadmaps(res.roadmaps)
  }, [])

  useEffect(() => {
    load()
      .catch((err: unknown) =>
        toast.error(err instanceof Error ? err.message : 'Failed to load roadmaps')
      )
      .finally(() => setLoading(false))
  }, [load])

  const selected = activeRoadmapId
    ? roadmaps?.find((r) => r.id === activeRoadmapId) ?? null
    : null

  const deleteRoadmap = async (roadmap: RoadmapRow) => {
    setDeleting(roadmap.id)
    try {
      await api(`/api/roadmaps/${roadmap.id}`, { method: 'DELETE' })
      setRoadmaps((prev) => prev?.filter((r) => r.id !== roadmap.id) ?? prev)
      if (activeRoadmapId === roadmap.id) setActiveRoadmapId(null)
      toast.success(`Deleted "${roadmap.title}"`)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not delete roadmap')
    } finally {
      setDeleting(null)
    }
  }

  const openDeck = (roadmap: RoadmapRow) => {
    if (!roadmap.cardSet) return
    setActiveCardSetId(roadmap.cardSet.id)
    setView('cardset')
  }

  const backToList = () => {
    setActiveRoadmapId(null)
  }

  if (loading) {
    return (
      <PageShell>
        <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">Study roadmaps</h1>
        <ListSkeleton rows={3} className="mt-6" />
      </PageShell>
    )
  }

  if (selected) {
    return <SelectedRoadmap roadmap={selected} onBack={backToList} onOpenDeck={openDeck} onDelete={deleteRoadmap} deleting={deleting === selected.id} />
  }

  if (activeRoadmapId) {
    return (
      <PageShell>
        <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">Study roadmap</h1>
        <p className="mt-2 text-sm text-muted-foreground">
          This roadmap no longer exists — it may have been deleted.
        </p>
        <Button variant="outline" className="mt-4 h-11" onClick={backToList}>
          <ArrowLeft className="mr-1.5 h-4 w-4" aria-hidden="true" />
          All roadmaps
        </Button>
      </PageShell>
    )
  }

  return (
    <PageShell>
      <div>
        <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">Study roadmaps</h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Phased revision plans generated from your decks.
        </p>
      </div>

      {roadmaps && roadmaps.length > 0 ? (
        <div className="cm-scroll mt-6 max-h-96 space-y-3 overflow-y-auto rounded-xl border p-2 sm:max-h-[30rem]">
          {roadmaps.map((roadmap) => (
            <div
              key={roadmap.id}
              className="flex flex-wrap items-center justify-between gap-3 rounded-lg border bg-card px-4 py-3 transition hover:bg-accent/40"
            >
              <button
                onClick={() => setActiveRoadmapId(roadmap.id)}
                className="min-w-0 flex-1 text-left"
                aria-label={`Open roadmap ${roadmap.title}`}
              >
                <p className="truncate font-medium">{roadmap.title}</p>
                <p className="mt-0.5 flex items-center gap-2 text-xs text-muted-foreground">
                  <Clock className="h-3.5 w-3.5" aria-hidden="true" />
                  {roadmap.data?.totalMinutes ?? 0} min
                  {roadmap.cardSet && ` · from "${roadmap.cardSet.title}"`} ·{' '}
                  {formatDate(roadmap.createdAt)}
                </p>
              </button>
              <div className="flex shrink-0 items-center gap-1.5">
                <Button
                  size="sm"
                  variant="outline"
                  className="h-9"
                  onClick={() => setActiveRoadmapId(roadmap.id)}
                >
                  Open
                </Button>
                <Button
                  size="sm"
                  variant="ghost"
                  className="h-9 px-2 text-muted-foreground hover:text-destructive"
                  aria-label={`Delete roadmap ${roadmap.title}`}
                  onClick={() => deleteRoadmap(roadmap)}
                  disabled={deleting === roadmap.id}
                >
                  {deleting === roadmap.id ? (
                    <Spinner />
                  ) : (
                    <Trash2 className="h-4 w-4" aria-hidden="true" />
                  )}
                </Button>
              </div>
            </div>
          ))}
        </div>
      ) : (
        <div className="mt-6">
          <EmptyState
            icon={MapIcon}
            title="No roadmaps yet"
            subtitle="Open a READY deck and press Create study plan — CardMaker turns its cards into a phased revision plan."
            action={
              <Button className="h-11" onClick={() => setView('library')}>
                Browse decks
              </Button>
            }
          />
        </div>
      )}
    </PageShell>
  )
}

function SelectedRoadmap({
  roadmap,
  onBack,
  onOpenDeck,
  onDelete,
  deleting,
}: {
  roadmap: RoadmapRow
  onBack: () => void
  onOpenDeck: (roadmap: RoadmapRow) => void
  onDelete: (roadmap: RoadmapRow) => void
  deleting: boolean
}) {
  const data: RoadmapData | null = roadmap.data ?? null
  const phases = data?.phases ?? []
  const cardTitles = data?.cardTitles ?? {}

  return (
    <PageShell className="mx-auto max-w-3xl">
      <Button variant="ghost" size="sm" className="mb-3 -ml-2" onClick={onBack}>
        <ArrowLeft className="h-4 w-4" aria-hidden="true" />
        All roadmaps
      </Button>

      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">
            {roadmap.title}
          </h1>
          {roadmap.description && (
            <p className="mt-1 max-w-xl text-sm text-muted-foreground">
              {roadmap.description}
            </p>
          )}
          <p className="mt-2 flex items-center gap-2 text-sm text-muted-foreground">
            <Clock className="h-4 w-4" aria-hidden="true" />
            {data?.totalMinutes ?? 0} minutes total ·{' '}
            {phases.length} {phases.length === 1 ? 'phase' : 'phases'}
            {roadmap.cardSet && (
              <>
                {' · from '}
                <button
                  onClick={() => onOpenDeck(roadmap)}
                  className="font-medium text-foreground underline decoration-dotted hover:text-primary"
                >
                  {roadmap.cardSet.title}
                </button>
              </>
            )}
          </p>
        </div>
        <Button
          variant="ghost"
          className="h-11 text-destructive hover:text-destructive"
          onClick={() => onDelete(roadmap)}
          disabled={deleting}
          aria-label="Delete roadmap"
        >
          {deleting ? <Spinner /> : <Trash2 className="h-4 w-4" aria-hidden="true" />}
          Delete
        </Button>
      </div>

      <ol className="mt-8 space-y-6">
        {phases.map((phase, i) => (
          <li key={i} className="relative pl-12">
            {i < phases.length - 1 && (
              <span
                className="absolute left-5 top-11 h-[calc(100%-2.75rem)] w-px bg-border"
                aria-hidden="true"
              />
            )}
            <span className="absolute left-0 top-0 flex h-10 w-10 items-center justify-center rounded-full bg-primary text-sm font-bold text-primary-foreground">
              {i + 1}
            </span>
            <Card>
              <CardContent className="p-5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <h2 className="font-semibold">{phase.name}</h2>
                  <Badge variant="outline" className="gap-1">
                    <Clock className="h-3.5 w-3.5" aria-hidden="true" />
                    {phase.minutes} min
                  </Badge>
                </div>
                {phase.goal && (
                  <p className="mt-1.5 text-sm text-muted-foreground">{phase.goal}</p>
                )}
                {phase.tips.length > 0 && (
                  <ul className="mt-3 space-y-1.5">
                    {phase.tips.map((tip, ti) => (
                      <li key={ti} className="flex items-start gap-2 text-sm">
                        <Lightbulb
                          className="mt-0.5 h-4 w-4 shrink-0 text-amber-500"
                          aria-hidden="true"
                        />
                        <span>{tip}</span>
                      </li>
                    ))}
                  </ul>
                )}
                {phase.cardIds.length > 0 && (
                  <div className="mt-3">
                    <p className="mb-1.5 text-xs font-semibold text-muted-foreground">
                      Cards in this phase
                    </p>
                    <div className="flex flex-wrap gap-1.5">
                      {phase.cardIds.map((cardId) => (
                        <Badge key={cardId} variant="secondary" className="font-normal">
                          {cardTitles[cardId] ?? 'Card'}
                        </Badge>
                      ))}
                    </div>
                  </div>
                )}
              </CardContent>
            </Card>
          </li>
        ))}
      </ol>
    </PageShell>
  )
}
