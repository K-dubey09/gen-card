import ZAI from 'z-ai-web-dev-sdk'
import { jsonrepair } from 'jsonrepair'
import { LLM_PROVIDER, OLLAMA_BASE_URL, OLLAMA_MODEL } from '@/lib/config'

export type LlmMessage = { role: 'system' | 'user' | 'assistant'; content: string }

type ZaiClient = Awaited<ReturnType<typeof ZAI.create>>

let zaiInstance: ZaiClient | null = null
async function getZai(): Promise<ZaiClient> {
  if (!zaiInstance) zaiInstance = await ZAI.create()
  return zaiInstance
}

export function providerLabel(): string {
  return LLM_PROVIDER === 'ollama' ? `ollama:${OLLAMA_MODEL}` : 'zai'
}

export function llmConfigured(): boolean {
  if (LLM_PROVIDER === 'ollama') return Boolean(OLLAMA_BASE_URL)
  return true // z-ai SDK is pre-wired in this environment
}

async function chatComplete(messages: LlmMessage[]): Promise<string> {
  if (LLM_PROVIDER === 'ollama') {
    if (!OLLAMA_BASE_URL) {
      throw new Error('OLLAMA_BASE_URL is not configured (set it in .env)')
    }
    const res = await fetch(`${OLLAMA_BASE_URL.replace(/\/+$/, '')}/api/chat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        model: OLLAMA_MODEL,
        messages,
        stream: false,
        format: 'json',
        options: { temperature: 0.4 },
      }),
    })
    if (!res.ok) throw new Error(`Ollama returned HTTP ${res.status}`)
    const data = (await res.json()) as { message?: { content?: string } }
    const content = data?.message?.content
    if (!content || !content.trim()) throw new Error('Ollama returned an empty response')
    return content
  }

  const zai = await getZai()
  // Skill contract: system prompt is passed with the 'assistant' role.
  const mapped = messages.map((m) => ({
    role: m.role === 'system' ? ('assistant' as const) : m.role,
    content: m.content,
  }))
  let completion: { choices?: Array<{ message?: { content?: string } }> }
  try {
    completion = await zai.chat.completions.create({
      messages: mapped,
      thinking: { type: 'disabled' },
    })
  } catch (err) {
    const message = String((err as Error)?.message || err)
    if (/\b429\b|too many requests|rate limit/i.test(message)) {
      throw new LlmRateLimitError('LLM rate limited — backing off')
    }
    throw err
  }
  const content = completion.choices?.[0]?.message?.content
  if (!content || !content.trim()) throw new Error('LLM returned an empty response')
  return content
}

export class LlmRateLimitError extends Error {}

// Contract-aware typo repair for the card/roadmap JSON schemas.
// In these schemas an array never directly follows a comma (no nested arrays),
// so `",` + whitespace + `[` always means the model dropped the `"key":`.
function repairTypos(body: string): string {
  return body
    // visual brief: "label": "..." , [ → children (preserves the data)
    .replace(/("label"\s*:\s*"[^"]*"\s*,)(\s*)\[/g, '$1$2"children":[')
    // any other value followed by an array without a colon → salvageable dummy key
    .replace(/("\s*,)(\s*)\[/g, '$1$2"notes":[')
}

// Tolerant JSON extraction: strips fences, takes the outermost {...} block,
// and repairs common LLM typos (dropped colons, single quotes, trailing
// commas, unescaped control chars) with jsonrepair as a fallback.
export function extractJson(text: string): unknown {
  let t = text.trim()
  t = t.replace(/^```(?:json)?\s*/i, '').replace(/\s*```\s*$/, '')
  try {
    return JSON.parse(t)
  } catch {
    /* fall through to repair */
  }
  const first = t.indexOf('{')
  const last = t.lastIndexOf('}')
  if (first === -1 || last === -1 || last <= first) {
    throw new Error('No JSON object found in LLM response')
  }
  const body = repairTypos(t.slice(first, last + 1))
  try {
    return JSON.parse(body)
  } catch {
    try {
      return JSON.parse(jsonrepair(body))
    } catch {
      throw new Error('LLM response was not repairable JSON')
    }
  }
}

// Chat completion that must return JSON.
// Two failure classes are handled differently:
// - rate limits (429): retried with longer backoff, never counted as logic failures
// - logic errors (bad JSON/shape): retried up to `retries` times with a correction note
export async function chatJSON(
  system: string,
  user: string,
  opts?: { retries?: number }
): Promise<unknown> {
  const maxLogicRetries = opts?.retries ?? 2
  let lastError: Error | null = null
  let logicFailures = 0
  let rateLimitHits = 0
  for (let attempt = 1; attempt <= 10; attempt++) {
    try {
      const text = await chatComplete([
        { role: 'system', content: system },
        {
          role: 'user',
          content:
            attempt === 1
              ? user
              : `${user}\n\nIMPORTANT: your previous reply was not valid JSON (${lastError?.message}). Reply again with ONLY the JSON object.`,
        },
      ])
      return extractJson(text)
    } catch (err) {
      lastError = err instanceof Error ? err : new Error(String(err))
      if (err instanceof LlmRateLimitError) {
        rateLimitHits++
        if (rateLimitHits >= 5) throw lastError
        await new Promise((r) => setTimeout(r, 2500 * rateLimitHits))
        continue
      }
      logicFailures++
      if (logicFailures > maxLogicRetries) throw lastError
      await new Promise((r) => setTimeout(r, 800 * logicFailures))
    }
  }
  throw lastError ?? new Error('LLM call failed')
}
