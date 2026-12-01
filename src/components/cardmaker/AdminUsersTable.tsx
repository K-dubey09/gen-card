'use client'

import { useState } from 'react'
import { toast } from 'sonner'
import { ChevronDown } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/badge'
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu'
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table'
import { api } from '@/lib/client-api'
import type { AdminUser } from '@/components/cardmaker/types'
import { Spinner, formatDate } from '@/components/cardmaker/shared'

export function AdminUsersTable({
  users,
  onChanged,
}: {
  users: AdminUser[]
  onChanged: () => Promise<void>
}) {
  const [workingId, setWorkingId] = useState<string | null>(null)

  const patchUser = async (
    user: AdminUser,
    payload: { role?: 'USER' | 'ADMIN'; creditsDelta?: number; reason?: string },
    successMessage: string
  ) => {
    setWorkingId(user.id)
    try {
      const res = await api<{ user: AdminUser }>(`/api/admin/users/${user.id}`, {
        method: 'PATCH',
        body: JSON.stringify(payload),
      })
      toast.success(successMessage.replace('{credits}', String(res.user.credits)))
      await onChanged()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Update failed')
    } finally {
      setWorkingId(null)
    }
  }

  if (users.length === 0) {
    return (
      <p className="rounded-lg border border-dashed p-6 text-center text-sm text-muted-foreground">
        No users match this search.
      </p>
    )
  }

  return (
    <div className="cm-scroll max-h-96 overflow-y-auto rounded-xl border">
      <Table>
        <TableHeader className="sticky top-0 z-10 bg-card">
          <TableRow>
            <TableHead>Email</TableHead>
            <TableHead className="hidden sm:table-cell">Name</TableHead>
            <TableHead>Role</TableHead>
            <TableHead className="text-right">Credits</TableHead>
            <TableHead className="hidden text-right md:table-cell">Decks</TableHead>
            <TableHead className="hidden lg:table-cell">Joined</TableHead>
            <TableHead className="text-right">Actions</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {users.map((user) => (
            <TableRow key={user.id}>
              <TableCell className="max-w-52 truncate font-medium">
                {user.email}
              </TableCell>
              <TableCell className="hidden max-w-40 truncate sm:table-cell">
                {user.name}
              </TableCell>
              <TableCell>
                <Badge variant={user.role === 'ADMIN' ? 'default' : 'secondary'}>
                  {user.role}
                </Badge>
              </TableCell>
              <TableCell className="text-right font-semibold tabular-nums">
                {workingId === user.id ? (
                  <Spinner className="ml-auto" />
                ) : (
                  user.credits
                )}
              </TableCell>
              <TableCell className="hidden text-right tabular-nums md:table-cell">
                {user._count?.cardSets ?? 0}
              </TableCell>
              <TableCell className="hidden whitespace-nowrap text-xs text-muted-foreground lg:table-cell">
                {formatDate(user.createdAt)}
              </TableCell>
              <TableCell>
                <div className="flex items-center justify-end gap-1.5">
                  <Button
                    size="sm"
                    variant="outline"
                    className="h-8 px-2 text-xs"
                    disabled={workingId === user.id}
                    aria-label={`Grant 5 credits to ${user.email}`}
                    onClick={() =>
                      patchUser(
                        user,
                        { creditsDelta: 5 },
                        `Granted 5 credits — balance {credits}`
                      )
                    }
                  >
                    +5
                  </Button>
                  <Button
                    size="sm"
                    variant="outline"
                    className="h-8 px-2 text-xs"
                    disabled={workingId === user.id || user.credits < 5}
                    aria-label={`Deduct 5 credits from ${user.email}`}
                    onClick={() =>
                      patchUser(
                        user,
                        { creditsDelta: -5 },
                        `Deducted 5 credits — balance {credits}`
                      )
                    }
                  >
                    −5
                  </Button>
                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <Button
                        size="sm"
                        variant="ghost"
                        className="h-8 px-2"
                        disabled={workingId === user.id}
                        aria-label={`More actions for ${user.email}`}
                      >
                        <ChevronDown className="h-4 w-4" aria-hidden="true" />
                      </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="end">
                      {user.role === 'ADMIN' ? (
                        <DropdownMenuItem
                          onClick={() =>
                            patchUser(
                              user,
                              { role: 'USER' },
                              `${user.email} is now a regular user`
                            )
                          }
                        >
                          Make user
                        </DropdownMenuItem>
                      ) : (
                        <DropdownMenuItem
                          onClick={() =>
                            patchUser(
                              user,
                              { role: 'ADMIN' },
                              `${user.email} is now an admin`
                            )
                          }
                        >
                          Make admin
                        </DropdownMenuItem>
                      )}
                    </DropdownMenuContent>
                  </DropdownMenu>
                </div>
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  )
}
