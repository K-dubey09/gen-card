'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { CheckCircle2, Download, ImageIcon, Sparkles } from 'lucide-react'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/badge'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import { api } from '@/lib/client-api'
import type { CardData } from '@/components/cardmaker/types'
import { ImportanceStars, Spinner } from '@/components/cardmaker/shared'

// The image API may return JPEG/PNG/WebP bytes depending on the provider —
// pick the right data-URL MIME from the base64 magic prefix.
function imageDataUrl(base64: string): string {
  if (base64.startsWith('/9j/')) return `data:image/jpeg;base64,${base64}`
  if (base64.startsWith('R0lGOD')) return `data:image/gif;base64,${base64}`
  if (base64.startsWith('UklGR')) return `data:image/webp;base64,${base64}`
  return `data:image/png;base64,${base64}`
}

export function CardDetailDialog({
  card,
  open,
  onOpenChange,
}: {
  card: CardData | null
  open: boolean
  onOpenChange: (open: boolean) => void
}) {
  const [tab, setTab] = useState<'card' | 'mindmap'>('card')
  const [aiImage, setAiImage] = useState<string | null>(null)
  const [imageLoading, setImageLoading] = useState(false)
  // Track which card we already auto-fetched, to avoid retry loops.
  const autoFetchedFor = useRef<string | null>(null)

  useEffect(() => {
    if (card) {
      setTab('card')
      setAiImage(null)
      autoFetchedFor.current = null
    }
  }, [card?.id])

  const fetchImage = useCallback(async () => {
    if (!card || imageLoading) return
    setImageLoading(true)
    try {
      const res = await api<{ aiImage: string }>(`/api/cards/${card.id}/image`, {
        method: 'POST',
      })
      setAiImage(res.aiImage)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Image generation failed')
    } finally {
      setImageLoading(false)
    }
  }, [card, imageLoading])

  // If an AI illustration already exists server-side, load it once when the
  // mind-map tab is opened.
  useEffect(() => {
    if (open && tab === 'mindmap' && card?.hasAiImage && !aiImage) {
      if (autoFetchedFor.current !== card.id) {
        autoFetchedFor.current = card.id
        fetchImage()
      }
    }
  }, [open, tab, card, aiImage, fetchImage])

  const downloadSvg = () => {
    if (!card?.svg) return
    const blob = new Blob([card.svg], { type: 'image/svg+xml' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `${card.title.replace(/[^a-z0-9]+/gi, '-').toLowerCase() || 'card'}.svg`
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
    toast.success('Mind map downloaded')
  }

  if (!card) return null

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="cm-scroll max-h-[85vh] max-w-2xl overflow-y-auto">
        <DialogHeader>
          <div className="flex flex-wrap items-center gap-2 pr-6">
            <DialogTitle className="text-lg">{card.title}</DialogTitle>
            <Badge variant="secondary">{card.category}</Badge>
            <ImportanceStars n={card.importance} />
          </div>
          <DialogDescription className="mt-1">
            {card.visualBrief?.central
              ? `Concept: ${card.visualBrief.central}`
              : 'Study card'}
          </DialogDescription>
        </DialogHeader>

        <Tabs value={tab} onValueChange={(v) => setTab(v as 'card' | 'mindmap')}>
          <TabsList className="grid w-full grid-cols-2">
            <TabsTrigger value="card" className="h-10">
              Card
            </TabsTrigger>
            <TabsTrigger value="mindmap" className="h-10">
              Mind map
            </TabsTrigger>
          </TabsList>

          <TabsContent value="card" className="mt-4 space-y-4">
            <section aria-label="Explanation">
              <h4 className="mb-1.5 text-sm font-semibold text-muted-foreground">
                Explanation
              </h4>
              <p className="whitespace-pre-line text-sm leading-relaxed">
                {card.explanation}
              </p>
            </section>

            <section aria-label="Key points">
              <h4 className="mb-1.5 text-sm font-semibold text-muted-foreground">
                Key points
              </h4>
              <ul className="space-y-2">
                {card.keyPoints.map((point, i) => (
                  <li key={i} className="flex items-start gap-2 text-sm">
                    <CheckCircle2
                      className="mt-0.5 h-4 w-4 shrink-0 text-primary"
                      aria-hidden="true"
                    />
                    <span>{point}</span>
                  </li>
                ))}
              </ul>
            </section>

            <section aria-label="Summary">
              <h4 className="mb-1.5 text-sm font-semibold text-muted-foreground">
                Summary
              </h4>
              <p className="rounded-lg bg-accent px-3 py-2.5 text-sm font-medium text-accent-foreground">
                {card.summary}
              </p>
            </section>
          </TabsContent>

          <TabsContent value="mindmap" className="mt-4 space-y-4">
            {card.svg ? (
              <div
                className="overflow-hidden rounded-lg border"
                role="img"
                aria-label={`Mind map for ${card.title}`}
                // Server-generated, sanitized SVG (renderMindMapSvg escapes text).
                dangerouslySetInnerHTML={{ __html: card.svg }}
              />
            ) : (
              <p className="rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground">
                No mind map was generated for this card.
              </p>
            )}

            {aiImage && (
              <img
                src={imageDataUrl(aiImage)}
                alt={`AI illustration for ${card.title}`}
                className="w-full rounded-lg border"
              />
            )}

            <div className="flex flex-wrap gap-2">
              {card.svg && (
                <Button variant="outline" className="h-10" onClick={downloadSvg}>
                  <Download className="mr-1.5 h-4 w-4" aria-hidden="true" />
                  Download SVG
                </Button>
              )}
              <Button
                className="h-10"
                onClick={fetchImage}
                disabled={imageLoading}
              >
                {imageLoading ? (
                  <Spinner className="mr-2" />
                ) : (
                  <ImageIcon className="mr-1.5 h-4 w-4" aria-hidden="true" />
                )}
                {card.hasAiImage
                  ? 'Load AI illustration'
                  : 'Generate AI illustration'}
              </Button>
            </div>
            {!aiImage && !imageLoading && (
              <p className="flex items-center gap-1.5 text-xs text-muted-foreground">
                <Sparkles className="h-3.5 w-3.5 text-primary" aria-hidden="true" />
                Generates a one-off illustration with AI and caches it on the card.
              </p>
            )}
          </TabsContent>
        </Tabs>
      </DialogContent>
    </Dialog>
  )
}
