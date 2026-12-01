import fs from 'node:fs'
import { PrismaClient } from '@prisma/client'

// ── DATABASE_URL safety net ──────────────────────────────────────────────────
// Entry paths that boot the server without start.sh (e.g. a Render native
// runtime service running `npm run start` → the old start script launched the
// standalone server directly) leave DATABASE_URL unset, and Prisma then fails
// every query with "Environment variable not found: DATABASE_URL" before a
// single route can answer. Mirror start.sh's directory rule exactly so every
// boot path agrees on where the SQLite file lives: durable /var/data mount
// first, ephemeral /tmp fallback (same trade-off start.sh warns about). A
// DATABASE_URL provided via the dashboard/render.yaml always wins.
if (!process.env.DATABASE_URL) {
  for (const dir of ['/var/data/cardmaker', '/tmp/cardmaker-data']) {
    try {
      fs.mkdirSync(dir, { recursive: true })
      fs.accessSync(dir, fs.constants.W_OK)
      process.env.DATABASE_URL = `file:${dir}/app.db`
      break
    } catch {
      // Directory not creatable/writable in this environment — try the next.
    }
  }
}

const globalForPrisma = globalThis as unknown as {
  prisma: PrismaClient | undefined
}

export const db =
  globalForPrisma.prisma ??
  new PrismaClient({
    log: ['error'],
  })

if (process.env.NODE_ENV !== 'production') globalForPrisma.prisma = db
