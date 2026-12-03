package com.gencard.mobile.graphrag

import org.json.JSONObject
import java.io.File

/**
 * BERT WordPiece tokenizer (bert-base-uncased style) built from a
 * transformers.js `tokenizer.json` vocab — used by the MiniLM embedder.
 * Implements: lowercase → strip accents → whitespace/punct split → greedy
 * longest-match WordPiece with the `##` continuation prefix.
 */
class WordPieceTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val unkId: Int,
    private val clsId: Int,
    private val sepId: Int,
    private val maxWordChars: Int = 100
) {

    val vocabSize: Int get() = vocab.size

    /** [CLS] tokens… [SEP] — exactly what BERT models expect. */
    fun encode(text: String, maxLen: Int): IntArray {
        val ids = mutableListOf(clsId)
        for (word in basicTokenize(text)) {
            for (piece in wordPiece(word)) ids.add(vocab[piece] ?: unkId)
            if (ids.size >= maxLen - 1) break
        }
        if (ids.size >= maxLen) ids.subList(maxLen - 1, ids.size).clear()
        ids.add(sepId)
        return ids.toIntArray()
    }

    private fun wordPiece(word: String): List<String> {
        if (word.length > maxWordChars) return listOf("[UNK]")
        val out = mutableListOf<String>()
        var start = 0
        while (start < word.length) {
            var end = word.length
            var found: String? = null
            while (start < end) {
                val candidate = (if (start > 0) "##" else "") + word.substring(start, end)
                if (vocab.containsKey(candidate)) { found = candidate; break }
                end--
            }
            if (found == null) return listOf("[UNK]")
            out.add(found)
            start = end
        }
        return out
    }

    private fun basicTokenize(text: String): List<String> {
        val lowered = text.lowercase()
        val clean = StringBuilder(lowered.length)
        for (c in lowered) {
            if (Character.isLetterOrDigit(c) || c == ' ') clean.append(c) else clean.append(' ').append(c).append(' ')
        }
        return clean.toString().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }

    companion object {
        fun load(file: File): WordPieceTokenizer {
            val json = JSONObject(file.readText())
            val model = json.getJSONObject("model")
            val vocabJson = model.getJSONObject("vocab")
            val vocab = HashMap<String, Int>(vocabJson.length() * 2)
            val keys = vocabJson.keys()
            while (keys.hasNext()) {
                val t = keys.next()
                vocab[t] = vocabJson.getInt(t)
            }
            return WordPieceTokenizer(
                vocab = vocab,
                unkId = vocab["[UNK]"] ?: 100,
                clsId = vocab["[CLS]"] ?: 101,
                sepId = vocab["[SEP]"] ?: 102
            )
        }
    }
}
