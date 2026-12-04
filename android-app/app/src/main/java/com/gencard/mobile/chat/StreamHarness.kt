package com.gencard.mobile.chat

/**
 * The tag-aware STREAMING harness — the single code path that turns a raw
 * token stream from the SLM (or a complete reply, single-shot) into ordered
 * UI events:
 *
 *   TextDelta("Photosynthesis is ")            → streamed into the chat bubble
 *   TagStart(id=0, kind="card")                → placeholder inserted; token
 *                                                streaming PAUSES for prose
 *   TagChunk(id=0, chars=214)                  → "chunking…" progress on the
 *                                                placeholder (body is hidden)
 *   TagEnd(id=0, kind="card", body="{…}", closed=true)
 *                                              → placeholder replaced by the
 *                                                parsed card / poster; prose
 *                                                streaming resumes AFTER it
 *
 * Why a state machine: small models emit tags split across arbitrary token
 * boundaries ("<ca", "rd>{ …"), forget to close them (EOF mid-body), wrap
 * them in markdown fences, or use stray '<' in prose. The harness never
 * drops content: anything that is not exactly one of our tags stays prose,
 * and an unclosed tag at end-of-stream is finalized with a JSON salvage pass
 * (balanced-brace completion) instead of being shown as raw garbage.
 *
 * Pure functions + a self-contained state machine — unit-tested on the JVM
 * (verify/tests/VerifyStream.kt). The SAME machine also powers the final
 * single-shot parse (ChatTags.parseReply), so streamed and persisted replies
 * are parsed by identical logic.
 */
object StreamHarness {

    /** One UI-visible event, in reply order. */
    sealed class Event {
        /** Plain prose to stream into the chat. */
        data class TextDelta(val text: String) : Event()

        /** A card/poster tag started — show a placeholder, stop text streaming. */
        data class TagStart(val id: Int, val kind: String) : Event()

        /** Body growing (chars received so far) — drives the chunking progress. */
        data class TagChunk(val id: Int, val chars: Int) : Event()

        /**
         * Tag finished. [closed]=false means the stream ended inside the tag —
         * [body] is what we got; the consumer salvages what it can.
         */
        data class TagEnd(val id: Int, val kind: String, val body: String, val closed: Boolean) : Event()
    }

    /** Tags the harness recognizes (case-insensitive). */
    val TAG_KINDS = listOf("card", "cards", "poster")

    /** Hard safety cap on one tag body (broken model rambling inside a tag). */
    const val MAX_TAG_BODY = 6000

    private val OPEN_RE = Regex("^<(card|cards|poster)\\s*>\$", RegexOption.IGNORE_CASE)

    /**
     * Validate a growing close-tag candidate against [kind].
     * Returns 2 = complete match, 1 = still a valid prefix (keep scanning),
     * 0 = diverged (the candidate is body content).
     * Accepted shape: "</" + optional ws + kind + optional ws + ">".
     */
    internal fun closeValidate(s: String, kind: String): Int {
        var i = 0
        if (i >= s.length) return 1
        if (s[i] != '<') return 0
        i++
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return 1
        if (s[i] != '/') return 0
        i++
        while (i < s.length && s[i].isWhitespace()) i++
        for (k in kind.indices) {
            if (i >= s.length) return 1
            if (s[i].lowercaseChar() != kind[k]) return 0
            i++
        }
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return 1
        return if (s[i] == '>' && i == s.length - 1) 2 else 0
    }

    /**
     * A live parse session. Feed token deltas as they arrive; [close] at
     * end-of-stream (flushes held-back text, finalizes an unclosed tag).
     * Events fire synchronously in reply order.
     */
    class Session(private val onEvent: (Event) -> Unit) {

        private val raw = StringBuilder()
        private var tagSeq = 0

        // TEXT mode state
        private val textBuf = StringBuilder()
        private var candidate = StringBuilder()   // possible "<card…" open tag
        private var inCandidate = false

        // TAG mode state
        private var mode = 0                      // 0 = text, 1 = inside a tag
        private var tagId = 0
        private var tagKind = ""
        private val tagBody = StringBuilder()
        private var closeCand = StringBuilder()   // possible "</card…" close tag
        private var inClose = false

        fun feed(delta: String) {
            for (c in delta) feedChar(c)
        }

        private fun feedChar(c: Char) {
            raw.append(c)
            if (mode == 0) {
                if (inCandidate) {
                    candidate.append(c)
                    val s = candidate.toString()
                    if (OPEN_RE.matches(s)) {
                        flushText()
                        mode = 1
                        tagKind = s.trim(' ', '\t', '\n', '\r')
                            .let { it.substring(1, it.length - 1) }
                            .trim().lowercase()
                        tagId = tagSeq++
                        tagBody.setLength(0)
                        inCandidate = false
                        candidate.setLength(0)
                        onEvent(Event.TagStart(tagId, tagKind))
                        return
                    }
                    if (c == '>' || s.length > 12 || !canBeTagChar(c)) {
                        // not one of our open tags → literal prose
                        textBuf.append(s)
                        inCandidate = false
                        candidate.setLength(0)
                    }
                } else if (c == '<') {
                    inCandidate = true
                    candidate.setLength(0)
                    candidate.append(c)
                } else {
                    textBuf.append(c)
                }
            } else {
                // ── inside a tag body: scan for </kind> ─────────────────────
                if (inClose) {
                    closeCand.append(c)
                    val v = closeValidate(closeCand.toString(), tagKind)
                    when (v) {
                        2 -> { endTag(closed = true); return }
                        1 -> if (closeCand.length > tagKind.length + 6) {
                            // pathological: "</" + endless whitespace — body it is
                            tagBody.append(closeCand)
                            onEvent(Event.TagChunk(tagId, tagBody.length))
                            inClose = false
                            closeCand.setLength(0)
                        }
                        else -> {
                            tagBody.append(closeCand)
                            inClose = false
                            closeCand.setLength(0)
                            if (tagBody.length > MAX_TAG_BODY) { endTag(closed = false); return }
                        }
                    }
                } else if (c == '<') {
                    inClose = true
                    closeCand.setLength(0)
                    closeCand.append(c)
                } else {
                    tagBody.append(c)
                    onEvent(Event.TagChunk(tagId, tagBody.length))
                    if (tagBody.length > MAX_TAG_BODY) endTag(closed = false)
                }
            }
        }

        private fun endTag(closed: Boolean) {
            onEvent(Event.TagEnd(tagId, tagKind, tagBody.toString(), closed))
            mode = 0
            inCandidate = false; candidate.setLength(0)
            inClose = false; closeCand.setLength(0)
            tagBody.setLength(0)
        }

        private fun flushText() {
            if (textBuf.isNotEmpty()) {
                onEvent(Event.TextDelta(textBuf.toString()))
                textBuf.setLength(0)
            }
        }

        /** End-of-stream: flush held-back prose; salvage an unclosed tag. */
        fun close() {
            when (mode) {
                0 -> {
                    if (inCandidate) {
                        textBuf.append(candidate)
                        inCandidate = false
                        candidate.setLength(0)
                    }
                    flushText()
                }
                1 -> {
                    if (inClose) {
                        // "</ca…" that never completed → body content
                        tagBody.append(closeCand)
                        inClose = false
                        closeCand.setLength(0)
                    }
                    endTag(closed = false)
                }
            }
        }

        /** The full raw text seen so far (for persistence / debugging). */
        fun fullRaw(): String = raw.toString()
    }

    /** Single-shot: parse a complete reply through the very same machine. */
    fun parseReplyEvents(raw: String, onEvent: (Event) -> Unit) {
        val s = Session(onEvent)
        s.feed(raw)
        s.close()
    }

    private fun canBeTagChar(c: Char): Boolean =
        c.lowercaseChar() in "acdeoprst" || c.isWhitespace()

    /**
     * Salvage an unterminated JSON body: find the first '{', then close any
     * open strings and brackets so org.json can parse it. Returns null when
     * there is no '{' at all. Never throws.
     */
    fun salvageJson(body: String): String? {
        val s = body.replace("```json", "```").replace("```", "")
        val start = s.indexOf('{')
        if (start < 0) return null
        val stack = ArrayDeque<Char>()
        var inStr = false
        var esc = false
        val out = StringBuilder()
        for (i in start until s.length) {
            val c = s[i]
            out.append(c)
            if (esc) { esc = false; continue }
            if (c == '\\' && inStr) { esc = true; continue }
            if (c == '"') { inStr = !inStr; continue }
            if (inStr) continue
            when (c) {
                '{' -> stack.addLast('}')
                '[' -> stack.addLast(']')
                '}' -> if (stack.isNotEmpty() && stack.last() == '}') stack.removeLast()
                ']' -> if (stack.isNotEmpty() && stack.last() == ']') stack.removeLast()
            }
        }
        if (inStr) out.append('"')
        for (close in stack.reversed()) out.append(close)
        return out.toString()
    }
}
