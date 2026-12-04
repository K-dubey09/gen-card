package com.gencard.mobile.graphrag

/**
 * The **no-SLM knowledge-graph extractor** — GraphRAG's concept/relation
 * engine, rebuilt to run in MILLISECONDS instead of minutes.
 *
 * WHY IT EXISTS
 * The old build asked Qwen2.5-1.5B to read every chunk and write JSON
 * entities/relations. On a phone that meant ~3-8 tokens/s of JSON decoding
 * per chunk-pair — minutes of wall time for one document, and the SLM had to
 * be loaded into RAM just to build an index. This engine replaces that
 * entirely with deterministic linguistics, so:
 *
 *   - indexing NEVER loads the SLM (Qwen is used only to ANSWER — chat
 *     replies and study cards);
 *   - the graph is built in one pass over the text: O(text × candidates),
 *     no model calls at all;
 *   - output is 100% deterministic (same document → byte-identical graph),
 *     which also makes index reuse a pure hash match — other models and
 *     workers (Cards, Read, Chat, future engines) all consume the SAME
 *     stored graph without re-running any pipeline.
 *
 * HOW IT WORKS (classic keyword-graph linguistics, RAKE-flavoured)
 *
 *   1. Sentences are split on terminal punctuation + newlines.
 *   2. Candidate phrases are word n-grams (1-3) between stopwords; long CJK
 *      runs additionally produce character shingles. Every candidate is
 *      scored RAKE-style:  wordScore = degree(word)/freq(word),
 *      phraseScore = Σ wordScore × boosts (mid-sentence capitalisation,
 *      all-caps acronym, repeat frequency, early position).
 *   3. Substring candidates are folded into their best longer phrase.
 *   4. Type inference is rule-based: formula/fact (digits + units),
 *      person (honorifics, "by X"), place (geo nouns), acronym (ALL CAPS),
 *      event (years, war/revolution vocabulary), concept (abstract suffixes),
 *      term (default).
 *   5. Relations come from a pattern table over the text BETWEEN two
 *      entity mentions in one sentence ("is", "defined as", "includes",
 *      "causes", "uses", "part of", "depends on", …); two co-mentioned
 *      entities in a short sentence otherwise get a "co-occurs" edge.
 *   6. Entity descriptions are the best (definitional-first) sentence that
 *      mentions the entity — factual by construction, never hallucinated.
 *
 * Output shape is IDENTICAL to the old SLM contract
 * ([ExtractionJson.EntityOut]/[ExtractionJson.RelationOut]), so the graph
 * merge, embedding, storage and retrieval layers are untouched.
 */
object LightExtractor {

    /** Per-chunk caps — keep the graph dense-but-clean for any document size. */
    private const val MAX_ENTITIES_PER_CHUNK = 16
    private const val MAX_RELATIONS_PER_CHUNK = 8

    private const val MAX_PHRASE_CHARS = 48
    private const val REL_GAP_CHARS = 80

    // ── stopwords (compact English core; other scripts work via shingles) ──
    private val STOP = hashSetOf(
        "the", "a", "an", "and", "or", "but", "if", "then", "else", "when", "while",
        "of", "to", "in", "on", "at", "by", "for", "with", "about", "as", "into",
        "through", "between", "from", "up", "down", "out", "over", "under", "again",
        "further", "once", "here", "there", "all", "any", "both", "each", "few",
        "more", "most", "other", "some", "such", "no", "nor", "not", "only", "own",
        "same", "so", "than", "too", "very", "can", "will", "just", "should", "now",
        "is", "are", "was", "were", "be", "been", "being", "have", "has", "had",
        "having", "do", "does", "did", "doing", "would", "could", "ought", "it",
        "its", "this", "that", "these", "those", "i", "you", "he", "she", "we",
        "they", "them", "his", "her", "their", "our", "your", "my", "me", "him",
        "us", "also", "may", "might", "must", "shall", "using", "used", "use",
        "one", "two", "three", "first", "second", "third", "new", "like", "via",
        "per", "etc", "eg", "ie", "called", "known", "given", "shown", "example",
        "examples", "note", "chapter", "section", "figure", "table", "page",
        "mr", "mrs", "ms", "dr", "prof", "sir",
        // question/relative words + remaining high-frequency function words
        "which", "who", "whom", "whose", "where", "why", "how", "what",
        "because", "since", "until", "unless", "whether", "though", "although",
        "during", "after", "before", "inside", "outside", "without", "within",
        "along", "across", "above", "below", "near", "against", "among",
        "around", "behind", "beyond", "every", "toward", "towards", "upon"
    )

    /**
     * Common English verb forms — segment BREAKS (like stopwords) so candidate
     * phrases stay noun-ish ("Calvin cycle", "thylakoid membranes") instead of
     * absorbing the predicate ("Calvin cycle uses ATP"). Docs in other scripts
     * simply never match them and fall back to plain stopword segmentation.
     */
    private val VERBS = hashSetOf(
        "convert", "converts", "converted", "converting", "absorb", "absorbs",
        "absorbed", "absorbing", "occur", "occurs", "occurred", "produce", "produces",
        "produced", "producing", "build", "builds", "built", "building", "release",
        "releases", "released", "releasing", "cause", "causes", "caused", "causing",
        "study", "studies", "studied", "studying", "discover", "discovers",
        "discovered", "discovering", "cover", "covers", "covered", "covering",
        "matter", "matters", "mattered", "launch", "launches", "launched",
        "launching", "begin", "begins", "began", "beginning", "begun", "start",
        "starts", "started", "starting", "end", "ends", "ended", "ending", "uses", "include", "includes", "included", "including", "contain",
        "contains", "contained", "consist", "consists", "consisted", "refer",
        "refers", "referred", "denote", "denotes", "mean", "means", "meant",
        "create", "creates", "created", "creating", "trigger", "triggers",
        "triggered", "lead", "leads", "leading", "led", "result", "results",
        "resulting", "affect", "affects", "affected", "affecting", "increase",
        "increases", "increased", "decrease", "decreases", "decreased", "reduce",
        "reduces", "reduced", "improve", "improves", "improved", "influence",
        "influences", "influenced", "depend", "depends", "depending", "require",
        "requires", "required", "apply", "applies", "applied", "employ",
        "employs", "employed", "utilize", "utilizes", "utilized", "carry",
        "carries", "carried", "perform", "performs", "performed", "happen",
        "happens", "happened", "take", "takes", "taking", "took", "make",
        "makes", "made", "making", "get", "gets", "getting", "got", "become",
        "becomes", "became", "becoming", "grow", "grows", "grew", "growing",
        "live", "lives", "lived", "living", "find", "finds", "found", "finding",
        "show", "shows", "showed", "showing", "measure", "measures", "measured",
        "measuring", "describe", "describes", "described", "describing",
        "store", "stores", "stored", "storing", "move", "moves", "moved",
        "moving", "flow", "flows", "flowed", "flowing", "travel", "travels",
        "travelled", "traveling", "work", "works", "worked", "working",
        "help", "helps", "helped", "helping", "allow", "allows", "allowed",
        "allowing", "enable", "enables", "enabled", "enabling", "provide",
        "provides", "provided", "providing", "supply", "supplies", "supplied",
        "support", "supports", "supported", "supporting", "form", "forms",
        "formed", "forming", "generate", "generates", "generated", "generating"
    )

    private val WORD = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}'’\\-]*")

    private val UNIT = Regex(
        "\\d\\s?(kg|g|km|cm|mm|ml|l|hz|khz|mhz|ghz|ms|secs?|mins?|hrs?|kcal|cal|kj|j|v|mv|kw|w|pa|kpa|bar|atm|mol|%|°c|°f)\\b",
        RegexOption.IGNORE_CASE
    )
    private val YEAR = Regex("(1[5-9]\\d\\d|20\\d\\d)")
    private val HONORIFIC = Regex("(mr|mrs|ms|dr|prof|sir|shri|smt|madam)\\.?\\s+", RegexOption.IGNORE_CASE)
    private val GEO = Regex(
        "\\b(city|state|country|capital|river|mountain|ocean|sea|desert|island|continent|valley|district|lake)\\b",
        RegexOption.IGNORE_CASE
    )
    private val EVENT_WORDS = Regex(
        "\\b(war|revolution|battle|treaty|independence|rebellion|uprising|empire|dynasty)\\b",
        RegexOption.IGNORE_CASE
    )
    private val CONCEPT_SUFFIX = Regex("(tion|ment|ness|ity|ence|ance|ism|ology|graphy|sion)$")
    private val ABSTRACT_SCI = Regex(
        "\\b(theory|principle|law|force|energy|process|system|method|structure|function|cycle|field)\\b",
        RegexOption.IGNORE_CASE
    )

    // relation pattern table: text-between (lowercased, trimmed) → relation label
    private val REL_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("^(is|are|was|were)\\s+(a|an|the)?\\s*(one|part|type|kind|form|result|process|unit|measure)?") to "is",
        Regex("\\b(refers to|is defined as|are defined as|means|denotes|is called|are called|known as)\\b") to "defined-as",
        Regex("\\b(consists of|consist of|comprises|is made of|are made of|made up of|includes|include|contains|contain|has|have)\\b") to "includes",
        Regex("\\b(causes|cause|leads to|lead to|results in|result in|gives rise to|triggers|produce[sd]?|creates)\\b") to "causes",
        Regex("\\b(uses|use[d]?|utilizes|applies|employs|relies on|is based on|are based on|requires)\\b") to "uses",
        Regex("\\b(part of|component of|member of|belongs to|lies in|is located in)\\b") to "part-of",
        Regex("\\b(depends on|depends upon|is determined by|are determined by|is proportional to)\\b") to "depends-on",
        Regex("\\b(increases|increase[sd]?|decreases|decrease[sd]?|improves|reduces|affects|affect[sd]?|influences|influence[sd]?)\\b") to "affects",
        Regex("\\b(such as|for example|for instance|e\\.?g\\.?|examples? include|an example of)\\b") to "has-example",
        Regex("\\b(also called|also known as|abbreviated as|short for)\\b") to "alias-of",
        Regex("\\b(measured (in|by)|is measured|are measured|expressed (in|as))\\b") to "measured-in",
        Regex("\\b(occurs|happen[s]?ed?|takes place|found in|exists in|lives in|grows)\\b") to "occurs-in"
    )

    // ── public API ──────────────────────────────────────────────────────────

    /**
     * Extract entities + relations for every chunk. No model calls, no I/O —
     * pure CPU over strings (≈ tens of milliseconds for a whole document).
     * Order matches the input; never throws.
     */
    fun extractBatch(texts: List<String>): List<ExtractionJson.Extraction> =
        texts.map { extract(it) }

    /** One chunk → its extraction. Deterministic; blank text → EMPTY. */
    fun extract(text: String): ExtractionJson.Extraction {
        if (text.isBlank()) return ExtractionJson.EMPTY
        return try {
            extractInner(text)
        } catch (_: Throwable) {
            ExtractionJson.EMPTY // indexing must never fail because of the extractor
        }
    }

    private fun extractInner(text: String): ExtractionJson.Extraction {
        val sentences = splitSentences(text)

        // 1) candidate phrases + RAKE-style scores
        val candidates = scoreCandidates(sentences)

        // 2) fold substrings into best longer phrases, take the top-K
        val chosen = foldAndRank(candidates)

        if (chosen.isEmpty()) return ExtractionJson.EMPTY

        // 3) per-entity: best descriptive sentence + rule-based type
        val byLower = LinkedHashMap<String, Cand>() // lower → phrase (keep richer casing)
        for (c in chosen) byLower.putIfAbsent(c.lower, c)

        val entities = ArrayList<ExtractionJson.EntityOut>(byLower.size)
        val descOf = HashMap<String, String>()     // lower → description
        for (c in byLower.values) {
            val sent = bestSentenceFor(c, sentences)
            descOf[c.lower] = sent ?: ""
            entities.add(
                ExtractionJson.EntityOut(
                    name = c.display,
                    type = typeOf(c.display, sent ?: ""),
                    desc = descOf[c.lower] ?: ""
                )
            )
        }

        // 4) relations: scan each sentence for entity mentions, classify the span between them
        val relations = ArrayList<ExtractionJson.RelationOut>()
        val seenRel = HashSet<String>()
        for (s in sentences) {
            if (s.length > 600) continue // very long lines (tables/logs) → too noisy for edges
            val hits = findMentions(s, byLower.values.toList())
            if (hits.size < 2) continue
            for (i in 0 until hits.size - 1) {
                for (j in i + 1 until minOf(hits.size, i + 4)) { // pairs among near neighbours
                    val a = hits[i]; val b = hits[j]
                    if (a.lower == b.lower) continue
                    val between = s.substring(a.end.coerceAtMost(s.length), b.start.coerceAtLeast(a.end)).trim()
                    if (between.length > REL_GAP_CHARS) continue
                    val rel = classifyBetween(between)
                        ?: if (between.isBlank() && s.length <= 180) "co-occurs" else continue
                    val key = "${a.lower}|$rel|${b.lower}"
                    if (!seenRel.add(key)) continue
                    if (relations.size >= MAX_RELATIONS_PER_CHUNK) break
                    relations.add(
                        ExtractionJson.RelationOut(
                            head = a.display, relation = rel, tail = b.display,
                            desc = s.take(120).trim()
                        )
                    )
                }
                if (relations.size >= MAX_RELATIONS_PER_CHUNK) break
            }
        }

        return ExtractionJson.Extraction(entities, relations)
    }

    // ── sentence splitting ──────────────────────────────────────────────────

    private fun splitSentences(text: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        // abbreviations whose '.' must NOT terminate a sentence
        val abbrev = hashSetOf("mr", "mrs", "ms", "dr", "prof", "st", "vs", "etc", "ie", "eg", "no", "approx", "fig")
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            sb.append(ch)
            val terminal = ch == '.' || ch == '!' || ch == '?' || ch == '।'
            val nextIsSpace = i + 1 == text.length || text[i + 1] == ' ' || text[i + 1] == '\n' || text[i + 1] == '\t'
            var blocked = false
            if (terminal && ch == '.' && nextIsSpace) {
                // "Dr. " / "etc. " — the token right before the dot is an abbreviation
                val tok = sb.toString().trimEnd().trimEnd('.').takeLastWhile { it.isLetterOrDigit() }.lowercase()
                if (tok in abbrev) blocked = true
            }
            if ((terminal && nextIsSpace && !blocked) || ch == '\n') {
                val s = sb.toString().trim()
                if (s.length >= 4) out.add(s)
                sb.setLength(0)
            }
            i++
        }
        val rest = sb.toString().trim()
        if (rest.length >= 4) out.add(rest)
        return out
    }

    // ── candidate scoring (RAKE-flavoured) ──────────────────────────────────

    private class Cand(
        val display: String, val lower: String,
        var freq: Int = 0, var score: Double = 0.0,
        var firstSentence: Int = Int.MAX_VALUE, var capBoost: Double = 1.0
    )

    private fun scoreCandidates(sentences: List<String>): List<Cand> {
        val wordFreq = HashMap<String, Int>()
        val wordDegree = HashMap<String, Int>()
        val cands = LinkedHashMap<String, Cand>()

        sentences.forEachIndexed { si, sentenceRaw ->
            val words = WORD.findAll(sentenceRaw).toList().map { it.value }
            // segment the token stream between stopwords/verbs; `from` is the
            // token offset of the segment inside the SENTENCE (0 = sentence head)
            fun flushSegment(from: Int, segTokens: List<String>) {
                val n = segTokens.size
                if (n == 0) return
                for (len in 1..minOf(3, n)) {
                    for (start in 0..(n - len)) {
                        val slice = segTokens.subList(start, start + len)
                        val display = slice.joinToString(" ")
                        if (display.length < 2 || display.length > MAX_PHRASE_CHARS) continue
                        val lower = display.lowercase()
                        if (STOP.contains(lower)) continue
                        if (lower.all { it.isDigit() || !it.isLetterOrDigit() }) continue
                        val c = cands.getOrPut(lower) { Cand(display, lower) }
                        c.freq += 1
                        if (si < c.firstSentence) c.firstSentence = si
                        // capitalisation signal (Latin scripts): mid-sentence Capitalised,
                        // ALL-CAPS acronym, sentence-initial subject
                        if (slice.any { w -> w.first().isUpperCase() && w.first().code < 0x250 }) {
                            val atStart = (from + start) == 0
                            if (!atStart) c.capBoost = maxOf(c.capBoost, 1.5)
                            else c.capBoost = maxOf(c.capBoost, 1.3)
                            if (slice.all { w -> w.length in 2..6 && w.all { it.isUpperCase() } }) {
                                c.capBoost = maxOf(c.capBoost, 1.6)
                            }
                        }
                        for (w in slice) {
                            val lw = w.lowercase()
                            wordFreq[lw] = (wordFreq[lw] ?: 0) + 1
                            wordDegree[lw] = (wordDegree[lw] ?: 0) + n
                        }
                    }
                }
            }

            val tokens = ArrayList<String>()
            var tokIdx = 0
            for (w in words) {
                val lw = w.lowercase()
                val isBreak = (lw.length <= 20 && (STOP.contains(lw) || VERBS.contains(lw)))
                if (isBreak) {
                    flushSegment(tokIdx - tokens.size, tokens)
                    tokens.clear()
                    tokIdx++
                } else {
                    tokens.add(w)
                    tokIdx++
                }
            }
            flushSegment(tokIdx - tokens.size, tokens)

            // CJK shingles: long ideograph runs get char 2/3-grams (no spaces in CJK)
            for (m in Regex("[\\u4E00-\\u9FFF]{4,}").findAll(sentenceRaw)) {
                val run = m.value
                val lim = minOf(run.length, 12)
                for (n in intArrayOf(2, 3)) {
                    var k = 0
                    while (k + n <= lim) {
                        val shingle = run.substring(k, k + n)
                        val c = cands.getOrPut(shingle) { Cand(shingle, shingle) }
                        c.freq += 1
                        if (si < c.firstSentence) c.firstSentence = si
                        k += 1
                    }
                }
            }
        }

        // RAKE score per candidate — single words carry a ×1.5 (strong names
        // like NASA / chlorophyll must survive next to their 2-3 word phrases).
        for (c in cands.values) {
            var sum = 0.0
            for (w in WORD.findAll(c.lower).map { it.value }) {
                val f = wordFreq[w] ?: 1
                val d = wordDegree[w] ?: 1
                sum += d.toDouble() / f.toDouble()
            }
            val nWords = WORD.findAll(c.lower).count().coerceAtLeast(1)
            var s = sum * (if (nWords == 1) 1.5 else 1.0) * c.capBoost
            if (c.freq >= 2) s *= 1.3
            if (c.firstSentence <= 1) s *= 1.25
            c.score = s
        }
        return cands.values.toList()
    }

    private fun foldAndRank(cands: List<Cand>): List<Cand> {
        val sorted = cands.sortedWith(
            compareByDescending<Cand> { it.score }.thenByDescending { it.freq }.thenBy { it.lower }
        )
        val kept = ArrayList<Cand>()
        val keptLower = ArrayList<String>()
        for (c in sorted) {
            val covered = keptLower.any { k -> k.contains(c.lower) }
            if (!covered) { kept.add(c); keptLower.add(c.lower) }
            if (kept.size >= MAX_ENTITIES_PER_CHUNK) break
        }
        return kept
    }

    // ── entity description + typing ─────────────────────────────────────────

    /** Prefer a definitional sentence ("X is/refers to/means …"), else first mention. */
    private fun bestSentenceFor(c: Cand, sentences: List<String>): String? {
        var first: String? = null
        for (s in sentences) {
            if (!containsPhrase(s, c.lower)) continue
            if (first == null) first = s
            val low = s.lowercase()
            val idx = low.indexOf(c.lower)
            if (idx >= 0) {
                val after = low.substring(idx, minOf(low.length, idx + c.lower.length + 40))
                if (Regex("^(is|are|was|were|refers to|means|denotes|is called|known as|consists of|includes|causes)\\b")
                        .containsMatchIn(after.drop(c.lower.length).trim())
                ) return s
            }
        }
        return first
    }

    /** Case-insensitive containment with Latin word-boundary respect. */
    private fun containsPhrase(sentence: String, lowerPhrase: String): Boolean {
        val low = sentence.lowercase()
        var idx = low.indexOf(lowerPhrase)
        while (idx >= 0) {
            val before = if (idx == 0) ' ' else low[idx - 1]
            val afterIdx = idx + lowerPhrase.length
            val after = if (afterIdx >= low.length) ' ' else low[afterIdx]
            val latinBefore = before in 'a'..'z'
            val latinAfter = after in 'a'..'z'
            if (!latinBefore && !latinAfter) return true
            idx = low.indexOf(lowerPhrase, idx + 1)
        }
        return false
    }

    private fun typeOf(phrase: String, sentence: String): String {
        val p = phrase.trim()
        if (p.contains('=') || (Regex("\\d").containsMatchIn(p) && Regex("[+×÷/^]").containsMatchIn(p))) return "formula"
        if (Regex("\\d").containsMatchIn(p) && UNIT.containsMatchIn(p)) return "fact"
        if (HONORIFIC.containsMatchIn(sentence) && p.first().isUpperCase()) return "person"
        if (GEO.containsMatchIn(sentence) && p.first().isUpperCase()) return "place"
        val letters = p.filter { it.isLetter() }
        if (letters.length in 2..8 && letters.all { it.isUpperCase() }) return "term" // acronym
        if (YEAR.containsMatchIn(p) || (p.first().isUpperCase() && EVENT_WORDS.containsMatchIn(sentence))) return "event"
        if (ABSTRACT_SCI.containsMatchIn(sentence) && Regex("\\b(method|process|technique|procedure|algorithm|reaction|cycle|system)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(p)
        ) return "method"
        val lastWord = p.substringAfterLast(' ')
        if (lastWord.length > 5 && CONCEPT_SUFFIX.containsMatchIn(lastWord.lowercase())) return "concept"
        return if (p.any { it.isUpperCase() && it.code < 0x250 }) "term" else "concept"
    }

    // ── relations ───────────────────────────────────────────────────────────

    private class Mention(val lower: String, val display: String, val start: Int, val end: Int)

    private fun findMentions(sentence: String, phrases: List<Cand>): List<Mention> {
        val low = sentence.lowercase()
        val hits = ArrayList<Mention>()
        for (c in phrases) {
            var idx = low.indexOf(c.lower)
            while (idx >= 0) {
                val end = idx + c.lower.length
                val before = if (idx == 0) ' ' else low[idx - 1]
                val after = if (end >= low.length) ' ' else low[end]
                if (!(before in 'a'..'z') && !(after in 'a'..'z')) {
                    hits.add(Mention(c.lower, c.display, idx, end))
                    break // first occurrence per entity per sentence
                }
                idx = low.indexOf(c.lower, idx + 1)
            }
        }
        return hits.sortedBy { it.start }
    }

    private fun classifyBetween(betweenLower: String): String? {
        if (betweenLower.isEmpty()) return null
        for ((re, label) in REL_PATTERNS) {
            if (re.containsMatchIn(betweenLower)) return label
        }
        return null
    }
}
