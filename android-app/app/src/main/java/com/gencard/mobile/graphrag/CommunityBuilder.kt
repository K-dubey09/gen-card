package com.gencard.mobile.graphrag

import com.gencard.mobile.LlmEngine

/**
 * Community detection over the extracted knowledge graph — the GraphRAG
 * "global" layer (à la Microsoft GraphRAG's community summaries, sized for a
 * phone).
 *
 * Algorithm: deterministic **label propagation** (LPA) on the undirected
 * relation graph — O(edges × iterations), no external native deps (Leiden/
 * Louvain would need modularity optimisation + JNI; LPA gives comparable
 * clusters for the small graphs a document produces, typically 30-300 nodes).
 * Each community is then summarised by the SLM into 2-3 sentences; the
 * summaries are what makes GLOBAL questions answerable ("what are the main
 * themes of this PDF?") without reading every chunk.
 */
object CommunityBuilder {

    data class Community(val members: MutableList<Long>)

    fun detect(
        entities: List<GraphStore.EntityRow>,
        relations: List<GraphStore.RelationRow>,
        maxIterations: Int = 8,
        minCommunitySize: Int = 2
    ): List<Community> {
        if (entities.isEmpty()) return emptyList()
        val byName = entities.associateBy { it.name.lowercase() }
        val idOf = HashMap<String, Long>()      // lower(name) → entity id
        val adj = HashMap<Long, MutableMap<Long, Int>>()
        entities.forEach { idOf[it.name.lowercase()] = it.id }
        for (r in relations) {
            val h = idOf[r.headName.lowercase()] ?: continue
            val t = idOf[r.tailName.lowercase()] ?: continue
            if (h == t) continue
            adj.getOrPut(h) { HashMap() }.merge(t, 1, Int::plus)
            adj.getOrPut(t) { HashMap() }.merge(h, 1, Int::plus)
        }

        // init: each node its own label; iterate: adopt the neighbour label with max weight
        val labels = HashMap<Long, Long>()
        entities.forEach { labels[it.id] = it.id }
        val ids = entities.map { it.id }
        // deterministic order: by id
        val order = ids.sorted()
        for (it0 in 0 until maxIterations) {
            var changed = false
            for (node in order) {
                val nbrs = adj[node] ?: continue
                val votes = HashMap<Long, Int>()
                var bestW = 0
                for ((n, w) in nbrs) {
                    val l = labels[n] ?: continue
                    val total = votes.merge(l, w, Int::plus)
                    if (total > bestW) bestW = total
                }
                if (votes.isEmpty()) continue
                val current = labels[node]!!
                val best = votes.entries.filter { it.value == bestW }.minByOrNull { it.key }?.key ?: continue
                if (best != current) { labels[node] = best; changed = true }
            }
            if (!changed) break
        }

        val groups = HashMap<Long, MutableList<Long>>()
        for (node in order) groups.getOrPut(labels[node]!!) { mutableListOf() }.add(node)

        // merge singletons into the largest community so nothing is lost
        val sizeable = groups.values.filter { it.size >= minCommunitySize }.sortedByDescending { it.size }
        val singletons = groups.values.filter { it.size < minCommunitySize }.flatten()
        if (sizeable.isEmpty()) {
            return if (ids.isEmpty()) emptyList() else listOf(Community(ids.toMutableList()))
        }
        val out = sizeable.map { Community(it.toMutableList()) }
        if (singletons.isNotEmpty()) out[0].members.addAll(singletons)
        return out
    }

    /** SLM summary for one community (2-3 sentences, ≤ 260 chars). */
    fun summarize(members: List<GraphStore.EntityRow>, relations: List<GraphStore.RelationRow>): String {
        val names = members.take(12).joinToString(", ") { it.name }
        val relLines = relations
            .filter { r ->
                members.any { it.name.equals(r.headName, true) } &&
                    members.any { it.name.equals(r.tailName, true) }
            }
            .take(10)
            .joinToString("\n") { "- ${it.headName} --${it.relation}--> ${it.tailName}: ${it.desc}" }
        val user = "Facts extracted from one document:\n" +
            "Entities: $names\n" +
            (if (relLines.isNotBlank()) "Relations:\n$relLines\n" else "") +
            "\nIn 2-3 plain sentences (max 60 words), describe what this group of concepts is about. " +
            "Output only the description."
        return try {
            LlmEngine.chat("You compress study notes. Be factual, use only given facts.", user, temperature = 0.3f)
                .replace(Regex("\\s+"), " ").trim().take(600)
        } catch (t: Throwable) {
            names.take(200)
        }
    }
}
