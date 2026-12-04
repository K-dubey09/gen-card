package com.gencard.mobile.graphrag

/**
 * Community detection over the extracted knowledge graph — the GraphRAG
 * "global" layer (à la Microsoft GraphRAG's community summaries, sized for a
 * phone).
 *
 * Detection: deterministic **label propagation** (LPA) on the undirected
 * relation graph — O(edges × iterations), no external native deps (Leiden/
 * Louvain would need modularity optimisation + JNI; LPA gives comparable
 * clusters for the small graphs a document produces, typically 30-300 nodes).
 *
 * Summaries: **deterministic templates** — no SLM. Each theme is rendered
 * from its highest-frequency member entities plus its strongest internal
 * relation edges ("Theme: A, B, C. Links: A --is--> B"). The old build spent
 * a Qwen call per summary batch (10-30 s on a phone); these templates cost
 * microseconds, never hallucinate, and keep GLOBAL questions ("what are the
 * main themes of this PDF?") answerable from the stored graph alone.
 */
object CommunityBuilder {

    data class Community(val members: MutableList<Long>)

    fun detect(
        entities: List<GraphRows.EntityRow>,
        relations: List<GraphRows.RelationRow>,
        maxIterations: Int = 8,
        minCommunitySize: Int = 2
    ): List<Community> {
        if (entities.isEmpty()) return emptyList()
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
                    votes[l] = (votes[l] ?: 0) + w
                    if (votes[l]!! > bestW) bestW = votes[l]!!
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

    /**
     * Deterministic theme summaries — ONE string per community, aligned with
     * the input order (communities[i] → summaries[i]). Rendered from the
     * community's top-frequency members + strongest internal edges; ≤ 260
     * chars; identical input → identical output (index reuse stays a pure
     * hash match, and every model reading the stored graph sees the same
     * themes).
     */
    fun summarizeAll(
        communities: List<List<GraphRows.EntityRow>>,
        relations: List<GraphRows.RelationRow>,
        maxThemes: Int = 8
    ): List<String> {
        if (communities.isEmpty()) return emptyList()
        return communities.take(maxThemes).map { members ->
            val names = members.sortedByDescending { it.freq }
                .take(6)
                .joinToString(", ") { it.name }
            val memberNames = members.map { it.name.lowercase() }.toSet()
            val links = relations
                .filter {
                    it.headName.lowercase() in memberNames && it.tailName.lowercase() in memberNames
                }
                .sortedByDescending { it.weight }
                .take(3)
                .joinToString("; ") { "${it.headName} --${it.rel}--> ${it.tailName}" }
            ("Theme: $names" + if (links.isNotBlank()) ". Links: $links" else "").take(260)
        }
    }
}
