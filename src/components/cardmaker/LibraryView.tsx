'use client'

import { useCallback, useEffect, useState } from 'react'
import { toast } from 'sonner'
import {
  Layers,
  Library as LibraryIcon,
  Plus,
  Star,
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
import { Button } from '@/components/ui/button'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { DocumentRow, DeckSummary } from '@/components/cardmaker/types'
import {
  EmptyState,
  ListSkeleton,
  PageShell,
  Spinner,
  StatusBadge,
  formatDate,
} from '@/components/cardmaker/shared'
import { DocumentsTab } from '@/components/cardmaker/LibraryDocuments'

const BUSY_STATUSES = ['PENDING', 'PROCESSING']

type DeckPage = { cardSets: DeckSummary[]; nextCursor: string | null }
type DocPage = { documents: DocumentRow[]; nextCursor: string | null }

export function LibraryView() {
  const setView = useAppStore((s) => s.setView)
  const setActiveCardSetId = useAppStore((s) => s.setActiveCardSetId)
  const setActiveDocumentId = useAppStore((s) => s.setActiveDocumentId)

  const [decks, setDecks] = useState<DeckSummary[] | null>(null)
  const [documents, setDocuments] = useState<DocumentRow[] | null>(null)
  const [deckCursor, setDeckCursor] = useState<string | null>(null)
  const [docCursor, setDocCursor] = useState<string | null>(null)
  const [loadingDecksMore, setLoadingDecksMore] = useState(false)
  const [loadingDocsMore, setLoadingDocsMore] = useState(false)
  const [loading, setLoading] = useState(true)

  const load = useCallback(async () => {
    const [deckRes, docRes] = await Promise.all([
      api<DeckPage>('/api/cardsets'),
      api<DocPage>('/api/documents'),
    ])
    setDecks(deckRes.cardSets)
    setDeckCursor(deckRes.nextCursor)
    setDocuments(docRes.documents)
    setDocCursor(docRes.nextCursor)
  }, [])

  useEffect(() => {
    load()
      .catch((err: unknown) =>
        toast.error(err instanceof Error ? err.message : 'Failed to load library')
      )
      .finally(() => setLoading(false))
  }, [load])

  const busy = decks?.some((d) => BUSY_STATUSES.includes(d.status)) ?? false

  // Cursor pagination: append the next page to whatever is already shown.
  const loadMoreDecks = useCallback(async () => {
    if (!deckCursor || loadingDecksMore) return
    setLoadingDecksMore(true)
    try {
      const res = await api<DeckPage>(
        `/api/cardsets?cursor=${encodeURIComponent(deckCursor)}`
      )
      setDecks((prev) => {
        if (!prev) return res.cardSets
        const seen = new Set(prev.map((d) => d.id))
        return [...prev, ...res.cardSets.filter((d) => !seen.has(d.id))]
      })
      setDeckCursor(res.nextCursor)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not load more decks')
    } finally {
      setLoadingDecksMore(false)
    }
  }, [deckCursor, loadingDecksMore])

  const loadMoreDocuments = useCallback(async () => {
    if (!docCursor || loadingDocsMore) return
    setLoadingDocsMore(true)
    try {
      const res = await api<DocPage>(
        `/api/documents?cursor=${encodeURIComponent(docCursor)}`
      )
      setDocuments((prev) => {
        if (!prev) return res.documents
        const seen = new Set(prev.map((d) => d.id))
        return [...prev, ...res.documents.filter((d) => !seen.has(d.id))]
      })
      setDocCursor(res.nextCursor)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not load more documents')
    } finally {
      setLoadingDocsMore(false)
    }
  }, [docCursor, loadingDocsMore])

  // Poll while any deck is still generating.
  useEffect(() => {
    if (!busy) return
    const timer = setInterval(() => {
      load().catch(() => {
        // Transient poll failures are silent; the next tick retries.
      })
    }, 4000)
    return () => clearInterval(timer)
  }, [busy, load])

  const openDeck = (deck: DeckSummary) => {
    setActiveCardSetId(deck.id)
    setView('cardset')
  }

  const toggleFavorite = async (deck: DeckSummary) => {
    const next = !deck.favorite
    setDecks((prev) =>
      prev?.map((d) => (d.id === deck.id ? { ...d, favorite: next } : d)) ?? prev
    )
    try {
      await api(`/api/cardsets/${deck.id}`, {
        method: 'PATCH',
        body: JSON.stringify({ favorite: next }),
      })
    } catch (err) {
      setDecks((prev) =>
        prev?.map((d) => (d.id === deck.id ? { ...d, favorite: !next } : d)) ?? prev
      )
      toast.error(err instanceof Error ? err.message : 'Could not update favorite')
    }
  }

  const deleteDeck = async (deck: DeckSummary) => {
    try {
      await api(`/api/cardsets/${deck.id}`, { method: 'DELETE' })
      setDecks((prev) => prev?.filter((d) => d.id !== deck.id) ?? prev)
      toast.success(`Deleted "${deck.title}"`)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not delete deck')
    }
  }

  const makeDeckFromDoc = (doc: DocumentRow) => {
    setActiveDocumentId(doc.id)
    setView('new')
  }

  const deleteDocument = async (doc: DocumentRow) => {
    try {
      await api(`/api/documents/${doc.id}`, { method: 'DELETE' })
      setDocuments((prev) => prev?.filter((d) => d.id !== doc.id) ?? prev)
      toast.success('Document deleted — its decks are kept')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not delete document')
    }
  }

  const startNewDeck = () => {
    setActiveDocumentId(null)
    setView('new')
  }

  return (
    <PageShell>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">Library</h1>
          <p className="mt-1 text-sm text-muted-foreground">
            Your decks and source documents in one place.
          </p>
        </div>
        <Button className="h-11" onClick={startNewDeck}>
          <Plus className="mr-1.5" aria-hidden="true" />
          New deck
        </Button>
      </div>

      <Tabs defaultValue="decks" className="mt-6">
        <TabsList className="grid w-full max-w-xs grid-cols-2">
          <TabsTrigger value="decks" className="h-10">
            Decks
          </TabsTrigger>
          <TabsTrigger value="documents" className="h-10">
            Documents
          </TabsTrigger>
        </TabsList>

        <TabsContent value="decks" className="mt-4">
          {loading ? (
            <ListSkeleton rows={4} />
          ) : decks && decks.length > 0 ? (
            <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
              {decks.map((deck) => (
                <div
                  key={deck.id}
                  className="flex flex-col rounded-xl border bg-card p-4 transition hover:shadow-md"
                >
                  <div className="flex items-start justify-between gap-2">
                    <button
                      onClick={() => openDeck(deck)}
                      className="min-w-0 text-left"
                      aria-label={`Open deck ${deck.title}`}
                    >
                      <p className="truncate font-semibold hover:underline">
                        {deck.title}
                      </p>
                    </button>
                    <button
                      onClick={() => toggleFavorite(deck)}
                      className="rounded-md p-1 transition hover:bg-accent"
                      aria-label={
                        deck.favorite
                          ? `Remove ${deck.title} from favorites`
                          : `Add ${deck.title} to favorites`
                      }
                      aria-pressed={deck.favorite}
                    >
                      <Star
                        className={`h-4.5 w-4.5 ${
                          deck.favorite
                            ? 'fill-amber-400 text-amber-400'
                            : 'text-muted-foreground'
                        }`}
                        aria-hidden="true"
                      />
                    </button>
                  </div>
                  <p className="mt-1 text-xs text-muted-foreground">
                    {deck.cardsGenerated}/{deck.numCardsRequested} cards ·{' '}
                    {deck.creditsUsed} credits · {formatDate(deck.createdAt)}
                  </p>
                  <div className="mt-2">
                    <StatusBadge status={deck.status} />
                  </div>
                  <div className="mt-3 flex items-center gap-2 pt-1">
                    <Button
                      size="sm"
                      className="h-9 flex-1"
                      onClick={() => openDeck(deck)}
                    >
                      Open
                    </Button>
                    <AlertDialog>
                      <AlertDialogTrigger asChild>
                        <Button
                          size="sm"
                          variant="ghost"
                          className="h-9 text-destructive hover:text-destructive"
                        >
                          Delete
                        </Button>
                      </AlertDialogTrigger>
                      <AlertDialogContent>
                        <AlertDialogHeader>
                          <AlertDialogTitle>Delete this deck?</AlertDialogTitle>
                          <AlertDialogDescription>
                            "{deck.title}" and its {deck.cardsGenerated} cards
                            will be permanently removed. Roadmaps based on it
                            lose their deck link.
                          </AlertDialogDescription>
                        </AlertDialogHeader>
                        <AlertDialogFooter>
                          <AlertDialogCancel className="h-10">
                            Cancel
                          </AlertDialogCancel>
                          <AlertDialogAction
                            className="h-10 bg-destructive text-white hover:bg-destructive/90"
                            onClick={() => deleteDeck(deck)}
                          >
                            Delete deck
                          </AlertDialogAction>
                        </AlertDialogFooter>
                      </AlertDialogContent>
                    </AlertDialog>
                  </div>
                </div>
              ))}
            </div>
          ) : (
            <EmptyState
              icon={Layers}
              title="No decks yet"
              subtitle="Decks you generate will appear here with their cards and status."
              action={
                <Button className="h-11" onClick={startNewDeck}>
                  <Plus className="mr-1.5" aria-hidden="true" />
                  Create your first deck
                </Button>
              }
            />
          )}
          {decks && decks.length > 0 && deckCursor && (
            <div className="mt-5 flex justify-center">
              <Button
                variant="outline"
                className="h-10"
                onClick={loadMoreDecks}
                disabled={loadingDecksMore}
              >
                {loadingDecksMore && <Spinner className="mr-2" />}
                Load more decks
              </Button>
            </div>
          )}
        </TabsContent>

        <TabsContent value="documents" className="mt-4">
          {loading ? (
            <ListSkeleton rows={4} />
          ) : documents && documents.length > 0 ? (
            <DocumentsTab
              documents={documents}
              onMakeDeck={makeDeckFromDoc}
              onDelete={deleteDocument}
            />
          ) : (
            <EmptyState
              icon={LibraryIcon}
              title="No documents yet"
              subtitle="Uploaded PDFs, text files, photos and pasted notes are stored here so you can generate more decks later."
            />
          )}
          {documents && documents.length > 0 && docCursor && (
            <div className="mt-5 flex justify-center">
              <Button
                variant="outline"
                className="h-10"
                onClick={loadMoreDocuments}
                disabled={loadingDocsMore}
              >
                {loadingDocsMore && <Spinner className="mr-2" />}
                Load more documents
              </Button>
            </div>
          )}
        </TabsContent>
      </Tabs>
    </PageShell>
  )
}
