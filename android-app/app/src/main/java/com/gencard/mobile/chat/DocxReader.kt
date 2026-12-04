package com.gencard.mobile.chat

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * DOCX reader — the chat's .docx ingestion path, 100% local.
 *
 * A .docx is a ZIP of XML parts. This reader:
 *   1. word/document.xml  → ordered text: <w:p> paragraphs (runs <w:t>,
 *      tabs <w:tab> → space, line breaks <w:br> → newline) and <w:tbl>
 *      tables (cells joined with " | ", rows one per line);
 *   2. word/media/ parts  → embedded images as raw bytes (jpg/png/gif/bmp),
 *      which the caller OCRs and saves alongside the parsed text.
 *
 * Implemented with java.util.zip + javax.xml.parsers (both present on
 * Android AND on the JVM) so the exact same code is unit-tested on CI.
 * Matching is on LOCAL element names — namespace prefixes cannot break it.
 */
object DocxReader {

    data class DocxContent(
        val paragraphs: List<String>,
        val media: List<MediaFile>
    )

    data class MediaFile(val name: String, val bytes: ByteArray)

    private val MEDIA_PREFIXES = setOf("word/media/", "ppt/media/", "xl/media/")

    fun read(stream: InputStream): DocxContent {
        var docXml: ByteArray? = null
        val media = ArrayList<MediaFile>()
        ZipInputStream(stream.buffered()).use { zip ->
            var e: ZipEntry? = zip.nextEntry
            while (e != null) {
                val path = e.name
                when {
                    path == "word/document.xml" -> docXml = zip.readBytes()
                    MEDIA_PREFIXES.any { path.startsWith(it) } && !e.isDirectory -> {
                        // skip EMF/WMF vector metafiles — no Android decoder for them
                        val lower = path.lowercase()
                        if (lower.endsWith(".png") || lower.endsWith(".jpg") ||
                            lower.endsWith(".jpeg") || lower.endsWith(".gif") || lower.endsWith(".bmp")
                        ) {
                            media.add(MediaFile(path.substringAfterLast('/'), zip.readBytes()))
                        }
                    }
                }
                zip.closeEntry()
                e = zip.nextEntry
            }
        }
        val xml = docXml ?: throw IllegalStateException(
            "This .docx has no word/document.xml — is it really a Word file?"
        )
        return DocxContent(paragraphs(xml), media)
    }

    /** Paragraph + table text in document order. */
    fun paragraphs(documentXml: ByteArray): List<String> {
        val dbf = DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val db = dbf.newDocumentBuilder()
        val doc = db.parse(documentXml.inputStream())
        val body = doc.documentElement ?: return emptyList()
        val out = ArrayList<String>()

        fun walk(node: Node) {
            if (node !is Element) { // recurse into unknown containers
                var c = node.firstChild
                while (c != null) { walk(c); c = c.nextSibling }
                return
            }
            when (node.localName) {
                "p" -> {
                    val t = paragraphText(node)
                    if (t.isNotBlank()) out.add(t)
                }
                "tbl" -> {
                    val rows = ArrayList<String>()
                    var r = node.firstChild
                    while (r != null) {
                        if (r is Element && r.localName == "tr") {
                            val cells = ArrayList<String>()
                            var c = r.firstChild
                            while (c != null) {
                                if (c is Element && c.localName == "tc") {
                                    val cellText = StringBuilder()
                                    var pc = c.firstChild
                                    while (pc != null) {
                                        if (pc is Element && pc.localName == "p") {
                                            val t = paragraphText(pc)
                                            if (t.isNotBlank()) {
                                                if (cellText.isNotEmpty()) cellText.append('\n')
                                                cellText.append(t)
                                            }
                                        }
                                        pc = pc.nextSibling
                                    }
                                    cells.add(cellText.toString())
                                }
                                c = c.nextSibling
                            }
                            rows.add(cells.joinToString(" | "))
                        }
                        r = r.nextSibling
                    }
                    if (rows.isNotEmpty()) out.add(rows.joinToString("\n"))
                }
                else -> {
                    var c = node.firstChild
                    while (c != null) { walk(c); c = c.nextSibling }
                }
            }
        }

        var child = body.firstChild
        while (child != null) { walk(child); child = child.nextSibling }
        return out
    }

    /** Text of one <w:p>: runs, tabs → space, breaks → newline. */
    private fun paragraphText(p: Element): String {
        val sb = StringBuilder()
        fun rec(node: Node) {
            if (node is Element) {
                when (node.localName) {
                    "t" -> sb.append(node.textContent)
                    "tab" -> sb.append(' ')
                    "br" -> sb.append('\n')
                    "instrText" -> { /* field code — skip */ }
                    else -> {
                        var c = node.firstChild
                        while (c != null) { rec(c); c = c.nextSibling }
                    }
                }
            }
        }
        var c2 = p.firstChild
        while (c2 != null) { rec(c2); c2 = c2.nextSibling }
        return sb.toString().replace(Regex("[ \\t]+"), " ").trim()
    }
}
