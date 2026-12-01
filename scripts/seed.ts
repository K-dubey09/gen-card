// CardMaker seed script — idempotent, safe to run repeatedly.
// Creates/updates the admin account and a demo student account.
//
// Run: bun run scripts/seed.ts
//
// Note: `bun` does NOT auto-load .env outside of `next dev`, so this script
// parses .env manually and falls back to real environment variables.
// We hash passwords with bcrypt directly here because src/lib/auth.ts imports
// next/headers (cookies), which only works inside a request context.

import { readFileSync } from 'fs'
import path from 'path'
import bcrypt from 'bcryptjs'
import { PrismaClient } from '@prisma/client'

function loadDotEnv(filePath: string): void {
  try {
    const raw = readFileSync(filePath, 'utf8')
    for (const line of raw.split(/\r?\n/)) {
      const match = line.match(/^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)\s*$/)
      if (!match) continue
      const key = match[1]
      let value = match[2].trim()
      if (
        (value.startsWith('"') && value.endsWith('"')) ||
        (value.startsWith("'") && value.endsWith("'"))
      ) {
        value = value.slice(1, -1)
      }
      if (!process.env[key]) process.env[key] = value
    }
  } catch {
    // No .env file — rely on real environment variables.
  }
}

loadDotEnv(path.join(process.cwd(), '.env'))

const db = new PrismaClient()

type SeedResult = {
  email: string
  role: string
  credits: number
  created: boolean
}

async function upsertUser(args: {
  email: string
  password: string
  name: string
  role: 'USER' | 'ADMIN'
  creditsOnCreate: number
}): Promise<SeedResult> {
  const passwordHash = await bcrypt.hash(args.password, 10)
  const existing = await db.user.findUnique({ where: { email: args.email } })

  if (existing) {
    await db.user.update({
      where: { email: args.email },
      data: { passwordHash, role: args.role },
    })
    return {
      email: args.email,
      role: args.role,
      credits: existing.credits,
      created: false,
    }
  }

  const created = await db.user.create({
    data: {
      email: args.email,
      name: args.name,
      passwordHash,
      role: args.role,
      credits: args.creditsOnCreate,
    },
  })
  return {
    email: created.email,
    role: created.role,
    credits: created.credits,
    created: true,
  }
}

async function main(): Promise<void> {
  const admin = await upsertUser({
    email: process.env.ADMIN_EMAIL || 'admin@cardmaker.app',
    password: process.env.ADMIN_PASSWORD || 'ChangeMe123!',
    name: 'Admin',
    role: 'ADMIN',
    creditsOnCreate: 100,
  })
  console.log(
    `${admin.created ? 'Created' : 'Updated'} admin    ${admin.email}  role=${admin.role}  credits=${admin.credits}`
  )

  const student = await upsertUser({
    email: 'student@cardmaker.app',
    password: 'Student123!',
    name: 'Demo Student',
    role: 'USER',
    creditsOnCreate: 25,
  })
  console.log(
    `${student.created ? 'Created' : 'Updated'} student  ${student.email}  role=${student.role}  credits=${student.credits}`
  )

  console.log('Seed complete.')
}

main()
  .catch((err) => {
    console.error('Seed failed:', err)
    process.exit(1)
  })
  .finally(() => db.$disconnect())
