package com.gencard.mobile.dkr

/**
 * CONTEXT RECONSTRUCTION — fills the context levels the spec defines:
 *
 *   | Level    | Where it lives                                          |
 *   |----------|---------------------------------------------------------|
 *   | Element  | [KElement.localContext] neighbours + role               |
 *   | Local    | [KElement.localContext] (prev/next paragraph snippets)  |
 *   | Section  | [KElement.sectionPath] (heading chain)                  |
 *   | Document | [DocumentContext] (title/chapter/section/page count)    |
 *   | Cross-doc| out of scope for a single read job (GraphRAG's job)     |
 *
 * Nothing here invents content: title/chapter/section come from detected
 * headings; unknown stays null.
 */
object ContextBuilder {

    /** Local context: previous + next non-heading element snippets per element. */
    fun withLocalContext(elements: List<KElement>): List<KElement> =
        elements.mapIndexed { i, e ->
            if (e.localContext.isNotBlank()) return@mapIndexed e
            val before = neighbours(elements, i, backwards = true)
            val after = neighbours(elements, i, backwards = false)
            val parts = mutableListOf<String>()
            if (before.isNotBlank()) parts.add("before: ${before.take(160)}")
            if (after.isNotBlank()) parts.add("after: ${after.take(160)}")
            e.copy(localContext = parts.joinToString(" | "))
        }

    private fun neighbours(elements: List<KElement>, from: Int, backwards: Boolean): String {
        var i = from + (if (backwards) -1 else 1)
        while (i >= 0 && i < elements.size) {
            val e = elements[i]
            if (e.type != "heading" && e.content.isNotBlank()) return e.content
            i += if (backwards) -1 else 1
        }
        return ""
    }

    /** Document-level context from the reconstructed outline — null when unknown. */
    fun documentContext(
        elements: List<KElement>,
        pageCount: Int
    ): DocumentContext {
        val headings = elements.filter { it.type == "heading" }
        val title = headings.firstOrNull { it.level == 1 }?.content
            ?: headings.firstOrNull { it.level == 2 }?.content
        val chapter = headings.firstOrNull {
            Regex("(?i)chapter\\s*\\d+|第\\s*\\d+\\s*章").containsMatchIn(it.content)
        }?.content
        val section = headings.firstOrNull {
            Regex("(?i)section\\s*\\d+(\\.\\d+)?|第\\s*\\d+\\s*节").containsMatchIn(it.content)
        }?.content
            ?: headings.firstOrNull { it.level == 2 && it !== headings.firstOrNull { h -> h.level == 2 } }?.content
        return DocumentContext(
            title = title,
            subject = null,          // only the SLM enrichment may propose a subject
            chapter = chapter,
            section = section,
            pageCount = pageCount
        )
    }
}
