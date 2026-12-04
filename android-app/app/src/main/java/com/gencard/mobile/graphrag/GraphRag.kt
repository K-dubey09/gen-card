package com.gencard.mobile.graphrag

import android.content.Context
import android.util.Log
import com.gencard.mobile.LlmEngine

/**
 * GraphRAG — retrieval-augmented generation over a KNOWLEDGE GRAPH, not just
 * a pile of chunk vectors (that plain "vector RAG" is strictly weaker here:
 * it retrieves page fragments, GraphRAG retrieves *concepts, how they connect
 * and what the document is about as a whole*).
 *
 * Two retrieval modes (both fully local):
 *
 *  LOCAL  — entity-centric: query embedding → top seed entities (cosine) →
 *           1-hop graph expansion over relations → the source chunks behind
 *           those entities (ranked by chunk-embedding cosine) → compact pack.
 *
 *  GLOBAL — community-centric: query embedding → rank community summaries by
 *           their member entities' embeddings → top themes.
 *
 * The packed context (≤ ~1900 chars ≈ 640 Qwen tokens) is what the 1.5B SLM
 * receives — it never sees the raw PDF, only distilled, cited context.
 */
object GraphRag {

    private const val TAG = "GraphRag"

    data class Packed(
        val context: String,
        val entities: List<GraphStore.EntityRow>,
        val relations: List<GraphStore.RelationRow>,
        val chunks: List<GraphStore.ChunkRow>,
        val communitySummaries: List<String>
    )

    /**
     * Index a document end-to-end:
     * chunk → embed chunks → SLM entity/relation extraction per chunk →
     * graph merge (dedupe entities) → embed entities → link chunks →
     * community detection → SLM community summaries.
     *
     * @param dkr optional Document Knowledge Representation — when present,
     *             chunks come from reconstructed elements with section
     *             context (structure-aware indexing) instead of raw text.
     * @param maxChunks hard cap per run so a 500-page PDF cannot run forever;
     *                  the user can re-run to extend the same index.
     */
    fun indexDocument(
        ctx: Context,
        docName: String,
        fullText: String,
        dkr: com.gencard.mobile.dkr.Dkr? = null,
        maxChunks: Int = 48,
        onProgress: (stage: String, done: Int, total: Int) -> Unit
    ): Long {
        val store = GraphStore(ctx)
        val hash = GraphStore.stableHash(fullText)
        val existing = store.findDoc(docName, hash)
        if (existing != null) {
            onProgress("index exists — reusing", 1, 1)
            return existing
        }

        onProgress("chunking", 0, 1)
        val chunks = (
            if (dkr != null) Chunker.chunkDkr(dkr, maxChunks)
            else Chunker.chunk(fullText)
            ).take(maxChunks)
        if (chunks.isEmpty()) throw IllegalStateException("No readable text found to index.")
        val docId = store.insertDoc(docName, hash, chunks.size)

        // 1) embed chunks
        Embedder.ensure(ctx)
        onProgress("embedding chunks", 0, chunks.size)
        val chunkVecs = run {
            val texts = chunks.map { "${it.text.take(512)}" }
            Embedder.embed(texts)
        }
        val chunkIds = chunks.mapIndexed { i, c ->
            store.insertChunk(docId, c.page, c.ord, c.text, chunkVecs[i])
        }

        // 2) SLM extraction per chunk (the expensive step — 1 call / chunk)
        LlmEngine.ensure(ctx)
        val entityIds = HashMap<String, Long>() // lower(name) → entity id
        chunks.forEachIndexed { i, chunk ->
            onProgress("extracting concepts (SLM)", i + 1, chunks.size)
            val ex = EntityExtractor.extract(chunk.text)
            for (e in ex.entities) {
                val key = e.name.lowercase()
                val existingId = entityIds[key] ?: store.entityByName(docId, e.name)?.id
                if (existingId != null) {
                    entityIds[key] = existingId
                    store.bumpEntityFreq(existingId, 1, e.desc.ifBlank { null })
                } else {
                    // embed the concept (name + description) so it lives in vector space too
                    val vec = Embedder.embedOne((e.name + ". " + e.desc).take(220))
                    val newId = store.insertEntity(docId, e.name, e.type, e.desc, 1, vec)
                    entityIds[key] = newId
                }
            }
            for (r in ex.relations) {
                val h = entityIds[r.head.lowercase()] ?: continue
                val t = entityIds[r.tail.lowercase()] ?: continue
                if (h == t) continue
                store.insertRelation(docId, h, t, r.relation, r.desc, 1, chunk.page, chunkIds[i])
            }
            for (name in ex.entities.map { it.name.lowercase() }.distinct()) {
                entityIds[name]?.let { store.linkChunkEntity(chunkIds[i], it) }
            }
        }

        // 3) communities + summaries
        onProgress("building communities", 0, 1)
        val entities = store.entitiesFor(docId)
        val relations = store.relationsFor(docId)
        val communities = CommunityBuilder.detect(entities, relations)
        val maxSummaries = 8
        communities.take(maxSummaries).forEachIndexed { i, comm ->
            onProgress("summarizing community", i + 1, minOf(communities.size, maxSummaries))
            val members = entities.filter { it.id in comm.members }
            val summary = CommunityBuilder.summarize(members, relations)
            store.insertCommunity(docId, comm.members, summary)
        }
        // remaining (small) communities get a plain member-list summary — still queryable
        communities.drop(maxSummaries).forEach { comm ->
            val members = entities.filter { it.id in comm.members }
            store.insertCommunity(docId, comm.members, members.joinToString(", ") { it.name }.take(400))
        }

        Embedder.release("index built")
        LlmEngine.release("index built")
        Log.i(TAG, "indexed '$docName': ${chunks.size} chunks, ${entities.size} entities, ${relations.size} relations")
        return docId
    }

    /** Entity-centric local search + community context for the same query. */
    fun retrieve(
        ctx: Context,
        docId: Long,
        query: String,
        contextBudgetChars: Int = 1900
    ): Packed {
        val store = GraphStore(ctx)
        Embedder.ensure(ctx)
        val qvec = Embedder.embedOne(query)

        val entities = store.entitiesFor(docId)
        val relations = store.relationsFor(docId)
        val chunks = store.chunksFor(docId)

        // 1) seed entities by cosine
        val withVecs = entities.filter { it.vec != null }
        val scored = withVecs.map { it to Embedder.cosine(qvec, it.vec!!) }
            .sortedByDescending { it.second }
        val seeds = scored.take(8).map { it.first }
        val seedIds = seeds.map { it.id }.toSet()

        // 2) 1-hop expansion over relations
        val neighbourIds = HashSet<Long>()
        for (r in relations) {
            if (r.headId in seedIds) neighbourIds.add(r.tailId)
            if (r.tailId in seedIds) neighbourIds.add(r.headId)
        }
        neighbourIds.removeAll(seedIds)
        val allEntityIds = seedIds + neighbourIds.take(10)

        // 3) supporting chunks: linked to these entities, ranked by cosine
        val chunkScore = HashMap<Long, Float>()
        for (c in chunks) {
            val v = c.vec ?: continue
            chunkScore[c.id] = Embedder.cosine(qvec, v)
        }
        val linkedChunks = HashSet<Long>()
        for (eId in allEntityIds) linkedChunks.addAll(store.chunkIdsForEntity(eId))
        val topChunks = chunks.filter { it.id in linkedChunks }
            .sortedByDescending { chunkScore[it.id] ?: -1f }
            .take(6)
            .toMutableList()
        if (topChunks.isEmpty()) {
            topChunks.addAll(chunks.sortedByDescending { chunkScore[it.id] ?: -1f }.take(3))
        }

        // 4) community summaries ranked by member-entity cosine
        val communities = store.communitiesFor(docId)
        val commScore = communities.map { c ->
            val members = store.communityMembers(c.id)
            val best = members.mapNotNull { it.vec }.maxOfOrNull { Embedder.cosine(qvec, it) } ?: -1f
            c to best
        }.sortedByDescending { it.second }.take(3).map { it.first }

        Embedder.release("retrieval done")

        return Packed(
            context = packContext(seeds, relations.filter { it.headId in allEntityIds && it.tailId in allEntityIds },
                topChunks, commScore, contextBudgetChars),
            entities = seeds,
            relations = relations.filter { it.headId in allEntityIds || it.tailId in allEntityIds }.take(12),
            chunks = topChunks,
            communitySummaries = commScore.map { it.summary }
        )
    }

    /**
     * Retrieval across ALL indexed documents — the chat's memory. Every doc
     * gets a normal [retrieve]; the per-doc packs are then re-ranked by their
     * best chunk/entity cosine and merged under one budget, each section
     * prefixed with the document it came from so the SLM can cite it.
     */
    fun retrieveAcross(
        ctx: Context,
        query: String,
        contextBudgetChars: Int = 900
    ): Packed? {
        val store = GraphStore(ctx)
        val docIds = store.docIds()
        if (docIds.isEmpty()) return null

        Embedder.ensure(ctx)
        val qvec = Embedder.embedOne(query)

        data class Scored(val docId: Long, val docName: String, val packed: Packed, val best: Float)

        val scored = ArrayList<Scored>()
        for (docId in docIds.take(12)) {
            val packed = retrieve(ctx, docId, query, contextBudgetChars = Int.MAX_VALUE)
            val name = store.docName(docId) ?: "document #" + docId
            val bestChunk = packed.chunks.maxOfOrNull { c ->
                c.vec?.let { Embedder.cosine(qvec, it) } ?: -1f
            } ?: -1f
            val bestEntity = packed.entities.maxOfOrNull { e ->
                e.vec?.let { Embedder.cosine(qvec, it) } ?: -1f
            } ?: -1f
            if (bestChunk > -0.5f || bestEntity > -0.5f) {
                scored.add(Scored(docId, name, packed, maxOf(bestChunk, bestEntity)))
            }
        }
        Embedder.release("cross-doc retrieval done")
        if (scored.isEmpty()) return null
        scored.sortByDescending { it.best }

        // merge: best document speaks first, later docs fill the remaining budget
        val sb = StringBuilder()
        var used = 0
        var first = true
        var topEntities = listOf<GraphStore.EntityRow>()
        var topRelations = listOf<GraphStore.RelationRow>()
        var topChunks = listOf<GraphStore.ChunkRow>()
        var topCommunities = listOf<String>()

        for (s in scored) {
            if (used >= contextBudgetChars) break
            val room = contextBudgetChars - used
            val body = s.packed.context
            if (body.isBlank()) continue
            val share = if (first) room else (room * 0.5f).toInt().coerceAtLeast(220)
            val part = body.take(share)
            val header = if (first) "" else "[from \u201C" + s.docName + "\u201D]\n"
            sb.append(header).append(part).append("\n\n")
            used += part.length + header.length + 2
            first = false
            if (topEntities.isEmpty()) {
                topEntities = s.packed.entities
                topRelations = s.packed.relations
                topChunks = s.packed.chunks
                topCommunities = s.packed.communitySummaries
            }
        }
        if (sb.isBlank()) return null
        return Packed(
            context = sb.toString().trim(),
            entities = topEntities,
            relations = topRelations,
            chunks = topChunks,
            communitySummaries = topCommunities
        )
    }

    /** Deterministic, budgeted, citation-aware context assembly. */
    private fun packContext(
        entities: List<GraphStore.EntityRow>,
        relations: List<GraphStore.RelationRow>,
        chunks: List<GraphStore.ChunkRow>,
        communities: List<GraphStore.CommunityRow>,
        budget: Int
    ): String {
        val sb = StringBuilder()
        var used = 0

        fun add(section: String, body: () -> String) {
            if (used >= budget) return
            val b = body()
            if (b.isBlank()) return
            val room = budget - used
            val text = ("[$section]\n" + b).take(room)
            sb.append(text).append("\n\n")
            used += text.length + 2
        }

        if (entities.isNotEmpty()) {
            add("KEY CONCEPTS") {
                entities.take(8).joinToString("\n") { e ->
                    "- ${e.name} (${e.type}): ${e.desc.ifBlank { "mentioned in the document" }}"
                }
            }
        }
        if (relations.isNotEmpty()) {
            add("RELATIONSHIPS") {
                relations.take(8).joinToString("\n") { r ->
                    "- ${r.headName} --${r.rel}--> ${r.tailName}"
                        .let { if (r.desc.isNotBlank()) "$it — ${r.desc}" else it }
                }
            }
        }
        if (communities.isNotEmpty()) {
            add("DOCUMENT THEMES") {
                communities.joinToString("\n") { "- ${it.summary.take(220)}" }
            }
        }
        if (chunks.isNotEmpty()) {
            add("SOURCE PASSAGES (verbatim)") {
                chunks.take(4).joinToString("\n\n") { c ->
                    "(page ${c.page}) ${c.text.take(450)}"
                }
            }
        }
        return sb.toString().trim()
    }
}
