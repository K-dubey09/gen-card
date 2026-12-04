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
     * SLM summary for one community (2-3 sentences, ≤ 260 chars).
     * Kept as the deterministic-safe fallback used by [summarizeAll].
     */
    fun summarize(members: List<GraphStore.EntityRow>, relations: List<GraphStore.RelationRow>): String {
        val user = communityPrompt(members, relations)
        return try {
            LlmEngine.chat("You compress study notes. Be factual, use only given facts.", user, temperature = 0.3f)
                .replace(Regex("\\s+"), " ").trim().take(600)
        } catch (t: Throwable) {
            fallbackSummary(members)
        }
    }

    /**
     * ONE SLM call for ALL communities — the old path spent one call per
     * community (up to 8 extra model calls per indexed document). Each theme
     * becomes one short sentence; any theme the model fails to answer falls
     * back to its member-name list, so the output always aligns with the
     * input order (communities[i] → summaries[i]).
     */
    fun summarizeAll(
        communities: List<List<GraphStore.EntityRow>>,
        relations: List<GraphStore.RelationRow>,
        maxThemes: Int = 8
    ): List<String> {
        if (communities.isEmpty()) return emptyList()
        val themes = communities.take(maxThemes)
        val body = themes.mapIndexed { i, members ->
            val names = members.take(10).joinToString(", ") { it.name }
            val relLines = relations
                .filter { r ->
                    members.any { it.name.equals(r.headName, true) } &&
                        members.any { it.name.equals(r.tailName, true) }
                }
                .take(4)
                .joinToString("; ") { "${it.headName} --${it.rel}--> ${it.tailName}" }
            "[${i + 1}] Entities: $names" + if (relLines.isNotBlank()) "\nRelations: $relLines" else ""
        }.joinToString("\n\n")
        val user = "A document was clustered into ${themes.size} THEMES (groups of concepts).\n" +
            "For each theme write ONE sentence (≤ 18 words) about what that theme covers, " +
            "using only the given facts.\n" +
            "Return JSON exactly: {\"themes\":[\"…\",\"…\"]} with ${themes.size} strings, in order.\n\n" +
            "THEMES:\n$body"
        val out = MutableList(themes.size) { i -> fallbackSummary(themes[i]) }
        try {
            val raw = LlmEngine.chat(
                "You compress study notes. Be factual, use only given facts. Output ONLY JSON.",
                user, temperature = 0.3f
            )
            val json = ExtractionJson.firstJsonObject(raw)
            val arr = json?.optJSONArray("themes")
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), themes.size)) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotBlank()) out[i] = s.replace(Regex("\\s+"), " ").take(260)
                }
            }
        } catch (_: Throwable) {
            // deterministic fallbacks already in place
        }
        return out
    }

    private fun communityPrompt(members: List<GraphStore.EntityRow>, relations: List<GraphStore.RelationRow>): String {
        val names = members.take(12).joinToString(", ") { it.name }
        val relLines = relations
            .filter { r ->
                members.any { it.name.equals(r.headName, true) } &&
                    members.any { it.name.equals(r.tailName, true) }
            }
            .take(10)
            .joinToString("\n") { "- ${it.headName} --${it.rel}--> ${it.tailName}: ${it.desc}" }
        return "Facts extracted from one document:\n" +
            "Entities: $names\n" +
            (if (relLines.isNotBlank()) "Relations:\n$relLines\n" else "") +
            "\nIn 2-3 plain sentences (max 60 words), describe what this group of concepts is about. " +
            "Output only the description."
    }

    private fun fallbackSummary(members: List<GraphStore.EntityRow>): String =
        members.take(12).joinToString(", ") { it.name }.take(200)
}
