'use client'

import type { ReactNode } from 'react'
import { Badge } from '@/components/ui/badge'
import { Skeleton } from '@/components/ui/skeleton'
import { Loader2, Star, type LucideIcon } from 'lucide-react'

// Shared building blocks for all CardMaker views.

const COLOR_HEXES: Record<string, string> = {
  emerald: '#059669',
  teal: '#0d9488',
  amber: '#d97706',
  rose: '#e11d48',
  violet: '#7c3aed',
  cyan: '#0891b2',
  orange: '#ea580c',
  lime: '#65a30d',
}

export function colorHex(color: string): string {
  return COLOR_HEXES[color] ?? COLOR_HEXES.emerald
}

export function PageShell({
  children,
  className = '',
}: {
  children: ReactNode
  className?: string
}) {
  return (
    <div className={`mx-auto w-full max-w-6xl px-4 py-6 sm:px-6 sm:py-8 ${className}`}>
      {children}
    </div>
  )
}

export function StatusBadge({ status }: { status: string }) {
  if (status === 'READY') {
    return (
      <Badge className="border-transparent bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-300">
        READY
      </Badge>
    )
  }
  if (status === 'PROCESSING') {
    return (
      <Badge className="border-transparent bg-amber-100 text-amber-800 dark:bg-amber-950 dark:text-amber-300">
        PROCESSING
      </Badge>
    )
  }
  if (status === 'FAILED') {
    return <Badge variant="destructive">FAILED</Badge>
  }
  return <Badge variant="secondary">PENDING</Badge>
}

export function ImportanceStars({
  n,
  className = '',
}: {
  n: number
  className?: string
}) {
  const clamped = Math.min(5, Math.max(1, Math.round(n)))
  return (
    <span
      className={`inline-flex items-center gap-0.5 ${className}`}
      role="img"
      aria-label={`Importance ${clamped} of 5`}
    >
      {Array.from({ length: 5 }, (_, i) => (
        <Star
          key={i}
          aria-hidden="true"
          className={`h-3.5 w-3.5 ${
            i < clamped
              ? 'fill-amber-400 text-amber-400'
              : 'text-muted-foreground/30'
          }`}
        />
      ))}
    </span>
  )
}

export function Spinner({ className = '' }: { className?: string }) {
  return <Loader2 aria-hidden="true" className={`h-4 w-4 animate-spin ${className}`} />
}

export function EmptyState({
  icon: Icon,
  title,
  subtitle,
  action,
}: {
  icon: LucideIcon
  title: string
  subtitle?: string
  action?: ReactNode
}) {
  return (
    <div className="flex flex-col items-center justify-center rounded-xl border border-dashed px-6 py-10 text-center">
      <div className="mb-3 flex h-12 w-12 items-center justify-center rounded-full bg-accent">
        <Icon aria-hidden="true" className="h-6 w-6 text-accent-foreground" />
      </div>
      <p className="font-medium">{title}</p>
      {subtitle && (
        <p className="mt-1 max-w-sm text-sm text-muted-foreground">{subtitle}</p>
      )}
      {action && <div className="mt-4">{action}</div>}
    </div>
  )
}

export function CardGridSkeleton({ count = 4 }: { count?: number }) {
  return (
    <div className="grid gap-4 md:grid-cols-2">
      {Array.from({ length: count }, (_, i) => (
        <Skeleton key={i} className="h-44 rounded-xl" />
      ))}
    </div>
  )
}

export function ListSkeleton({ rows = 4, className = '' }: { rows?: number; className?: string }) {
  return (
    <div className={`space-y-3 ${className}`}>
      {Array.from({ length: rows }, (_, i) => (
        <Skeleton key={i} className="h-16 rounded-lg" />
      ))}
    </div>
  )
}

export function StatSkeleton() {
  return (
    <div className="rounded-xl border bg-card p-6">
      <Skeleton className="h-4 w-24" />
      <Skeleton className="mt-3 h-8 w-16" />
    </div>
  )
}

export function formatDate(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return d.toLocaleDateString('en-US', {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
  })
}
