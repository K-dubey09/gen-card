// Re-render all stored card SVGs from their visualBrief with the current
// renderer. Safe to re-run; only writes when the SVG actually changes.
import { db } from '../src/lib/db'
import { renderMindMapSvg } from '../src/lib/mindmap/renderer'
import type { CardColor } from '../src/lib/config'
import type { VisualBrief } from '../src/lib/cards/schema'

async function main() {
  const cards = await db.card.findMany({ select: { id: true, color: true, visualBrief: true, svg: true } })
  let updated = 0
  for (const card of cards) {
    const brief = card.visualBrief as unknown as VisualBrief
    if (!brief || !brief.central) continue
    const svg = renderMindMapSvg(brief, card.color as CardColor)
    if (svg !== card.svg) {
      await db.card.update({ where: { id: card.id }, data: { svg } })
      updated++
    }
  }
  console.log(`re-rendered ${updated}/${cards.length} card SVGs`)
}
main()
  .catch((e) => {
    console.error(e)
    process.exit(1)
  })
  .finally(() => process.exit(0))
