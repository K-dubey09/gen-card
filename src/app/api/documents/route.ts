import { db } from '@/lib/db'
import { ApiError, handle, jsonOk } from '@/lib/api'
import { requireUser } from '@/lib/auth'
import { APP } from '@/lib/config'
import { extractImage, extractPdf } from '@/lib/extraction/client'

// GET /api/documents — list the signed-in user's documents (newest first).
export const GET = handle(async () => {
  const user = await requireUser()
  const documents = await db.document.findMany({
    where: { userId: user.id },
    orderBy: { createdAt: 'desc' },
    select: {
      id: true,
      title: true,
      sourceType: true,
      fileName: true,
      charCount: true,
      pageCount: true,
      createdAt: true,
      _count: { select: { cardSets: true } },
    },
  })
  return jsonOk({ documents })
})

// POST /api/documents — create a document from a PDF/TXT/image upload or pasted text.
export const POST = handle(async (req: Request) => {
  const user = await requireUser()

  let form: FormData
  try {
    form = await req.formData()
  } catch {
    throw new ApiError(400, 'Expected multipart form data')
  }

  const modeRaw = String(form.get('mode') ?? '').toLowerCase()
  const mode = modeRaw as 'pdf' | 'txt' | 'image' | 'paste'
  if (!['pdf', 'txt', 'image', 'paste'].includes(mode)) {
    throw new ApiError(400, 'mode must be one of: pdf, txt, image, paste')
  }

  let text = ''
  let pageCount: number | null = null
  let fileName: string | null = null

  if (mode === 'paste') {
    text = String(form.get('text') ?? '').trim()
    if (text.length < 80) {
      throw new ApiError(
        400,
        'Text is too short to make cards — need at least ~80 characters'
      )
    }
    if (text.length > APP.maxPasteChars) {
      throw new ApiError(
        400,
        `Text is too long — the limit is ${APP.maxPasteChars.toLocaleString('en-US')} characters`
      )
    }
  } else {
    const file = form.get('file')
    if (!(file instanceof File) || file.size === 0) {
      throw new ApiError(400, 'A file is required for this mode')
    }
    const sourceType = mode === 'pdf' ? 'PDF' : mode === 'txt' ? 'TXT' : 'IMAGE'
    const maxBytes = APP.maxUploadBytes[sourceType]
    if (file.size > maxBytes) {
      throw new ApiError(
        413,
        `File is too large — maximum ${Math.round(maxBytes / (1024 * 1024))} MB`
      )
    }
    fileName = file.name || null
    const buffer = Buffer.from(await file.arrayBuffer())

    if (mode === 'pdf') {
      const result = await extractPdf(buffer, file.name)
      text = result.text
      pageCount = result.pageCount
    } else if (mode === 'txt') {
      text = await file.text()
    } else {
      const result = await extractImage(buffer, file.name)
      text = result.text
    }
    text = text.trim()
    if (text.length < 80) {
      throw new ApiError(
        400,
        'Text is too short to make cards — need at least ~80 characters'
      )
    }
  }

  const titleRaw = String(form.get('title') ?? '').trim()
  const title = titleRaw
    ? titleRaw.slice(0, 120)
    : fallbackTitle(fileName, text)

  const document = await db.document.create({
    data: {
      userId: user.id,
      title,
      sourceType: mode === 'pdf' ? 'PDF' : mode === 'txt' ? 'TXT' : mode === 'image' ? 'IMAGE' : 'PASTE',
      fileName,
      charCount: text.length,
      pageCount,
      textContent: text,
    },
    select: {
      id: true,
      title: true,
      sourceType: true,
      fileName: true,
      charCount: true,
      pageCount: true,
      createdAt: true,
    },
  })

  return jsonOk({ document }, 201)
})

function fallbackTitle(fileName: string | null, text: string): string {
  if (fileName) {
    const base = fileName.replace(/\.[^.]+$/, '').trim()
    if (base) return base.slice(0, 120)
  }
  const firstWords = text.split(/\s+/).filter(Boolean).slice(0, 8).join(' ')
  return (firstWords || 'Pasted notes').slice(0, 120)
}
