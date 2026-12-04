package com.gencard.mobile

/**
 * One recognized text unit WITH its visual evidence — the atom of the
 * Document Knowledge Representation's visual layer.
 *
 * Coordinates are page-space floats (or null when the source has no layout,
 * e.g. a PDF's digital text layer). Confidence is 0..1 (-1 = unknown).
 * [engine] records WHERE the text came from: ppocr | trocr | tess |
 * text-layer | text-file — so every downstream interpretation can be traced
 * back to its source layer and corrected independently.
 */
data class OcrBlock(
    val page: Int,
    val text: String,
    val xmin: Float?,
    val ymin: Float?,
    val xmax: Float?,
    val ymax: Float?,
    val confidence: Float,
    val engine: String
) {
    val hasBbox: Boolean get() = xmin != null && ymin != null && xmax != null && ymax != null
}

/**
 * Rebuilds plain reading-order text from structured blocks, using the same
 * row/space/newline rule the string OCR path has always used: blocks that
 * sit on the same visual row join with a space, new rows join with a
 * newline. Blocks without a bbox (text layer) join line-by-line.
 */
fun joinBlocksAsText(blocks: List<OcrBlock>): String {
    if (blocks.isEmpty()) return ""
    val sb = StringBuilder()
    var prev: OcrBlock? = null
    for (b in blocks) {
        if (sb.isNotEmpty() && b.text.isNotBlank()) {
            // Snapshot into a stable local val: a mutable var captured by the
            // row-test branch can't be smart-cast by the compiler (K1.9) and
            // fails CI with "captured by a changing closure".
            val p = prev
            val sameRow: Boolean = if (p != null && p.hasBbox && b.hasBbox) {
                val gap = b.ymin!! - p.ymin!!
                val minH = minOf(p.ymax!! - p.ymin!!, b.ymax!! - b.ymin!!)
                -gap < minH * 0.6f && gap < minH * 0.9f
            } else {
                false
            }
            sb.append(if (sameRow) ' ' else '\n')
        }
        sb.append(b.text)
        prev = b
    }
    return sb.toString().trim()
}
