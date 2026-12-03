// CardMaker seed script — idempotent, create-only.
//
// Audit N-C1 hardening:
//   * ADMIN_PASSWORD is REQUIRED — the script refuses to create an admin
//     with any built-in default password.
//   * Existing users are NEVER touched (no password/role overwrite), so a
//     re-run can no longer silently reset a rotated password back to a
//     documented default.
//   * The demo student is created only when STUDENT_PASSWORD is provided.
//
// Plain ESM JavaScript on purpose: the production container boot script runs
// it with plain `node` (no bun/tsx needed), while `bun run seed` still works
// in development. Behaviour is identical to the previous seed.ts.
//
// Note: standalone `node` does NOT auto-load .env, so this script parses .env
// manually and falls back to real environment variables.
// We hash passwords with bcrypt directly here because src/lib/auth.ts imports
// next/headers (cookies), which only works inside a request context.

import { readFileSync } from 'fs'
import path from 'path'
import bcrypt from 'bcryptjs'
import { PrismaClient } from '@prisma/client'

function loadDotEnv(filePath) {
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

/**
 * Create-only: if the account already exists it is returned untouched.
 * Passwords and roles of existing users are never modified by seeding.
 * Created accounts get a SEED ledger row so the transaction history always
 * reconciles with the balance (data-design v1.2: every credit movement is
 * traceable, including seeded ones).
 */
async function createUserOnce({ email, password, name, role, creditsOnCreate }) {
  const existing = await db.user.findUnique({ where: { email } })
  if (existing) {
    return {
      email: existing.email,
      role: existing.role,
      credits: existing.credits,
      created: false,
    }
  }

  const passwordHash = await bcrypt.hash(password, 10)
  const created = await db.$transaction(async (tx) => {
    const user = await tx.user.create({
      data: {
        email,
        name,
        passwordHash,
        role,
        credits: creditsOnCreate,
      },
    })
    await tx.transaction.create({
      data: {
        userId: user.id,
        type: 'SEED',
        amount: creditsOnCreate,
        balanceAfter: creditsOnCreate,
        description: `Seeded ${role.toLowerCase()} account`,
      },
    })
    return user
  })
  return {
    email: created.email,
    role: created.role,
    credits: created.credits,
    created: true,
  }
}

async function main() {
  const adminPassword = process.env.ADMIN_PASSWORD
  if (!adminPassword) {
    // Boot-time seeding is optional (the Docker start script skips this when
    // the variable is unset), but an explicit `npm run seed` must fail loudly.
    throw new Error(
      'ADMIN_PASSWORD is not set — the seed script refuses to create an admin account with a default password. Add ADMIN_PASSWORD to .env (see .env.example).'
    )
  }

  const admin = await createUserOnce({
    email: process.env.ADMIN_EMAIL || 'admin@cardmaker.app',
    password: adminPassword,
    name: 'Admin',
    role: 'ADMIN',
    creditsOnCreate: 100,
  })
  console.log(
    `${admin.created ? 'Created' : 'Exists (untouched)'}  admin    ${admin.email}  role=${admin.role}  credits=${admin.credits}`
  )

  const studentPassword = process.env.STUDENT_PASSWORD
  if (studentPassword) {
    const student = await createUserOnce({
      email: 'student@cardmaker.app',
      password: studentPassword,
      name: 'Demo Student',
      role: 'USER',
      creditsOnCreate: 25,
    })
    console.log(
      `${student.created ? 'Created' : 'Exists (untouched)'}  student  ${student.email}  role=${student.role}  credits=${student.credits}`
    )
  } else {
    console.log('Skipped   student  (set STUDENT_PASSWORD in .env to create the demo account)')
  }

  console.log('Seed complete.')
}

main()
  .catch((err) => {
    console.error('Seed failed:', err)
    process.exit(1)
  })
  .finally(() => db.$disconnect())
