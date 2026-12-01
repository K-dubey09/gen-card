'use client'

import { Check } from 'lucide-react'
import { Badge } from '@/components/ui/badge'
import type { CardData } from '@/components/cardmaker/types'
import { ImportanceStars, colorHex } from '@/components/cardmaker/shared'

// Clickable flashcard face: colored top border, category, importance,
// summary and the first key points.
export function CardFace({
  card,
  onOpen,
}: {
  card: CardData
  onOpen: (card: CardData) => void
}) {
  return (
    <button
      onClick={() => onOpen(card)}
      className="w-full rounded-xl border bg-card p-4 text-left shadow-sm transition hover:-translate-y-0.5 hover:shadow-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      style={{ borderTop: `3px solid ${colorHex(card.color)}` }}
      aria-label={`Open card: ${card.title}`}
    >
      <div className="mb-2 flex items-center justify-between gap-2">
        <Badge variant="secondary" className="max-w-40 truncate">
          {card.category}
        </Badge>
        <ImportanceStars n={card.importance} />
      </div>
      <h3 className="font-semibold leading-snug">{card.title}</h3>
      <p className="mt-1 line-clamp-2 text-sm text-muted-foreground">
        {card.summary}
      </p>
      <ul className="mt-3 space-y-1.5">
        {card.keyPoints.slice(0, 3).map((point, i) => (
          <li key={i} className="flex items-start gap-1.5 text-sm">
            <Check
              className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary"
              aria-hidden="true"
            />
            <span className="line-clamp-1 text-foreground/90">{point}</span>
          </li>
        ))}
      </ul>
      {card.keyPoints.length > 3 && (
        <p className="mt-2 text-xs text-muted-foreground">
          +{card.keyPoints.length - 3} more key points
        </p>
      )}
    </button>
  )
}
