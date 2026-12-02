package com.gencard.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

/** PDF utilities: embedded text extraction + page rasterisation (both local). */
object PdfTools {

    /**
     * Extract the digital text layer of every page (fast path; works when the
     * PDF contains real text). Empty/blank layer per page → caller falls back
     * to OCR for that page.
     */
    fun extractEmbeddedText(ctx: Context, uri: Uri): List<String> {
        val out = mutableListOf<String>()
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open $uri")
        input.use { stream ->
            PDDocument.load(stream).use { doc ->
                for (p in 1..doc.numberOfPages) {
                    val stripper = PDFTextStripper()
                    stripper.startPage = p
                    stripper.endPage = p
                    out.add(stripper.getText(doc).trim())
                }
            }
        }
        return out
    }

    /**
     * Rasterise pages one at a time and hand each bitmap to [onRendered].
     * Bitmaps are consumed page-by-page so huge PDFs never blow up RAM —
     * callers must recycle each bitmap when done.
     */
    suspend fun renderPages(
        ctx: Context,
        uri: Uri,
        targetWidthPx: Int = 1240,
        onRendered: suspend (index: Int, bitmap: Bitmap) -> Unit
    ) {
        val pfd: ParcelFileDescriptor = ctx.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open $uri")
        try {
            val renderer = PdfRenderer(pfd)
            try {
                for (i in 0 until renderer.pageCount) {
                    val page = renderer.openPage(i)
                    val bmp: Bitmap
                    try {
                        val w = targetWidthPx.coerceAtLeast(320)
                        val h = Math.max(1, Math.round(w * page.height.toFloat() / page.width.toFloat()))
                        bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        val m = Matrix()
                        val s = w.toFloat() / page.width.toFloat()
                        m.setScale(s, s)
                        // API ≤34 render() returns void; FOR_PRINT gives the best
                        // fidelity for OCR, falling back to FOR_DISPLAY for odd PDFs.
                        try {
                            page.render(
                                bmp, null as android.graphics.Rect?, m,
                                PdfRenderer.Page.RENDER_MODE_FOR_PRINT
                            )
                        } catch (_: Exception) {
                            Canvas(bmp).drawColor(Color.WHITE)
                            try {
                                page.render(
                                    bmp, null as android.graphics.Rect?, m,
                                    PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                                )
                            } catch (_: Exception) {}
                        }
                    } finally {
                        try { page.close() } catch (_: Exception) {}
                    }
                    onRendered(i, bmp)
                }
            } finally {
                try { renderer.close() } catch (_: Exception) {}
            }
        } finally {
            try { pfd.close() } catch (_: Exception) {}
        }
    }
}
