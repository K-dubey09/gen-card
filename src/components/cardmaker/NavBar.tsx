'use client'

import { useState } from 'react'
import { toast } from 'sonner'
import {
  ChevronRight,
  Coins,
  KeyRound,
  LayoutDashboard,
  Layers,
  Library,
  LogOut,
  Map,
  Menu,
  ShieldCheck,
  Sparkles,
  X,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu'
import { Sheet, SheetContent, SheetHeader, SheetTitle } from '@/components/ui/sheet'
import { api } from '@/lib/client-api'
import { useAppStore, type View } from '@/lib/store'
import { ChangePasswordDialog } from '@/components/cardmaker/ChangePasswordDialog'

const LINKS: Array<{ view: View; label: string; icon: typeof LayoutDashboard }> = [
  { view: 'dashboard', label: 'Dashboard', icon: LayoutDashboard },
  { view: 'new', label: 'New deck', icon: Layers },
  { view: 'library', label: 'Library', icon: Library },
  { view: 'roadmap', label: 'Roadmap', icon: Map },
  { view: 'billing', label: 'Billing', icon: Coins },
]

export function NavBar() {
  const user = useAppStore((s) => s.user)
  const view = useAppStore((s) => s.view)
  const setView = useAppStore((s) => s.setView)
  const setActiveDocumentId = useAppStore((s) => s.setActiveDocumentId)
  const setActiveRoadmapId = useAppStore((s) => s.setActiveRoadmapId)
  const reset = useAppStore((s) => s.reset)
  const [menuOpen, setMenuOpen] = useState(false)
  const [pwOpen, setPwOpen] = useState(false)

  const openPasswordDialog = () => {
    setMenuOpen(false)
    setPwOpen(true)
  }

  const go = (next: View) => {
    if (next === 'new') setActiveDocumentId(null)
    if (next === 'roadmap') setActiveRoadmapId(null)
    setView(next)
    setMenuOpen(false)
  }

  const signOut = async () => {
    try {
      await api('/api/auth/logout', { method: 'POST' })
    } catch {
      // Cookie may already be gone — clear locally regardless.
    }
    reset()
    toast.success('Signed out')
  }

  const initials =
    user?.name
      ?.split(/\s+/)
      .map((w) => w[0])
      .slice(0, 2)
      .join('')
      .toUpperCase() ||
    user?.email?.[0]?.toUpperCase() ||
    'U'

  return (
    <header className="sticky top-0 z-40 border-b bg-background/95 backdrop-blur supports-[backdrop-filter]:bg-background/80">
      <div className="mx-auto flex h-14 max-w-6xl items-center justify-between gap-2 px-4 sm:px-6">
        <button
          onClick={() => go('dashboard')}
          className="flex min-h-11 items-center gap-2 font-bold tracking-tight"
          aria-label="CardMaker — go to dashboard"
        >
          <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-primary text-primary-foreground">
            <Sparkles className="h-4 w-4" aria-hidden="true" />
          </span>
          <span className="text-lg">CardMaker</span>
        </button>

        <nav className="hidden items-center gap-1 md:flex" aria-label="Main navigation">
          {LINKS.map((link) => (
            <Button
              key={link.view}
              variant={view === link.view ? 'secondary' : 'ghost'}
              size="sm"
              className="h-9"
              onClick={() => go(link.view)}
            >
              {link.label}
            </Button>
          ))}
        </nav>

        <div className="flex items-center gap-2">
          <button
            onClick={() => go('billing')}
            className="flex h-9 items-center gap-1.5 rounded-full border bg-accent px-3 text-sm font-semibold transition hover:bg-accent/80"
            aria-label={`Credit balance: ${user?.credits ?? 0}. Open billing.`}
          >
            <Coins className="h-4 w-4 text-primary" aria-hidden="true" />
            <span>{user?.credits ?? 0}</span>
          </button>

          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <button
                className="hidden h-9 w-9 items-center justify-center rounded-full bg-secondary text-sm font-semibold transition hover:bg-secondary/80 md:flex"
                aria-label="Account menu"
              >
                {initials}
              </button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-56">
              <DropdownMenuLabel>
                <div className="font-medium">{user?.name}</div>
                <div className="truncate text-xs font-normal text-muted-foreground">
                  {user?.email}
                </div>
              </DropdownMenuLabel>
              <DropdownMenuSeparator />
              {user?.role === 'ADMIN' && (
                <DropdownMenuItem onClick={() => go('admin')}>
                  <ShieldCheck aria-hidden="true" /> Admin console
                </DropdownMenuItem>
              )}
              <DropdownMenuItem onClick={openPasswordDialog}>
                <KeyRound aria-hidden="true" /> Change password
              </DropdownMenuItem>
              <DropdownMenuItem onClick={signOut}>
                <LogOut aria-hidden="true" /> Sign out
              </DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>

          <Button
            variant="ghost"
            size="icon"
            className="md:hidden"
            aria-label="Open menu"
            onClick={() => setMenuOpen(true)}
          >
            <Menu className="h-5 w-5" aria-hidden="true" />
          </Button>
        </div>
      </div>

      <Sheet open={menuOpen} onOpenChange={setMenuOpen}>
        <SheetContent side="right" className="w-72 p-0">
          <SheetHeader className="border-b px-4 py-4 text-left">
            <SheetTitle className="flex items-center gap-2 text-base">
              <Sparkles className="h-4 w-4 text-primary" aria-hidden="true" />
              CardMaker
            </SheetTitle>
          </SheetHeader>
          <nav className="flex flex-col p-3" aria-label="Mobile navigation">
            {LINKS.map((link) => {
              const Icon = link.icon
              return (
                <button
                  key={link.view}
                  onClick={() => go(link.view)}
                  className={`flex min-h-11 items-center justify-between rounded-lg px-3 text-sm font-medium transition hover:bg-accent ${
                    view === link.view ? 'bg-accent' : ''
                  }`}
                >
                  <span className="flex items-center gap-3">
                    <Icon className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
                    {link.label}
                  </span>
                  <ChevronRight className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
                </button>
              )
            })}
            {user?.role === 'ADMIN' && (
              <button
                onClick={() => go('admin')}
                className="flex min-h-11 items-center gap-3 rounded-lg px-3 text-sm font-medium transition hover:bg-accent"
              >
                <ShieldCheck className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
                Admin console
              </button>
            )}
            <button
              onClick={openPasswordDialog}
              className="flex min-h-11 items-center gap-3 rounded-lg px-3 text-sm font-medium transition hover:bg-accent"
            >
              <KeyRound className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
              Change password
            </button>
            <button
              onClick={signOut}
              className="mt-2 flex min-h-11 items-center gap-3 rounded-lg px-3 text-sm font-medium text-destructive transition hover:bg-accent"
            >
              <LogOut className="h-4 w-4" aria-hidden="true" />
              Sign out
            </button>
          </nav>
          <button
            className="absolute right-4 top-4 rounded-md p-2 text-muted-foreground transition hover:bg-accent md:hidden"
            aria-label="Close menu"
            onClick={() => setMenuOpen(false)}
          >
            <X className="h-4 w-4" aria-hidden="true" />
          </button>
        </SheetContent>
      </Sheet>

      <ChangePasswordDialog open={pwOpen} onOpenChange={setPwOpen} />
    </header>
  )
}
