// Diagnostic: run N single-card LLM calls, report parse reliability + failure modes.
import ZAI from 'z-ai-web-dev-sdk'
import { readFileSync, writeFileSync } from 'fs'
import { CARD_SYSTEM_PROMPT, buildCardsUserPrompt } from '../src/lib/llm/prompts'
import { extractJson } from '../src/lib/llm/index'

async function oneCall(zai: Awaited<ReturnType<typeof ZAI.create>>, i: number, chunk: string) {
  const completion = await zai.chat.completions.create({
    messages: [
      { role: 'assistant', content: CARD_SYSTEM_PROMPT },
      {
        role: 'user',
        content: buildCardsUserPrompt({
          numCards: 1,
          chunkIndex: i % 3,
          chunkCount: 3,
          documentTitle: 'Biology notes',
          chunk,
        }),
      },
    ],
    thinking: { type: 'disabled' },
  })
  const raw = completion.choices?.[0]?.message?.content || ''
  try {
    const parsed = extractJson(raw) as { cards?: unknown[] }
    const cards = parsed?.cards ?? []
    return { i, ok: Array.isArray(cards) && cards.length > 0, err: '' }
  } catch (e) {
    writeFileSync(`/tmp/llm-fail-${i}.txt`, raw)
    return { i, ok: false, err: (e as Error).message.slice(0, 90) }
  }
}

async function main() {
  const full = readFileSync('/tmp/study-text.txt', 'utf8')
  const chunks = [full.slice(0, 600), full.slice(600, 1200), full.slice(1200, 1761)]
  const zai = await ZAI.create()
  const jobs = Array.from({ length: 6 }, (_, i) => i)
  const results = await Promise.all(jobs.map((i) => oneCall(zai, i, chunks[i % 3])))
  let ok = 0
  for (const r of results) {
    console.log(`call ${r.i}: ${r.ok ? 'OK' : 'FAIL ' + r.err}`)
    if (r.ok) ok++
  }
  console.log(`RELIABILITY: ${ok}/${results.length}`)
}
main().catch((e) => {
  console.error('diag failed:', e?.message || e)
  process.exit(1)
})
