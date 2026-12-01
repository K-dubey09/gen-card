'use client'

import { useCallback, useEffect, useState } from 'react'
import { toast } from 'sonner'
import {
  BookOpen,
  Coins,
  Layers,
  Search,
  ShieldAlert,
  ShoppingBag,
  Sparkles,
  Users,
} from 'lucide-react'
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert'
import { Card, CardContent } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { AdminStats, AdminUser } from '@/components/cardmaker/types'
import {
  ListSkeleton,
  PageShell,
  StatSkeleton,
  formatDate,
} from '@/components/cardmaker/shared'
import { AdminUsersTable } from '@/components/cardmaker/AdminUsersTable'

export function AdminView() {
  const user = useAppStore((s) => s.user)

  const [stats, setStats] = useState<AdminStats | null>(null)
  const [users, setUsers] = useState<AdminUser[] | null>(null)
  const [query, setQuery] = useState('')
  const [loading, setLoading] = useState(true)

  const loadUsers = useCallback(async (q: string) => {
    const res = await api<{ users: AdminUser[] }>(
      `/api/admin/users${q ? `?q=${encodeURIComponent(q)}` : ''}`
    )
    setUsers(res.users)
  }, [])

  const loadStats = useCallback(async () => {
    const res = await api<AdminStats>('/api/admin/stats')
    setStats(res)
  }, [])

  useEffect(() => {
    if (user?.role !== 'ADMIN') return
    Promise.all([loadStats(), loadUsers('')])
      .catch((err: unknown) =>
        toast.error(err instanceof Error ? err.message : 'Failed to load admin data')
      )
      .finally(() => setLoading(false))
  }, [user?.role, loadStats, loadUsers])

  // Debounced search.
  useEffect(() => {
    if (user?.role !== 'ADMIN') return
    const t = setTimeout(() => {
      loadUsers(query.trim()).catch((err: unknown) =>
        toast.error(err instanceof Error ? err.message : 'Search failed')
      )
    }, 300)
    return () => clearTimeout(t)
  }, [query, user?.role, loadUsers])

  const refreshAll = useCallback(async () => {
    await Promise.all([loadStats(), loadUsers(query.trim())]).catch(() => {})
  }, [loadStats, loadUsers, query])

  if (user?.role !== 'ADMIN') {
    return (
      <PageShell className="mx-auto max-w-lg">
        <Alert>
          <ShieldAlert className="h-4 w-4" aria-hidden="true" />
          <AlertTitle>Admin access required</AlertTitle>
          <AlertDescription>
            This console is only available to administrator accounts.
          </AlertDescription>
        </Alert>
      </PageShell>
    )
  }

  const statCards = [
    { label: 'Users', value: stats?.users, icon: Users },
    { label: 'Documents', value: stats?.documents, icon: BookOpen },
    { label: 'Decks', value: stats?.cardSets, icon: Layers },
    { label: 'Cards', value: stats?.cards, icon: Sparkles },
    { label: 'Credits in circulation', value: stats?.creditsInCirculation, icon: Coins },
    { label: 'Purchases', value: stats?.purchases, icon: ShoppingBag },
  ]

  return (
    <PageShell>
      <div>
        <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">
          Admin console
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Platform statistics and user management.
        </p>
      </div>

      <section aria-label="Platform statistics" className="mt-6 grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
        {loading || !stats
          ? Array.from({ length: 6 }, (_, i) => <StatSkeleton key={i} />)
          : statCards.map((stat) => {
              const Icon = stat.icon
              return (
                <Card key={stat.label}>
                  <CardContent className="p-6">
                    <span className="flex items-center gap-1.5 text-sm text-muted-foreground">
                      <Icon className="h-4 w-4" aria-hidden="true" />
                      {stat.label}
                    </span>
                    <p className="mt-2 text-3xl font-bold tabular-nums">
                      {stat.value ?? 0}
                    </p>
                  </CardContent>
                </Card>
              )
            })}
      </section>

      <section aria-label="User management" className="mt-8">
        <div className="mb-3 flex flex-wrap items-center justify-between gap-3">
          <h2 className="font-semibold">
            Users{' '}
            {users && (
              <span className="text-sm font-normal text-muted-foreground">
                ({users.length})
              </span>
            )}
          </h2>
          <div className="relative w-full sm:w-64">
            <Search
              className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground"
              aria-hidden="true"
            />
            <Input
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="Search by email…"
              className="h-11 pl-9"
              aria-label="Search users by email"
            />
          </div>
        </div>

        {loading || !users ? (
          <ListSkeleton rows={5} />
        ) : (
          <AdminUsersTable users={users} onChanged={refreshAll} />
        )}
      </section>
    </PageShell>
  )
}
