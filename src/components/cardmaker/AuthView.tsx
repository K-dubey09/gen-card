'use client'

import { useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { z } from 'zod'
import { toast } from 'sonner'
import { Coins, Sparkles } from 'lucide-react'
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
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import { api } from '@/lib/client-api'
import { useAppStore } from '@/lib/store'
import { PageShell, Spinner } from '@/components/cardmaker/shared'

// Frontend copy of APP.welcomeCredits (config.ts is server-only).
const WELCOME_CREDITS = 10

type AuthUserResponse = {
  user: {
    id: string
    email: string
    name: string
    role: 'USER' | 'ADMIN'
    credits: number
  }
}

const signInSchema = z.object({
  email: z.email('Enter a valid email address'),
  password: z.string().min(1, 'Password is required'),
})

const registerSchema = z.object({
  name: z.string().min(1, 'Name is required').max(60, 'Name is too long'),
  email: z.email('Enter a valid email address'),
  password: z.string().min(8, 'Password must be at least 8 characters'),
})

type SignInValues = z.infer<typeof signInSchema>
type RegisterValues = z.infer<typeof registerSchema>

function SignInForm() {
  const setUser = useAppStore((s) => s.setUser)
  const setView = useAppStore((s) => s.setView)
  const {
    register,
    handleSubmit,
    formState: { errors, isSubmitting },
  } = useForm<SignInValues>({
    resolver: zodResolver(signInSchema),
    defaultValues: { email: '', password: '' },
  })

  const onSubmit = async (values: SignInValues) => {
    try {
      const res = await api<AuthUserResponse>('/api/auth/login', {
        method: 'POST',
        body: JSON.stringify(values),
      })
      setUser({ ...res.user, createdAt: new Date() })
      toast.success(`Welcome back, ${res.user.name}`)
      setView('dashboard')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Sign in failed')
    }
  }

  return (
    <form onSubmit={handleSubmit(onSubmit)} className="space-y-4" noValidate>
      <div className="space-y-1.5">
        <Label htmlFor="signin-email">Email</Label>
        <Input
          id="signin-email"
          type="email"
          autoComplete="email"
          placeholder="you@university.edu"
          className="h-11"
          {...register('email')}
        />
        {errors.email && (
          <p className="text-xs text-destructive" role="alert">
            {errors.email.message}
          </p>
        )}
      </div>
      <div className="space-y-1.5">
        <Label htmlFor="signin-password">Password</Label>
        <Input
          id="signin-password"
          type="password"
          autoComplete="current-password"
          placeholder="Your password"
          className="h-11"
          {...register('password')}
        />
        {errors.password && (
          <p className="text-xs text-destructive" role="alert">
            {errors.password.message}
          </p>
        )}
      </div>
      <Button type="submit" disabled={isSubmitting} className="h-11 w-full">
        {isSubmitting && <Spinner className="mr-2" />}
        Sign in
      </Button>
    </form>
  )
}

function RegisterForm() {
  const setUser = useAppStore((s) => s.setUser)
  const setView = useAppStore((s) => s.setView)
  const {
    register,
    handleSubmit,
    formState: { errors, isSubmitting },
  } = useForm<RegisterValues>({
    resolver: zodResolver(registerSchema),
    defaultValues: { name: '', email: '', password: '' },
  })

  const onSubmit = async (values: RegisterValues) => {
    try {
      const res = await api<AuthUserResponse>('/api/auth/register', {
        method: 'POST',
        body: JSON.stringify(values),
      })
      setUser({ ...res.user, createdAt: new Date() })
      toast.success(`Welcome to CardMaker, ${res.user.name}`)
      setView('dashboard')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : 'Registration failed')
    }
  }

  return (
    <form onSubmit={handleSubmit(onSubmit)} className="space-y-4" noValidate>
      <div className="space-y-1.5">
        <Label htmlFor="register-name">Name</Label>
        <Input
          id="register-name"
          type="text"
          autoComplete="name"
          placeholder="Alex Rivera"
          className="h-11"
          {...register('name')}
        />
        {errors.name && (
          <p className="text-xs text-destructive" role="alert">
            {errors.name.message}
          </p>
        )}
      </div>
      <div className="space-y-1.5">
        <Label htmlFor="register-email">Email</Label>
        <Input
          id="register-email"
          type="email"
          autoComplete="email"
          placeholder="you@university.edu"
          className="h-11"
          {...register('email')}
        />
        {errors.email && (
          <p className="text-xs text-destructive" role="alert">
            {errors.email.message}
          </p>
        )}
      </div>
      <div className="space-y-1.5">
        <Label htmlFor="register-password">Password</Label>
        <Input
          id="register-password"
          type="password"
          autoComplete="new-password"
          placeholder="At least 8 characters"
          className="h-11"
          {...register('password')}
        />
        {errors.password && (
          <p className="text-xs text-destructive" role="alert">
            {errors.password.message}
          </p>
        )}
      </div>
      <Button type="submit" disabled={isSubmitting} className="h-11 w-full">
        {isSubmitting && <Spinner className="mr-2" />}
        Create account
      </Button>
      <p className="flex items-center justify-center gap-1.5 text-center text-sm text-muted-foreground">
        <Coins className="h-3.5 w-3.5 text-primary" aria-hidden="true" />
        New accounts get {WELCOME_CREDITS} free credits
      </p>
    </form>
  )
}

export function AuthView() {
  const authTab = useAppStore((s) => s.authTab)
  const setAuthTab = useAppStore((s) => s.setAuthTab)

  return (
    <PageShell className="flex items-center justify-center sm:py-12">
      <Card className="w-full max-w-md">
        <CardHeader className="items-center text-center">
          <span className="mx-auto mb-1 flex h-11 w-11 items-center justify-center rounded-xl bg-primary text-primary-foreground">
            <Sparkles className="h-5 w-5" aria-hidden="true" />
          </span>
          <CardTitle className="text-xl">Welcome to CardMaker</CardTitle>
          <CardDescription>
            Turn study material into visual flashcards
          </CardDescription>
        </CardHeader>
        <CardContent>
          <Tabs
            value={authTab}
            onValueChange={(v) => setAuthTab(v as 'signin' | 'register')}
          >
            <TabsList className="grid w-full grid-cols-2">
              <TabsTrigger value="signin" className="h-10">
                Sign in
              </TabsTrigger>
              <TabsTrigger value="register" className="h-10">
                Create account
              </TabsTrigger>
            </TabsList>
            <TabsContent value="signin" className="mt-4">
              <SignInForm />
            </TabsContent>
            <TabsContent value="register" className="mt-4">
              <RegisterForm />
            </TabsContent>
          </Tabs>
        </CardContent>
      </Card>
    </PageShell>
  )
}
