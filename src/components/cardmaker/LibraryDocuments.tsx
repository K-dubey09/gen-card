'use client'

import {
  FileInput,
  FileText,
  Image as ImageIcon,
  Layers,
  Trash2,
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
import type { DocumentRow } from '@/components/cardmaker/types'
import { formatDate } from '@/components/cardmaker/shared'

function sourceIcon(sourceType: string) {
  switch (sourceType) {
    case 'IMAGE':
      return ImageIcon
    case 'PASTE':
      return FileInput
    default:
      return FileText
  }
}

export function DocumentsTab({
  documents,
  onMakeDeck,
  onDelete,
}: {
  documents: DocumentRow[]
  onMakeDeck: (doc: DocumentRow) => void
  onDelete: (doc: DocumentRow) => void
}) {
  return (
    <div className="cm-scroll max-h-96 space-y-2 overflow-y-auto rounded-xl border p-2 sm:max-h-[28rem]">
      {documents.map((doc) => {
        const Icon = sourceIcon(doc.sourceType)
        const deckCount = doc._count?.cardSets ?? 0
        return (
          <div
            key={doc.id}
            className="flex items-center gap-3 rounded-lg border bg-card px-3 py-2.5 transition hover:bg-accent/40"
          >
            <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-accent">
              <Icon className="h-4.5 w-4.5 text-accent-foreground" aria-hidden="true" />
            </span>
            <div className="min-w-0 flex-1">
              <p className="truncate text-sm font-medium">{doc.title}</p>
              <p className="mt-0.5 truncate text-xs text-muted-foreground">
                {doc.sourceType} · {doc.charCount.toLocaleString('en-US')} chars
                {doc.pageCount ? ` · ${doc.pageCount} pages` : ''} ·{' '}
                {deckCount} {deckCount === 1 ? 'deck' : 'decks'} ·{' '}
                {formatDate(doc.createdAt)}
              </p>
            </div>
            <div className="flex shrink-0 items-center gap-1.5">
              <Button
                size="sm"
                variant="outline"
                className="h-9"
                onClick={() => onMakeDeck(doc)}
              >
                <Layers className="mr-1 h-3.5 w-3.5" aria-hidden="true" />
                Make deck
              </Button>
              <AlertDialog>
                <AlertDialogTrigger asChild>
                  <Button
                    size="sm"
                    variant="ghost"
                    className="h-9 px-2 text-muted-foreground hover:text-destructive"
                    aria-label={`Delete document ${doc.title}`}
                  >
                    <Trash2 className="h-4 w-4" aria-hidden="true" />
                  </Button>
                </AlertDialogTrigger>
                <AlertDialogContent>
                  <AlertDialogHeader>
                    <AlertDialogTitle>Delete this document?</AlertDialogTitle>
                    <AlertDialogDescription>
                      "{doc.title}" will be removed. Decks already generated from
                      it are kept — they just lose their source link.
                    </AlertDialogDescription>
                  </AlertDialogHeader>
                  <AlertDialogFooter>
                    <AlertDialogCancel className="h-10">Cancel</AlertDialogCancel>
                    <AlertDialogAction
                      className="h-10 bg-destructive text-white hover:bg-destructive/90"
                      onClick={() => onDelete(doc)}
                    >
                      Delete document
                    </AlertDialogAction>
                  </AlertDialogFooter>
                </AlertDialogContent>
              </AlertDialog>
            </div>
          </div>
        )
      })}
    </div>
  )
}
