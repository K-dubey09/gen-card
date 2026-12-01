'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import {
  ArrowLeft,
  Coins,
  FileText,
  Image as ImageIcon,
  Sparkles,
  Upload,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import { Textarea } from '@/components/ui/textarea'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { DocumentFull } from '@/components/cardmaker/types'
import { PageShell, Spinner } from '@/components/cardmaker/shared'

// Frontend copies of APP limits (config.ts is server-only).
const MIN_CARDS = 3
const MAX_CARDS = 20
const MAX_PASTE_CHARS = 120_000
const MIN_CHARS = 80

const CARD_COUNTS = Array.from(
  { length: MAX_CARDS - MIN_CARDS + 1 },
  (_, i) => MIN_CARDS + i
)

function extToMode(name: string): 'pdf' | 'txt' | 'image' | null {
  const ext = name.toLowerCase().split('.').pop() ?? ''
  if (ext === 'pdf') return 'pdf'
  if (ext === 'txt') return 'txt'
  if (['jpg', 'jpeg', 'png'].includes(ext)) return 'image'
  return null
}

function prettyBytes(n: number): string {
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${Math.round(n / 1024)} KB`
  return `${(n / (1024 * 1024)).toFixed(1)} MB`
}

export function NewDocumentView() {
  const user = useAppStore((s) => s.user)
  const credits = user?.credits ?? 0
  const setView = useAppStore((s) => s.setView)
  const setActiveCardSetId = useAppStore((s) => s.setActiveCardSetId)
  const activeDocumentId = useAppStore((s) => s.activeDocumentId)
  const setActiveDocumentId = useAppStore((s) => s.setActiveDocumentId)

  const [mode, setMode] = useState<'paste' | 'file'>('paste')
  const [text, setText] = useState('')
  const [file, setFile] = useState<File | null>(null)
  const [title, setTitle] = useState('')
  const [numCards, setNumCards] = useState(8)
  const [submitting, setSubmitting] = useState(false)
  const [doc, setDoc] = useState<DocumentFull | null>(null)
  const [dragOver, setDragOver] = useState(false)
  const fileInputRef = useRef<HTMLInputElement>(null)

  const cost = numCards
  const insufficient = cost > credits

  // Preselected document (arriving from Library -> "Make deck").
  useEffect(() => {
    if (!activeDocumentId) {
      setDoc(null)
      return
    }
    let alive = true
    api<{ document: DocumentFull }>(`/api/documents/${activeDocumentId}`)
      .then((res) => {
        if (alive) setDoc(res.document)
      })
      .catch((err: unknown) => {
        if (!alive) return
        toast.error(err instanceof Error ? err.message : 'Document not found')
        setActiveDocumentId(null)
      })
    return () => {
      alive = false
    }
  }, [activeDocumentId, setActiveDocumentId])

  const pickFile = useCallback(
    (f: File | undefined | null) => {
      if (!f) return
      if (!extToMode(f.name)) {
        toast.error('Unsupported file — use a PDF, TXT, JPG or PNG file')
        return
      }
      setFile(f)
    },
    []
  )

  const generate = useCallback(
    async (documentId: string) => {
      const res = await api<{ cardSet: { id: string; status: string } }>(
        `/api/documents/${documentId}/generate`,
        { method: 'POST', body: JSON.stringify({ numCards }) }
      )
      setActiveCardSetId(res.cardSet.id)
      setView('cardset')
      toast.success('Generating cards — this can take a minute')
    },
    [numCards, setActiveCardSetId, setView]
  )

  const onSubmit = async () => {
    if (submitting) return

    if (doc) {
      setSubmitting(true)
      try {
        await generate(doc.id)
      } catch (err) {
        toast.error(err instanceof Error ? err.message : 'Could not start generation')
      } finally {
        setSubmitting(false)
      }
      return
    }

    if (mode === 'paste' && text.trim().length < MIN_CHARS) {
      toast.error(
        'Text is too short to make cards — need at least ~80 characters'
      )
      return
    }
    if (mode === 'file' && !file) {
      toast.error('Choose a PDF, TXT or image file first')
      return
    }
    if (insufficient) {
      toast.error(
        `Not enough credits — this deck costs ${cost}, you have ${credits}`
      )
      return
    }

    setSubmitting(true)
    try {
      const form = new FormData()
      if (title.trim()) form.append('title', title.trim())
      if (mode === 'paste') {
        form.append('mode', 'paste')
        form.append('text', text)
      } else if (file) {
        const fileMode = extToMode(file.name)
        if (!fileMode) {
          toast.error('Unsupported file — use a PDF, TXT, JPG or PNG file')
          setSubmitting(false)
          return
        }
        form.append('mode', fileMode)
        form.append('file', file)
      }
      const res = await api<{ document: { id: string } }>('/api/documents', {
        method: 'POST',
        body: form,
      })
      await generate(res.document.id)
    } catch (err) {
      const message = err instanceof Error ? err.message : 'Upload failed'
      toast.error(
        message.startsWith('Not enough credits')
          ? `${message} — your document was saved, open Library to retry`
          : message
      )
    } finally {
      setSubmitting(false)
    }
  }

  const goBack = () => {
    setActiveDocumentId(null)
    setView('dashboard')
  }

  return (
    <PageShell className="mx-auto max-w-2xl">
      <Button variant="ghost" size="sm" className="mb-3 -ml-2" onClick={goBack}>
        <ArrowLeft className="h-4 w-4" aria-hidden="true" />
        Back
      </Button>

      <Card>
        <CardHeader>
          <CardTitle className="flex items-center gap-2 text-xl">
            <Sparkles className="h-5 w-5 text-primary" aria-hidden="true" />
            {doc ? 'New study deck' : 'Create a study deck'}
          </CardTitle>
          <CardDescription>
            {doc ? (
              <>
                From document{' '}
                <span className="font-medium text-foreground">{doc.title}</span> (
                {doc.charCount.toLocaleString('en-US')} characters extracted)
              </>
            ) : (
              'Add your material, pick how many cards you want, and CardMaker does the rest.'
            )}
          </CardDescription>
        </CardHeader>
        <CardContent className="space-y-5">
          {!doc && (
            <Tabs value={mode} onValueChange={(v) => setMode(v as 'paste' | 'file')}>
              <TabsList className="grid w-full grid-cols-2">
                <TabsTrigger value="paste" className="h-10">
                  Paste text
                </TabsTrigger>
                <TabsTrigger value="file" className="h-10">
                  Upload file
                </TabsTrigger>
              </TabsList>

              <TabsContent value="paste" className="mt-4">
                <div className="space-y-1.5">
                  <Label htmlFor="paste-text">Your notes</Label>
                  <Textarea
                    id="paste-text"
                    value={text}
                    onChange={(e) =>
                      setText(e.target.value.slice(0, MAX_PASTE_CHARS))
                    }
                    placeholder="Paste lecture notes, a chapter summary or any study material…"
                    className="cm-scroll min-h-44 text-sm"
                    aria-describedby="paste-count"
                  />
                  <p
                    id="paste-count"
                    className={`text-xs ${text.trim().length > 0 && text.trim().length < MIN_CHARS ? 'text-destructive' : 'text-muted-foreground'}`}
                  >
                    {text.length.toLocaleString('en-US')} /{' '}
                    {MAX_PASTE_CHARS.toLocaleString('en-US')} characters
                    {text.trim().length > 0 &&
                      text.trim().length < MIN_CHARS &&
                      ' — need at least ~80'}
                  </p>
                </div>
              </TabsContent>

              <TabsContent value="file" className="mt-4">
                <input
                  ref={fileInputRef}
                  type="file"
                  accept=".pdf,.txt,.jpg,.jpeg,.png"
                  className="sr-only"
                  aria-label="Choose a file to upload"
                  onChange={(e) => pickFile(e.target.files?.[0])}
                />
                <button
                  type="button"
                  onClick={() => fileInputRef.current?.click()}
                  onDragOver={(e) => {
                    e.preventDefault()
                    setDragOver(true)
                  }}
                  onDragLeave={() => setDragOver(false)}
                  onDrop={(e) => {
                    e.preventDefault()
                    setDragOver(false)
                    pickFile(e.dataTransfer.files?.[0])
                  }}
                  className={`flex min-h-36 w-full flex-col items-center justify-center gap-2 rounded-xl border-2 border-dashed p-6 text-center transition ${
                    dragOver
                      ? 'border-primary bg-accent'
                      : 'border-border hover:border-primary/50 hover:bg-accent/50'
                  }`}
                  aria-label="Upload a file: click or drop a PDF, TXT or image here"
                >
                  {file ? (
                    <>
                      {extToMode(file.name) === 'image' ? (
                        <ImageIcon className="h-8 w-8 text-primary" aria-hidden="true" />
                      ) : (
                        <FileText className="h-8 w-8 text-primary" aria-hidden="true" />
                      )}
                      <p className="max-w-full truncate text-sm font-medium">{file.name}</p>
                      <p className="text-xs text-muted-foreground">
                        {prettyBytes(file.size)} — click to choose a different file
                      </p>
                    </>
                  ) : (
                    <>
                      <Upload className="h-8 w-8 text-muted-foreground" aria-hidden="true" />
                      <p className="text-sm font-medium">
                        Click to upload or drag and drop
                      </p>
                      <p className="text-xs text-muted-foreground">
                        PDF, TXT, JPG or PNG — text is extracted automatically
                        (photos of handwriting work too)
                      </p>
                    </>
                  )}
                </button>
              </TabsContent>
            </Tabs>
          )}

          <div className="space-y-1.5">
            <Label htmlFor="deck-title">
              Title <span className="font-normal text-muted-foreground">(optional)</span>
            </Label>
            <Input
              id="deck-title"
              value={title}
              onChange={(e) => setTitle(e.target.value.slice(0, 120))}
              placeholder={doc ? doc.title : 'e.g. Cell biology — week 3'}
              className="h-11"
              maxLength={120}
            />
          </div>

          <div className="space-y-1.5">
            <Label htmlFor="num-cards">Number of cards</Label>
            <Select
              value={String(numCards)}
              onValueChange={(v) => setNumCards(Number(v))}
            >
              <SelectTrigger id="num-cards" className="h-11 w-full sm:w-44">
                <SelectValue aria-label="Number of cards" />
              </SelectTrigger>
              <SelectContent className="max-h-64">
                {CARD_COUNTS.map((n) => (
                  <SelectItem key={n} value={String(n)}>
                    {n} cards
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
            <p
              className={`flex items-center gap-1.5 text-sm ${
                insufficient ? 'font-medium text-destructive' : 'text-muted-foreground'
              }`}
            >
              <Coins className="h-3.5 w-3.5" aria-hidden="true" />
              Costs {cost} credits · you have {credits}
              {insufficient && ' — top up in Billing'}
            </p>
          </div>

          <Button
            onClick={onSubmit}
            disabled={submitting || insufficient}
            className="h-11 w-full sm:w-auto sm:px-8"
            size="lg"
          >
            {submitting && <Spinner className="mr-2" />}
            {doc ? 'Generate cards' : 'Create deck'}
          </Button>
        </CardContent>
      </Card>
    </PageShell>
  )
}
