package com.gencard.mobile.graphrag

import android.content.Context
import android.util.Log

/**
 * GraphRAG — retrieval-augmented generation over a KNOWLEDGE GRAPH, not just
 * a pile of chunk vectors (that plain "vector RAG" is strictly weaker here:
 * it retrieves page fragments, GraphRAG retrieves *concepts, how they connect
 * and what the document is about as a whole*).
 *
 * TWO REUSE GUARANTEES
 *  1. Index ONCE: a document is fingerprinted (name + text hash); re-sending
 *     the same document reuses the stored graph in O(1) — no pipeline re-run.
 *  2. Stored graph = shared memory: chunks, entities, relations, communities
 *     and their embeddings live in one SQLite store that EVERY model and
 *     worker reads (Chat retrieval, Cards per-topic packs, future engines)
 *     — nothing queries or rebuilds the graph again per consumer.
 *
 * INDEXING IS SLM-FREE: [LightExtractor] (deterministic linguistics) builds
 * entities/relations in milliseconds; only MiniLM embeddings run (int8 ONNX,
 * seconds). The 1.5B SLM is used exclusively to ANSWER (chat replies, cards)
 * — never to build the graph. A full 48-chunk index builds in ~2-5 s on a
 * phone (was 5-28 min with per-chunk SLM extraction).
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
        val entities: List<GraphRows.EntityRow>,
        val relations: List<GraphRows.RelationRow>,
        val chunks: List<GraphRows.ChunkRow>,
        val communitySummaries: List<String>
    )

    /**
     * Index a document end-to-end (FAST path — no SLM):
     * chunk → embed chunks (one batched MiniLM run) → deterministic
     * entity/relation extraction → graph merge (dedupe entities, ONE batched
     * concept-embedding run) → link chunks → community detection →
     * deterministic theme summaries.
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
        val hash = GraphRows.stableHash(fullText)
        val existing = store.findDoc(docName, hash)
        if (existing != null) {
            onProgress("index exists — reusing stored graph", 1, 1)
            return existing
        }

        onProgress("chunking", 0, 1)
        val chunks = (
            if (dkr != null) Chunker.chunkDkr(dkr, maxChunks)
            else Chunker.chunk(fullText)
            ).take(maxChunks)
        if (chunks.isEmpty()) throw IllegalStateException("No readable text found to index.")
        val docId = store.insertDoc(docName, hash, chunks.size)

        // 1) embed chunks (ONE batched MiniLM run — ONNX, a couple of seconds)
        Embedder.ensure(ctx)
        onProgress("embedding chunks", 0, chunks.size)
        val chunkVecs = run {
            val texts = chunks.map { "${it.text.take(512)}" }
            Embedder.embed(texts)
        }
        val chunkIds = chunks.mapIndexed { i, c ->
            store.insertChunk(docId, c.page, c.ord, c.text, chunkVecs[i])
        }

        // 2) deterministic entity/relation extraction — NO SLM, milliseconds
        //    (the old build made ~21 sequential Qwen calls here: minutes).
        onProgress("extracting concepts (fast)", 0, 1)
        val extractions = LightExtractor.extractBatch(chunks.map { it.text })

        // 3) merge entities across chunks (dedupe by name) — NO embedding in
        //    this pass; new concepts are collected first and embedded in ONE
        //    batched MiniLM call afterwards (the old loop paid one session
        //    run per new entity).
        val entityIds = HashMap<String, Long>() // lower(name) → entity id
        data class NewEntity(
            val name: String, val type: String, val desc: String,
            val text: String,                      // "name. desc" → embedding input
            var extraOccurrences: MutableList<String> = mutableListOf()
        )
        val newEntities = LinkedHashMap<String, NewEntity>() // lower(name) → pending insert

        extractions.forEachIndexed { i, ex ->
            for (e in ex.entities) {
                val key = e.name.lowercase()
                val knownId = entityIds[key]
                if (knownId != null) {
                    store.bumpEntityFreq(knownId, 1, e.desc.ifBlank { null })
                } else {
                    val pending = newEntities[key]
                    if (pending != null) {
                        pending.extraOccurrences.add(e.desc)
                    } else {
                        newEntities[key] = NewEntity(
                            name = e.name, type = e.type, desc = e.desc,
                            text = (e.name + ". " + e.desc).take(220)
                        )
                    }
                }
            }
        }

        // 4) embed + insert the new concepts, then replay per-chunk bumps so
        //    stored freq counts match the chunk occurrences exactly.
        if (newEntities.isNotEmpty()) {
            onProgress("embedding concepts", 0, 1)
            val vecs = Embedder.embed(newEntities.values.map { it.text })
            for ((idx, pending) in newEntities.values.withIndex()) {
                val newId = store.insertEntity(
                    docId, pending.name, pending.type, pending.desc, 1, vecs[idx]
                )
                entityIds[pending.name.lowercase()] = newId
                for (desc in pending.extraOccurrences) {
                    store.bumpEntityFreq(newId, 1, desc.ifBlank { null })
                }
            }
        }

        // 5) relations (resolved against the FULL entity set of the document,
        //    so cross-chunk references now survive) + chunk↔entity links.
        extractions.forEachIndexed { i, ex ->
            for (r in ex.relations) {
                val h = entityIds[r.head.lowercase()] ?: continue
                val t = entityIds[r.tail.lowercase()] ?: continue
                if (h == t) continue
                store.insertRelation(docId, h, t, r.relation, r.desc, 1, chunks[i].page, chunkIds[i])
            }
            for (name in ex.entities.map { it.name.lowercase() }.distinct()) {
                entityIds[name]?.let { store.linkChunkEntity(chunkIds[i], it) }
            }
        }

        // 6) communities + deterministic theme summaries (the old path spent
        //    SLM calls here too — now microseconds, still fully queryable).
        onProgress("building communities", 0, 1)
        val entities = store.entitiesFor(docId)
        val relations = store.relationsFor(docId)
        val communities = CommunityBuilder.detect(entities, relations)
        val maxSummaries = 8
        onProgress("summarizing themes", 1, 1)
        val summaries = CommunityBuilder.summarizeAll(
            communities.map { comm -> entities.filter { it.id in comm.members } },
            relations, maxThemes = maxSummaries
        )
        communities.forEachIndexed { i, comm ->
            store.insertCommunity(docId, comm.members, summaries.getOrElse(i) {
                entities.filter { it.id in comm.members }.joinToString(", ") { it.name }.take(400)
            })
        }
        // remaining (small) communities get a plain member-list summary — still queryable
        communities.drop(maxSummaries).forEach { comm ->
            val members = entities.filter { it.id in comm.members }
            store.insertCommunity(docId, comm.members, members.joinToString(", ") { it.name }.take(400))
        }

        Embedder.release("index built")
        Log.i(TAG, "indexed '$docName' (fast, SLM-free): ${chunks.size} chunks, ${entities.size} entities, ${relations.size} relations")
        return docId
    }

    /**
     * Entity-centric local search + community context for the same query.
     * Self-contained lifecycle: loads the embedder, embeds the query, ranks,
     * releases. (For batched callers that query many times per load, use
     * [retrieveWithVector] instead.)
     */
    fun retrieve(
        ctx: Context,
        docId: Long,
        query: String,
        contextBudgetChars: Int = 1900
    ): Packed {
        val store = GraphStore(ctx)
        Embedder.ensure(ctx)
        try {
            val qvec = Embedder.embedOne(query)
            return retrieveWithVector(store, docId, qvec, contextBudgetChars)
        } finally {
            Embedder.release("single-doc retrieval done")
        }
    }

    /**
     * Retrieval with a PRE-COMPUTED query vector — the caller owns the
     * Embedder lifecycle (ensure before, release after). This is the form
     * every multi-query consumer uses (cross-doc chat, card topics): ONE
     * embedder load amortised over N retrievals instead of one load per
     * query.
     */
    fun retrieveWithVector(
        store: GraphStore,
        docId: Long,
        queryVec: FloatArray,
        contextBudgetChars: Int = 1900
    ): Packed {
        val qvec = queryVec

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
     * Retrieval across ALL indexed documents — the chat's memory. ONE
     * embedder load + ONE query embedding total (the old path re-loaded the
     * session and re-embedded the query per document); every doc gets a
     * [retrieveWithVector], the per-doc packs are re-ranked by their best
     * chunk/entity cosine and merged under one budget, each section prefixed
     * with the document it came from so the SLM can cite it.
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
        val qvec = try {
            Embedder.embedOne(query)
        } catch (t: Throwable) {
            Embedder.release("cross-doc retrieval failed")
            throw t
        }

        data class Scored(val docId: Long, val docName: String, val packed: Packed, val best: Float)

        val scored = ArrayList<Scored>()
        for (docId in docIds.take(12)) {
            val packed = retrieveWithVector(store, docId, qvec, contextBudgetChars = Int.MAX_VALUE)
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
        var topEntities = listOf<GraphRows.EntityRow>()
        var topRelations = listOf<GraphRows.RelationRow>()
        var topChunks = listOf<GraphRows.ChunkRow>()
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
        entities: List<GraphRows.EntityRow>,
        relations: List<GraphRows.RelationRow>,
        chunks: List<GraphRows.ChunkRow>,
        communities: List<GraphRows.CommunityRow>,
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
