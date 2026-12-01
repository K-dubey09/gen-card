import { COLOR_HEX, type CardColor } from '@/lib/config'
import type { VisualBrief } from '@/lib/cards/schema'

// ─────────────────────────────────────────────────────────────────────────────
// CardMaker deterministic mind-map renderer (v2).
// Pure function: same brief + accent → byte-identical SVG. Fixes the old
// gen-card renderer's overlapping circles with a real radial layout engine.
// Rendered inline in the page so it inherits the app's font.
// ─────────────────────────────────────────────────────────────────────────────

const W = 960
const H = 600
const CX = W / 2
const CY = H / 2
const RX = 290 // horizontal radius of the branch orbit
const RY = 205 // vertical radius of the branch orbit

function esc(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

function wrap(text: string, maxChars: number, maxLines: number): string[] {
  const words = text.split(/\s+/).filter(Boolean)
  const lines: string[] = []
  let cur = ''
  for (const w of words) {
    if (!cur) cur = w
    else if ((cur + ' ' + w).length <= maxChars) cur += ' ' + w
    else {
      if (lines.length < maxLines) lines.push(cur)
      cur = w
    }
  }
  if (cur && lines.length < maxLines) lines.push(cur)
  return lines
}

type Box = { lines: string[]; w: number; h: number }

function boxFor(
  label: string,
  fontSize: number,
  maxWidth: number,
  maxLines: number,
  padX: number,
  lineH: number,
  minW: number
): Box {
  const charW = fontSize * 0.58
  const maxChars = Math.max(4, Math.floor(maxWidth / charW))
  const lines = wrap(label, maxChars, maxLines)
  const longest = Math.max(4, ...lines.map((l) => l.length))
  const w = Math.min(maxWidth + padX * 2, Math.max(minW, longest * charW + padX * 2))
  const h = Math.max(lineH + 14, lines.length * lineH + 14)
  return { lines, w, h }
}

export function renderMindMapSvg(brief: VisualBrief, accent: CardColor): string {
  const c = COLOR_HEX[accent] ?? COLOR_HEX.emerald
  const parts: string[] = []

  const branches = (brief.branches || []).slice(0, 6)

  // Decorative faint orbit ring
  parts.push(
    `<ellipse cx="${CX}" cy="${CY}" rx="${(RX + RY) / 2.35}" ry="${(RY + RX) / 3.1}" fill="none" stroke="#e2e8f0" stroke-width="1" stroke-dasharray="2 7" opacity="0.9"/>`
  )

  // ── Compute branch geometry first (connectors reference it) ──────────────
  const n = Math.max(1, branches.length)
  const branchGeo = branches.map((b, i) => {
    const angleDeg = -90 + (360 * i) / n
    const rad = (angleDeg * Math.PI) / 180
    const box = boxFor(b.label, 13.5, 150, 2, 16, 19, 64)
    let bx = CX + Math.cos(rad) * RX
    let by = CY + Math.sin(rad) * RY
    bx = Math.min(W - box.w / 2 - 14, Math.max(box.w / 2 + 14, bx))
    by = Math.min(H - box.h / 2 - 14, Math.max(box.h / 2 + 14, by))
    const cosA = Math.cos(rad)
    const side = cosA > 0.25 ? 'right' : cosA < -0.25 ? 'left' : by < CY ? 'top' : 'bottom'
    return { brief: b, box, bx, by, side, rad }
  })

  // ── Connectors: central → branch (curved), branch → chips ────────────────
  for (const g of branchGeo) {
    const dx = g.bx - CX
    const dy = g.by - CY
    const mx = CX + dx * 0.5
    const my = CY + dy * 0.5
    const px = -dy * 0.12
    const py = dx * 0.12
    parts.push(
      `<path d="M ${CX} ${CY} Q ${mx + px} ${my + py} ${g.bx} ${g.by}" fill="none" stroke="${c.base}" stroke-width="2" opacity="0.5" stroke-linecap="round"/>`
    )
  }

  // ── Branch nodes + their child chips ──────────────────────────────────────
  branchGeo.forEach((g, bi) => {
    const dir = g.side === 'left' || g.side === 'bottom' ? -1 : 1
    const chipCount = Math.min(3, g.brief.children.length)
    const chipGap = 30
    const chipW = 112
    const chipH = 24
    const stackStart = g.by - ((chipCount - 1) * chipGap) / 2

    for (let ci = 0; ci < chipCount; ci++) {
      const text = (g.brief.children[ci] || '').slice(0, 16)
      if (!text) continue
      let cxChip = g.bx + dir * (g.box.w / 2 + 16 + chipW / 2)
      // Keep chips fully inside the canvas — never clip at the edges.
      cxChip = Math.min(W - chipW / 2 - 10, Math.max(chipW / 2 + 10, cxChip))
      let cyChip = stackStart + ci * chipGap
      cyChip = Math.min(H - chipH / 2 - 8, Math.max(chipH / 2 + 8, cyChip))
      const cxEdge = g.bx + dir * (g.box.w / 2)
      parts.push(
        `<line x1="${cxEdge}" y1="${g.by}" x2="${cxChip - (dir * chipW) / 2}" y2="${cyChip}" stroke="${c.base}" stroke-width="1.4" opacity="0.4"/>`
      )
      parts.push(
        `<rect x="${cxChip - chipW / 2}" y="${cyChip - chipH / 2}" width="${chipW}" height="${chipH}" rx="12" fill="#ffffff" stroke="${c.base}" stroke-opacity="0.35" stroke-width="1"/>`,
        `<text x="${cxChip}" y="${cyChip}" text-anchor="middle" dominant-baseline="central" font-size="11.5" fill="${c.ink}" opacity="0.85">${esc(text)}</text>`
      )
    }

    parts.push(
      `<rect x="${g.bx - g.box.w / 2}" y="${g.by - g.box.h / 2}" width="${g.box.w}" height="${g.box.h}" rx="12" fill="${c.soft}" stroke="${c.base}" stroke-width="1.5"/>`
    )
    const startY = g.by - ((g.box.lines.length - 1) * 19) / 2
    g.box.lines.forEach((line, li) => {
      parts.push(
        `<text x="${g.bx}" y="${startY + li * 19}" text-anchor="middle" dominant-baseline="central" font-size="13.5" font-weight="600" fill="${c.ink}">${esc(line)}</text>`
      )
    })
  })

  // ── Central node (drawn last, on top) ─────────────────────────────────────
  const centralLabel = (brief.central || 'Concept').slice(0, 40)
  const central = boxFor(centralLabel, 18, 240, 2, 28, 26, 160)
  parts.push(
    `<rect x="${CX - central.w / 2}" y="${CY - central.h / 2}" width="${central.w}" height="${central.h}" rx="${central.h / 2}" fill="${c.base}"/>`
  )
  const cStartY = CY - ((central.lines.length - 1) * 26) / 2
  central.lines.forEach((line, li) => {
    parts.push(
      `<text x="${CX}" y="${cStartY + li * 26}" text-anchor="middle" dominant-baseline="central" font-size="18" font-weight="700" fill="#ffffff">${esc(line)}</text>`
    )
  })

  return [
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="100%" role="img" aria-label="${esc(brief.central || 'Mind map')}" style="font-family:inherit">`,
    `<rect x="0" y="0" width="${W}" height="${H}" fill="#ffffff" rx="12"/>`,
    ...parts,
    `</svg>`,
  ].join('')
}
