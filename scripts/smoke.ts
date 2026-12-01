// Smoke tests for CardMaker foundation pieces.
import { renderMindMapSvg } from '@/lib/mindmap/renderer'
import { sanitizeCard } from '@/lib/cards/schema'
import { chunkText, planCardsPerChunk } from '@/lib/cards/pipeline'

const brief = {
  central: 'Photosynthesis',
  branches: [
    { label: 'Light reactions', children: ['ATP', 'NADPH'] },
    { label: 'Calvin cycle', children: ['CO2 fix'] },
    { label: 'Chloroplast', children: [] },
    { label: 'Factors', children: ['light', 'water'] },
    { label: 'Outputs', children: ['glucose'] },
  ],
}
const svg = renderMindMapSvg(brief, 'emerald')
const checks: Array<[string, boolean]> = [
  ['svg opens', svg.startsWith('<svg')],
  ['svg closes', svg.endsWith('</svg>')],
  ['no NaN', !svg.includes('NaN')],
  ['no undefined', !svg.includes('undefined')],
  ['central rendered', svg.includes('Photosynthesis')],
  ['branch rendered', svg.includes('Calvin')],
  ['deterministic', renderMindMapSvg(brief, 'emerald') === svg],
  ['escapes html', renderMindMapSvg({ central: '<b>&x</b>', branches: [] }, 'teal').includes('&lt;b&gt;')],
]

const card = sanitizeCard({
  title: '  Krebs   cycle ',
  category: 'Process',
  explanation: 'The Krebs cycle is a series of chemical reactions used by all aerobic organisms to release stored energy. '.repeat(2),
  keyPoints: ['Produces NADH and FADH2', 'Occurs in mitochondrial matrix', '', 'dup', 'dup', 'x', 'y', 'z', 'w'],
  summary: 'Central metabolic pathway releasing energy.',
  importance: 9,
  color: 'not-a-color',
  visualBrief: { central: 'Krebs cycle', branches: [{ label: 'Steps', children: ['a', 'b'] }] },
})
if (card) {
  checks.push(['importance clamped', card.importance === 5])
  checks.push(['keyPoints <= 7', card.keyPoints.length <= 7])
  checks.push(['color fallback', ['emerald','teal','amber','rose','violet','cyan','orange','lime'].includes(card.color)])
} else {
  checks.push(['sanitizeCard returns card', false])
}

const long = Array.from({ length: 40 }, (_, i) => `Paragraph ${i} ${'lorem ipsum dolor sit amet consectetur '.repeat(6)}`).join('\n\n')
const chunks = chunkText(long)
checks.push(['chunks capped at 8', chunks.length <= 8])
checks.push(['plans sum to total', planCardsPerChunk(10, chunks.length).reduce((a, b) => a + b, 0) === 10])

let failed = 0
for (const [name, ok] of checks) {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}`)
  if (!ok) failed++
}
console.log(failed === 0 ? 'ALL SMOKE TESTS PASSED' : `${failed} FAILURES`)
process.exit(failed === 0 ? 0 : 1)
