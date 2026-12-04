package com.gencard.mobile.graphrag

/**
 * Pure value types of the GraphRAG store + the index fingerprint hash.
 *
 * Kept OUT of [GraphStore] so the graph logic (merging, community detection,
 * summaries, retrieval ranking) is testable on a plain JVM without any
 * Android/SQLite dependency — the verify harness compiles this file alone.
 */
object GraphRows {

    data class EntityRow(
        val id: Long, val name: String, val type: String, val desc: String,
        val freq: Int, val vec: FloatArray?
    )

    data class RelationRow(
        val id: Long, val headId: Long, val headName: String,
        val tailId: Long, val tailName: String,
        val rel: String, val desc: String, val weight: Int, val page: Int
    )

    data class ChunkRow(
        val id: Long, val page: Int, val ord: Int, val text: String, val vec: FloatArray?
    )

    data class CommunityRow(val id: Long, val size: Int, val summary: String)

    /** FNV-1a 64-bit → hex (cheap content fingerprint for index reuse). */
    fun stableHash(text: String): String {
        var h = -0x340d631b7bdddcdbL
        for (i in text.indices) {
            h = h xor text[i].code.toLong()
            h *= 0x100000001b3L
        }
        return java.lang.Long.toHexString(h)
    }
}
