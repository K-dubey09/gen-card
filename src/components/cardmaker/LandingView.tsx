'use client'

import {
  BookOpenCheck,
  Camera,
  FileText,
  Layers,
  ListChecks,
  Map,
  Sparkles,
  Upload,
} from 'lucide-react'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { useAppStore } from '@/lib/store'
import { PageShell } from '@/components/cardmaker/shared'

const FEATURES = [
  {
    icon: Upload,
    title: 'Upload anything',
    body: 'PDFs, plain-text notes or photos of handwritten pages — text is extracted for you.',
  },
  {
    icon: ListChecks,
    title: 'Structured cards',
    body: 'Every card has an explanation, key points, a one-line summary and an exam-relevance rating.',
  },
  {
    icon: Layers,
    title: 'Mind-map visuals',
    body: 'Deterministic SVG mind maps per card, plus an optional AI illustration on demand.',
  },
  {
    icon: Map,
    title: 'Revision roadmaps',
    body: 'Turn a finished deck into a phased study plan with goals, timing and technique tips.',
  },
]

const STEPS = [
  {
    icon: FileText,
    title: 'Add your material',
    body: 'Paste lecture notes or upload a PDF, TXT file or a photo of your handwritten notes.',
  },
  {
    icon: Sparkles,
    title: 'AI builds your deck',
    body: 'CardMaker reads the material and generates clean, exam-ready cards with mind-map visuals.',
  },
  {
    icon: BookOpenCheck,
    title: 'Revise smarter',
    body: 'Flip through cards, download mind maps, generate illustrations and follow a study roadmap.',
  },
]

// Static decorative preview — a mock mind map rendered with plain SVG/divs.
function MindMapPreview() {
  return (
    <div className="rounded-2xl border bg-card p-4 shadow-lg shadow-emerald-950/5 sm:p-6">
      <div className="mb-3 flex items-center justify-between">
        <span className="text-xs font-medium text-muted-foreground">
          Photosynthesis — mind map
        </span>
        <Badge variant="secondary" className="text-[10px]">
          Preview
        </Badge>
      </div>
      <svg
        viewBox="0 0 460 260"
        className="w-full"
        role="img"
        aria-label="Example mind map preview with Photosynthesis in the center"
      >
        <ellipse cx="230" cy="130" rx="150" ry="92" fill="none" stroke="#e2e8f0" strokeDasharray="2 7" />
        <path d="M230 130 Q 150 92 84 74" fill="none" stroke="#059669" strokeWidth="2" opacity="0.45" strokeLinecap="round" />
        <path d="M230 130 Q 320 92 380 74" fill="none" stroke="#059669" strokeWidth="2" opacity="0.45" strokeLinecap="round" />
        <path d="M230 130 Q 140 172 92 192" fill="none" stroke="#059669" strokeWidth="2" opacity="0.45" strokeLinecap="round" />
        <path d="M230 130 Q 316 176 372 194" fill="none" stroke="#059669" strokeWidth="2" opacity="0.45" strokeLinecap="round" />
        <g>
          <rect x="24" y="58" width="120" height="34" rx="10" fill="#ecfdf5" stroke="#059669" strokeWidth="1.5" />
          <text x="84" y="76" textAnchor="middle" fontSize="12.5" fontWeight="600" fill="#064e3b">Light reactions</text>
        </g>
        <g>
          <rect x="316" y="58" width="128" height="34" rx="10" fill="#ecfdf5" stroke="#059669" strokeWidth="1.5" />
          <text x="380" y="76" textAnchor="middle" fontSize="12.5" fontWeight="600" fill="#064e3b">Calvin cycle</text>
        </g>
        <g>
          <rect x="34" y="176" width="116" height="34" rx="10" fill="#ecfdf5" stroke="#059669" strokeWidth="1.5" />
          <text x="92" y="194" textAnchor="middle" fontSize="12.5" fontWeight="600" fill="#064e3b">Chloroplast</text>
        </g>
        <g>
          <rect x="312" y="178" width="120" height="34" rx="10" fill="#ecfdf5" stroke="#059669" strokeWidth="1.5" />
          <text x="372" y="196" textAnchor="middle" fontSize="12.5" fontWeight="600" fill="#064e3b">Outputs</text>
        </g>
        <g>
          <rect x="150" y="108" width="160" height="44" rx="22" fill="#059669" />
          <text x="230" y="131" textAnchor="middle" fontSize="16" fontWeight="700" fill="#ffffff">Photosynthesis</text>
        </g>
        <g>
          <rect x="40" y="24" width="88" height="22" rx="11" fill="#ffffff" stroke="#059669" strokeOpacity="0.35" />
          <text x="84" y="38" textAnchor="middle" fontSize="10.5" fill="#065f46">ATP</text>
        </g>
        <g>
          <rect x="334" y="24" width="88" height="22" rx="11" fill="#ffffff" stroke="#059669" strokeOpacity="0.35" />
          <text x="378" y="38" textAnchor="middle" fontSize="10.5" fill="#065f46">CO2 fixation</text>
        </g>
      </svg>
      <div className="mt-2 flex flex-wrap gap-2">
        <Badge variant="outline" className="text-[10px]">Definition</Badge>
        <Badge variant="outline" className="text-[10px]">Process</Badge>
        <Badge variant="outline" className="text-[10px]">Importance 5/5</Badge>
      </div>
    </div>
  )
}

export function LandingView() {
  const setView = useAppStore((s) => s.setView)
  const setAuthTab = useAppStore((s) => s.setAuthTab)

  const openAuth = (tab: 'signin' | 'register') => {
    setAuthTab(tab)
    setView('auth')
  }

  return (
    <PageShell className="py-8 sm:py-12">
      <section className="grid items-center gap-10 lg:grid-cols-2">
        <div>
          <Badge variant="secondary" className="mb-4 gap-1.5 px-3 py-1">
            <Sparkles className="h-3.5 w-3.5 text-primary" aria-hidden="true" />
            AI study companion
          </Badge>
          <h1 className="text-balance text-4xl font-bold leading-tight tracking-tight sm:text-5xl">
            Turn any study material into visual flashcards
          </h1>
          <p className="mt-4 max-w-lg text-pretty text-muted-foreground sm:text-lg">
            Upload a PDF, paste your notes or snap a photo of handwritten pages.
            CardMaker writes structured flashcards with mind-map visuals and
            phased revision roadmaps — so you revise concepts, not clutter.
          </p>
          <div className="mt-6 flex flex-wrap gap-3">
            <Button size="lg" className="h-11 px-6" onClick={() => openAuth('register')}>
              Get started
            </Button>
            <Button size="lg" variant="outline" className="h-11 px-6" onClick={() => openAuth('signin')}>
              Sign in
            </Button>
          </div>
          <p className="mt-3 text-sm text-muted-foreground">
            New accounts get free credits to try it out.
          </p>
        </div>
        <div className="order-first lg:order-none">
          <MindMapPreview />
        </div>
      </section>

      <section aria-label="Features" className="mt-16">
        <h2 className="text-center text-2xl font-semibold tracking-tight">
          Everything a revision session needs
        </h2>
        <div className="mt-6 grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
          {FEATURES.map((f) => {
            const Icon = f.icon
            return (
              <Card key={f.title} className="transition hover:shadow-md">
                <CardContent className="p-6">
                  <div className="mb-3 flex h-10 w-10 items-center justify-center rounded-lg bg-accent">
                    <Icon className="h-5 w-5 text-accent-foreground" aria-hidden="true" />
                  </div>
                  <h3 className="font-semibold">{f.title}</h3>
                  <p className="mt-1.5 text-sm text-muted-foreground">{f.body}</p>
                </CardContent>
              </Card>
            )
          })}
        </div>
      </section>

      <section aria-label="How it works" className="mt-16">
        <h2 className="text-center text-2xl font-semibold tracking-tight">
          How it works
        </h2>
        <div className="mt-6 grid gap-4 md:grid-cols-3">
          {STEPS.map((s, i) => {
            const Icon = s.icon
            return (
              <Card key={s.title}>
                <CardContent className="p-6">
                  <div className="flex items-center gap-3">
                    <span className="flex h-9 w-9 items-center justify-center rounded-full bg-primary/10 text-sm font-bold text-primary">
                      {i + 1}
                    </span>
                    <Icon className="h-5 w-5 text-muted-foreground" aria-hidden="true" />
                  </div>
                  <h3 className="mt-3 font-semibold">{s.title}</h3>
                  <p className="mt-1.5 text-sm text-muted-foreground">{s.body}</p>
                </CardContent>
              </Card>
            )
          })}
        </div>
      </section>

      <section className="mt-16">
        <div className="flex flex-col items-center gap-3 rounded-2xl border bg-accent/50 px-6 py-10 text-center">
          <Camera className="h-6 w-6 text-primary" aria-hidden="true" />
          <h2 className="text-xl font-semibold">Ready to revise smarter?</h2>
          <p className="max-w-md text-sm text-muted-foreground">
            Create an account, paste your notes and get your first deck of
            visual flashcards in about a minute.
          </p>
          <Button size="lg" className="mt-2 h-11 px-6" onClick={() => openAuth('register')}>
            Create your account
          </Button>
        </div>
      </section>
    </PageShell>
  )
}
