'use client'

import { useEffect, useState } from 'react'
import { toast } from 'sonner'
import { Loader2, Sparkles } from 'lucide-react'
import { Toaster } from '@/components/ui/sonner'
import { api } from '@/lib/client-api'
import { useAppStore, type View } from '@/lib/store'
import { NavBar } from '@/components/cardmaker/NavBar'
import { LandingView } from '@/components/cardmaker/LandingView'
import { AuthView } from '@/components/cardmaker/AuthView'
import { DashboardView } from '@/components/cardmaker/DashboardView'
import { NewDocumentView } from '@/components/cardmaker/NewDocumentView'
import { LibraryView } from '@/components/cardmaker/LibraryView'
import { CardSetView } from '@/components/cardmaker/CardSetView'
import { RoadmapView } from '@/components/cardmaker/RoadmapView'
import { BillingView } from '@/components/cardmaker/BillingView'
import { AdminView } from '@/components/cardmaker/AdminView'

type MeResponse = {
  user: {
    id: string
    email: string
    name: string
    role: 'USER' | 'ADMIN'
    credits: number
    createdAt: string
  } | null
}

const VALID_URL_VIEWS: View[] = [
  'dashboard',
  'library',
  'new',
  'cardset',
  'roadmap',
  'billing',
  'admin',
]

function ViewRouter({ view }: { view: View }) {
  switch (view) {
    case 'landing':
      return <LandingView />
    case 'auth':
      return <AuthView />
    case 'dashboard':
      return <DashboardView />
    case 'library':
      return <LibraryView />
    case 'new':
      return <NewDocumentView />
    case 'cardset':
      return <CardSetView />
    case 'roadmap':
      return <RoadmapView />
    case 'billing':
      return <BillingView />
    case 'admin':
      return <AdminView />
    default:
      return <DashboardView />
  }
}

export default function Home() {
  const view = useAppStore((s) => s.view)
  const user = useAppStore((s) => s.user)
  const activeCardSetId = useAppStore((s) => s.activeCardSetId)
  const setView = useAppStore((s) => s.setView)
  const setUser = useAppStore((s) => s.setUser)
  const [booting, setBooting] = useState(true)

  // Bootstrap: consume Stripe redirect params, restore the session.
  useEffect(() => {
    const params = new URLSearchParams(window.location.search)
    const purchase = params.get('purchase')
    if (purchase === 'success') {
      toast.success('Payment complete — credits added')
    } else if (purchase === 'cancelled') {
      toast.info('Checkout cancelled — you were not charged')
    }
    const urlView = params.get('view') as View | null
    const hasParams = Boolean(purchase || urlView)
    if (hasParams) {
      window.history.replaceState({}, '', window.location.pathname)
    }

    let alive = true
    api<MeResponse>('/api/auth/me')
      .then((res) => {
        if (!alive) return
        if (res.user) {
          setUser({
            ...res.user,
            createdAt: new Date(res.user.createdAt),
          })
          if (urlView && VALID_URL_VIEWS.includes(urlView)) {
            setView(urlView)
          } else {
            setView('dashboard')
          }
        } else {
          setUser(null)
          setView('landing')
        }
      })
      .catch(() => {
        if (!alive) return
        setUser(null)
        setView('landing')
      })
      .finally(() => {
        if (alive) setBooting(false)
      })
    return () => {
      alive = false
    }
  }, [setUser, setView])

  // Guard views that need an active selection or a session.
  const effectiveView: View = (() => {
    if (!user) return view === 'auth' ? 'auth' : 'landing'
    if (view === 'cardset' && !activeCardSetId) return 'dashboard'
    return view
  })()

  return (
    <div className="flex min-h-screen flex-col bg-background">
      {user && effectiveView !== 'landing' && <NavBar />}

      <main className="flex-1">
        {booting ? (
          <div
            className="flex min-h-[60vh] items-center justify-center"
            role="status"
            aria-label="Loading CardMaker"
          >
            <div className="flex flex-col items-center gap-3">
              <span className="flex h-12 w-12 items-center justify-center rounded-xl bg-primary text-primary-foreground">
                <Sparkles className="h-5 w-5 animate-pulse" aria-hidden="true" />
              </span>
              <Loader2 className="h-4 w-4 animate-spin text-muted-foreground" aria-hidden="true" />
            </div>
          </div>
        ) : (
          <div key={effectiveView} className="animate-in fade-in duration-200">
            <ViewRouter view={effectiveView} />
          </div>
        )}
      </main>

      <footer className="mt-auto border-t py-4 pb-[max(1rem,env(safe-area-inset-bottom))] text-center text-xs text-muted-foreground">
        CardMaker — built for smarter revision
      </footer>

      <Toaster />
    </div>
  )
}
