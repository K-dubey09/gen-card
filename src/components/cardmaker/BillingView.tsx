'use client'

import { useCallback, useEffect, useState } from 'react'
import { toast } from 'sonner'
import { AlertTriangle, Coins, CreditCard, ShieldCheck } from 'lucide-react'
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from '@/components/ui/card'
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table'
import { api, ApiClientError } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import type { TransactionRow } from '@/components/cardmaker/types'
import { ListSkeleton, PageShell, Spinner, formatDate } from '@/components/cardmaker/shared'

// Frontend copy of CREDIT_PACKAGES (config.ts is server-only).
const PACKAGES = [
  { id: 'starter', name: 'Starter', credits: 50, priceUsd: 5, note: 'Try it out' },
  { id: 'standard', name: 'Standard', credits: 150, priceUsd: 12, note: 'Most popular' },
  { id: 'pro', name: 'Pro', credits: 400, priceUsd: 25, note: 'Exam season' },
] as const

function txBadge(type: string) {
  switch (type) {
    case 'PURCHASE':
      return <Badge className="border-transparent bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-300">PURCHASE</Badge>
    case 'WELCOME':
      return <Badge variant="secondary">WELCOME</Badge>
    case 'USAGE':
      return <Badge className="border-transparent bg-amber-100 text-amber-800 dark:bg-amber-950 dark:text-amber-300">USAGE</Badge>
    case 'REFUND':
      return <Badge variant="outline">REFUND</Badge>
    case 'ADMIN_GRANT':
      return <Badge variant="outline">ADMIN GRANT</Badge>
    default:
      return <Badge variant="secondary">{type}</Badge>
  }
}

export function BillingView() {
  const updateCredits = useAppStore((s) => s.updateCredits)

  const [balance, setBalance] = useState<number | null>(null)
  const [transactions, setTransactions] = useState<TransactionRow[] | null>(null)
  const [txCursor, setTxCursor] = useState<string | null>(null)
  const [loadingTxMore, setLoadingTxMore] = useState(false)
  const [loading, setLoading] = useState(true)
  const [paymentsDisabled, setPaymentsDisabled] = useState(false)
  const [buying, setBuying] = useState<string | null>(null)

  const load = useCallback(async () => {
    const res = await api<{
      balance: number
      transactions: TransactionRow[]
      nextCursor: string | null
    }>('/api/credits')
    setBalance(res.balance)
    setTransactions(res.transactions)
    setTxCursor(res.nextCursor)
    updateCredits(res.balance)
  }, [updateCredits])

  // Cursor pagination: append older transactions to the visible history.
  const loadMore = useCallback(async () => {
    if (!txCursor || loadingTxMore) return
    setLoadingTxMore(true)
    try {
      const res = await api<{ transactions: TransactionRow[]; nextCursor: string | null }>(
        `/api/credits?cursor=${encodeURIComponent(txCursor)}`
      )
      setTransactions((prev) => {
        if (!prev) return res.transactions
        const seen = new Set(prev.map((t) => t.id))
        return [...prev, ...res.transactions.filter((t) => !seen.has(t.id))]
      })
      setTxCursor(res.nextCursor)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Could not load more transactions')
    } finally {
      setLoadingTxMore(false)
    }
  }, [txCursor, loadingTxMore])

  useEffect(() => {
    load()
      .catch((err: unknown) =>
        toast.error(err instanceof Error ? err.message : 'Failed to load billing')
      )
      .finally(() => setLoading(false))
  }, [load])

  const buy = async (packageId: string) => {
    if (buying) return
    setBuying(packageId)
    try {
      const res = await api<{ url: string }>('/api/payments/checkout', {
        method: 'POST',
        body: JSON.stringify({ packageId }),
      })
      // Stripe-hosted checkout — navigate (assign, not href mutation, keeps
      // the react-hooks lint and the compiler happy).
      window.location.assign(res.url)
      return // navigating away
    } catch (err) {
      if (err instanceof ApiClientError && err.status === 503) {
        setPaymentsDisabled(true)
      }
      toast.error(err instanceof Error ? err.message : 'Checkout failed')
    } finally {
      setBuying(null)
    }
  }

  return (
    <PageShell>
      <div>
        <h1 className="text-2xl font-bold tracking-tight sm:text-3xl">Billing</h1>
        <p className="mt-1 text-sm text-muted-foreground">
          1 credit = 1 generated card. Failed generations are refunded automatically.
        </p>
      </div>

      <div className="mt-6 grid gap-4 lg:grid-cols-4">
        <Card className="lg:col-span-1">
          <CardContent className="flex h-full flex-col justify-between p-6">
            <div>
              <span className="flex items-center gap-1.5 text-sm text-muted-foreground">
                <Coins className="h-4 w-4 text-primary" aria-hidden="true" />
                Current balance
              </span>
              <p className="mt-2 text-4xl font-bold tabular-nums">
                {loading ? '—' : balance ?? 0}
              </p>
            </div>
            <p className="mt-3 text-xs text-muted-foreground">
              Credits never expire.
            </p>
          </CardContent>
        </Card>

        <div className="grid gap-4 sm:grid-cols-3 lg:col-span-3 lg:grid-cols-3">
          {PACKAGES.map((pkg) => (
            <Card key={pkg.id} className="flex flex-col">
              <CardHeader className="pb-2">
                <CardTitle className="text-base">{pkg.name}</CardTitle>
                <CardDescription>{pkg.note}</CardDescription>
              </CardHeader>
              <CardContent className="mt-auto">
                <p className="flex items-baseline gap-1">
                  <span className="text-2xl font-bold">${pkg.priceUsd}</span>
                  <span className="text-sm text-muted-foreground">
                    / {pkg.credits} credits
                  </span>
                </p>
                <Button
                  className="mt-3 h-11 w-full"
                  onClick={() => buy(pkg.id)}
                  disabled={paymentsDisabled || buying === pkg.id}
                >
                  {buying === pkg.id ? (
                    <Spinner className="mr-2" />
                  ) : (
                    <CreditCard className="mr-1.5 h-4 w-4" aria-hidden="true" />
                  )}
                  Buy credits
                </Button>
              </CardContent>
            </Card>
          ))}
        </div>
      </div>

      {paymentsDisabled && (
        <Alert className="mt-4">
          <AlertTriangle className="h-4 w-4" aria-hidden="true" />
          <AlertTitle>Payments not configured</AlertTitle>
          <AlertDescription>
            Set STRIPE_SECRET_KEY and STRIPE_WEBHOOK_SECRET in .env to enable
            checkout. Admins can grant credits from the admin console.
          </AlertDescription>
        </Alert>
      )}

      <section aria-label="Transactions" className="mt-8">
        <h2 className="mb-3 font-semibold">Transaction history</h2>
        {loading ? (
          <ListSkeleton rows={4} />
        ) : transactions && transactions.length > 0 ? (
          <div className="cm-scroll max-h-96 overflow-y-auto rounded-xl border">
            <Table>
              <TableHeader className="sticky top-0 bg-card">
                <TableRow>
                  <TableHead>Date</TableHead>
                  <TableHead>Type</TableHead>
                  <TableHead className="text-right">Amount</TableHead>
                  <TableHead className="text-right">Balance</TableHead>
                  <TableHead className="hidden sm:table-cell">Description</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {transactions.map((tx) => (
                  <TableRow key={tx.id}>
                    <TableCell className="whitespace-nowrap text-xs">
                      {formatDate(tx.createdAt)}
                    </TableCell>
                    <TableCell>{txBadge(tx.type)}</TableCell>
                    <TableCell
                      className={`text-right font-semibold tabular-nums ${
                        tx.amount >= 0
                          ? 'text-emerald-600 dark:text-emerald-400'
                          : 'text-red-600 dark:text-red-400'
                      }`}
                    >
                      {tx.amount >= 0 ? '+' : ''}
                      {tx.amount}
                    </TableCell>
                    <TableCell className="text-right tabular-nums">
                      {tx.balanceAfter}
                    </TableCell>
                    <TableCell className="hidden max-w-64 truncate text-xs text-muted-foreground sm:table-cell">
                      {tx.description ?? '—'}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </div>
        ) : (
          <p className="rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground">
            No transactions yet.
          </p>
        )}
        {transactions && transactions.length > 0 && txCursor && (
          <div className="mt-3 flex justify-center">
            <Button
              variant="outline"
              className="h-10"
              onClick={loadMore}
              disabled={loadingTxMore}
            >
              {loadingTxMore && <Spinner className="mr-2" />}
              Load older transactions
            </Button>
          </div>
        )}
        <p className="mt-2 flex items-center gap-1.5 text-xs text-muted-foreground">
          <ShieldCheck className="h-3.5 w-3.5 text-primary" aria-hidden="true" />
          Purchases are processed securely by Stripe and granted exactly once.
        </p>
      </section>
    </PageShell>
  )
}
