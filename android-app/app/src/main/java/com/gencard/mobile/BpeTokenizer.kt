package com.gencard.mobile

import org.json.JSONObject
import java.io.File

/**
 * Byte-level BPE tokenizer (GPT-2 / RoBERTa style, as used by TrOCR), loaded
 * from a transformers.js `tokenizer.json`. Implements only what TrOCR
 * handwriting OCR needs: encode a prompt-free text (never used for TrOCR —
 * we decode only) — and DECODE token ids back to text, plus helpers to start
 * / stop the decoder.
 *
 * Byte-level BPE mapping ("bytes_to_unicode") is the GPT-2 standard: printable
 * ASCII maps to itself, the rest to single unicode codepoints.
 */
class BpeTokenizer private constructor(
    private val idToToken: Array<String>,
    private val tokenToId: Map<String, Int>,
    private val mergeRanks: Map<String, Int>,
    val bosId: Int,
    val eosId: Int,
    val padId: Int,
    val unkId: Int
) {

    /** token string → sequence of byte-level symbols it expands to (pre-merge bytes). */
    private val byteEncoder: Map<Int, String> = byteEncoderMap()
    /** unicode symbol → original byte (inverse of byteEncoder). */
    private val charToByte: Map<Char, Byte> = buildMap {
        for ((b, u) in byteEncoder) put(u[0], b.toByte())
    }

    /** Decode ids → text. Special tokens (<s>, </s>, <pad>, <mask>) are dropped. */
    fun decode(ids: IntArray): String {
        val sb = StringBuilder()
        var pending = mutableListOf<Byte>()
        for (id in ids) {
            if (id !in idToToken.indices) continue
            val tok = idToToken[id]
            if (tok.startsWith("<") && tok.endsWith(">")) continue // <s> </s> <pad> <unk> <mask>
            for (ch in tok) {
                val b = charToByte[ch]
                if (b == null) {
                    // literal char that was not byte-encoded
                    if (pending.isNotEmpty()) { appendBytes(sb, pending); pending = mutableListOf() }
                    sb.append(ch)
                } else {
                    pending.add(b)
                    if (pending.size >= 4) { appendBytes(sb, pending); pending = mutableListOf() }
                }
            }
        }
        if (pending.isNotEmpty()) appendBytes(sb, pending)
        return sb.toString().replace("Ġ", " ").trim()
    }

    private fun appendBytes(sb: StringBuilder, bytes: MutableList<Byte>) {
        val arr = ByteArray(bytes.size)
        bytes.forEachIndexed { i, b -> arr[i] = b }
        sb.append(String(arr, Charsets.UTF_8))
    }

    /** Encode raw text (needed only for tests / prompt checks; TrOCR decodes). */
    fun encode(text: String): IntArray {
        val wordSymbols = byteEncode(text).split(" ")
        val out = mutableListOf(bosId)
        for (w in wordSymbols) {
            if (w.isBlank()) continue
            out.addAll(bpe(w).mapNotNull { tokenToId[it] })
        }
        out.add(eosId)
        return out.toIntArray()
    }

    private fun byteEncode(text: String): String {
        val sb = StringBuilder()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            sb.append(byteEncoder[b.toInt() and 0xFF])
        }
        return sb.toString()
    }

    /** Classic GPT-2 BPE: iteratively merge the lowest-ranked adjacent pair. */
    private fun bpe(word: String): List<String> {
        var parts = word.map { it.toString() }.toMutableList()
        while (parts.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestIdx = -1
            for (i in 0 until parts.size - 1) {
                val r = mergeRanks[parts[i] + parts[i + 1]]
                if (r != null && r < bestRank) { bestRank = r; bestIdx = i }
            }
            if (bestIdx < 0) break
            parts[bestIdx] = parts[bestIdx] + parts[bestIdx + 1]
            parts.removeAt(bestIdx + 1)
        }
        return parts
    }

    companion object {
        fun load(file: File): BpeTokenizer {
            val json = JSONObject(file.readText())
            val model = json.getJSONObject("model")
            val vocabJson = model.getJSONObject("vocab")
            val tokenToId = HashMap<String, Int>(vocabJson.length() * 2)
            var maxId = 0
            val keys = vocabJson.keys()
            while (keys.hasNext()) {
                val t = keys.next()
                val id = vocabJson.getInt(t)
                tokenToId[t] = id
                if (id > maxId) maxId = id
            }
            val idToToken = arrayOfNulls<String>(maxId + 1)
            for ((t, id) in tokenToId) idToToken[id] = t
            val merges = model.getJSONArray("merges")
            val ranks = HashMap<String, Int>(merges.length() * 2)
            for (i in 0 until merges.length()) {
                val m = merges.getString(i)
                ranks[m] = i
            }
            var bos = tokenToId["<s>"] ?: 0
            var eos = tokenToId["</s>"] ?: 2
            var pad = tokenToId["<pad>"] ?: 1
            val unk = tokenToId["<unk>"] ?: 3
            // added_tokens in tokenizer.json is an ARRAY of {"id", "content"}
            val added = json.optJSONArray("added_tokens")
            if (added != null) {
                for (i in 0 until added.length()) {
                    val o = added.optJSONObject(i) ?: continue
                    val content = o.optString("content", "")
                    val id = o.optInt("id", -1)
                    if (content.isNotEmpty() && id >= 0) tokenToId[content] = id
                }
            }
            // re-resolve specials after merging added tokens
            bos = tokenToId["<s>"] ?: bos
            eos = tokenToId["</s>"] ?: eos
            pad = tokenToId["<pad>"] ?: pad
            return BpeTokenizer(
                idToToken = idToToken.requireNoNulls(),
                tokenToId = tokenToId,
                mergeRanks = ranks,
                bosId = bos, eosId = eos, padId = pad, unkId = unk
            )
        }

        /** GPT-2 bytes→unicode table (printable kept, rest shifted by 256). */
        private fun byteEncoderMap(): Map<Int, String> {
            val cs = mutableListOf<Char>()
            val bs = mutableListOf<Int>()
            fun range(a: Int, b: Int) { for (i in a..b) { bs.add(i); cs.add(i.toChar()) } }
            range('!'.code, '~'.code)
            range('¡'.code, '¬'.code)
            range('®'.code, 'ÿ'.code)
            var n = 0
            for (b in 0 until 256) {
                if (b in bs) continue
                bs.add(b); cs.add((256 + n).toChar()); n++
            }
            val m = HashMap<Int, String>(bs.size)
            for (i in bs.indices) m[bs[i]] = cs[i].toString()
            return m
        }
    }
}
