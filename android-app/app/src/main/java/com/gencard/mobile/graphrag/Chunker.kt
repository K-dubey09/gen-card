package com.gencard.mobile.graphrag

/**
 * Page-aware text chunking for the GraphRAG index.
 *
 * Long PDFs cannot go into a 1.5B SLM's context window whole — the document is
 * split into ~1100-char chunks (≈ 300-350 Qwen tokens) at paragraph
 * boundaries, with a small character overlap so entities never get cut in
 * half. "----- Page N -----" markers injected by the Read tab are preserved as
 * chunk metadata so citations can name the page.
 */
object Chunker {

    const val TARGET = 1100
    const val OVERLAP = 140

    data class Chunk(val page: Int, val ord: Int, val text: String)

    /**
     * @param fullText document text (may already contain page markers)
     */
    fun chunk(fullText: String): List<Chunk> {
        val pages = splitPages(fullText)
        val chunks = mutableListOf<Chunk>()
        for ((pageNo, pageText) in pages) {
            val paras = pageText.split(Regex("\n\\s*\n|\n(?=[-•*#\\d])"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (paras.isEmpty()) continue

            var buf = StringBuilder()
            var ord = 0
            for (p in paras) {
                // Paragraph longer than a chunk → split at sentence level.
                val pieces = if (p.length > TARGET) splitSentences(p, TARGET) else listOf(p)
                for (piece in pieces) {
                    if (buf.isNotEmpty() && buf.length + piece.length + 1 > TARGET) {
                        chunks.add(Chunk(pageNo, ord++, buf.toString().trim()))
                        // carry a tail overlap so context isn't lost at the boundary
                        val tail = buf.toString().takeLast(OVERLAP)
                        buf = StringBuilder(tail)
                    }
                    if (buf.isNotEmpty()) buf.append('\n')
                    buf.append(piece)
                }
            }
            if (buf.isNotBlank()) chunks.add(Chunk(pageNo, ord, buf.toString().trim()))
        }
        return chunks
    }

    private fun splitPages(text: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val rx = Regex("-----\\s*Page\\s*(\\d+)\\s*-----")
        val matches = rx.findAll(text).toList()
        if (matches.isEmpty()) return listOf(1 to text)
        // preamble before the first marker belongs to page 1's context
        var prevEnd = 0
        for (i in matches.indices) {
            val m = matches[i]
            val page = m.groupValues[1].toIntOrNull() ?: (i + 1)
            val body = text.substring(prevEnd, m.range.first).trim()
            if (body.isNotEmpty() || i == 0) out.add(page to body)
            prevEnd = m.range.last + 1
        }
        val rest = text.substring(prevEnd).trim()
        if (rest.isNotEmpty()) {
            val lastPage = matches.last().groupValues[1].toIntOrNull() ?: 1
            out.add(lastPage to rest)
        }
        return out
    }

    private fun splitSentences(text: String, target: Int): List<String> {
        val sentences = Regex("(?<=[.!?।])\\s+").split(text)
        val out = mutableListOf<String>()
        var buf = StringBuilder()
        for (s in sentences) {
            if (buf.isNotEmpty() && buf.length + s.length > target) {
                out.add(buf.toString().trim()); buf = StringBuilder()
            }
            if (s.length > target) {
                // hard-split absurdly long "sentences"
                var i = 0
                while (i < s.length) {
                    out.add(s.substring(i, minOf(s.length, i + target)).trim())
                    i += target
                }
            } else {
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(s)
            }
        }
        if (buf.isNotBlank()) out.add(buf.toString().trim())
        return out.filter { it.isNotEmpty() }
    }
}
