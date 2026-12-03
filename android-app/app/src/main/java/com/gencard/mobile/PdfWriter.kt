package com.gencard.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.min

/** Bitmap(s) → PDF, fully local via android.graphics.pdf.PdfDocument. */
object PdfWriter {

    /**
     * A4 pages (595×842 pt). Tall bitmaps (e.g. long HTML pages) are sliced
     * into as many pages as needed; normal bitmaps fit on one page.
     */
    fun bitmapsToPdfA4(bitmaps: List<Bitmap>, out: File, marginPt: Float = 24f) {
        val doc = PdfDocument()
        try {
            val pageW = 595
            val pageH = 842
            val contentW = pageW - marginPt * 2
            val contentH = pageH - marginPt * 2
            var pageNo = 0
            for (bmp in bitmaps) {
                val scale = contentW / bmp.width.toFloat()
                val fullH = bmp.height * scale
                val chunks = maxOf(1, ceil(fullH / contentH).toInt())
                val chunkHpx = ceil(bmp.height / chunks.toFloat()).toInt().coerceAtLeast(1)
                for (i in 0 until chunks) {
                    pageNo++
                    val info = PdfDocument.PageInfo.Builder(pageW, pageH, pageNo).create()
                    val page = doc.startPage(info)
                    try {
                        val c = page.canvas
                        c.drawColor(Color.WHITE)
                        val top = i * chunkHpx
                        val s = contentW / bmp.width.toFloat()
                        val m = Matrix()
                        m.postScale(s, s)
                        m.postTranslate(marginPt, marginPt - top * s)
                        c.drawBitmap(bmp, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                    } finally {
                        doc.finishPage(page)
                    }
                }
            }
            write(doc, out)
        } finally {
            try { doc.close() } catch (_: Exception) {}
        }
    }

    /**
     * One page sized exactly to each bitmap (great for cards).
     * [dpi] = pixels per inch of the source bitmaps (144 → 1080 px card = 540 pt ≈ 7.5 in wide).
     */
    fun bitmapsToPdfExact(bitmaps: List<Bitmap>, out: File, dpi: Float = 144f) {
        val doc = PdfDocument()
        try {
            bitmaps.forEachIndexed { i, bmp ->
                val w = (bmp.width * 72f / dpi).toInt().coerceAtLeast(1)
                val h = (bmp.height * 72f / dpi).toInt().coerceAtLeast(1)
                val info = PdfDocument.PageInfo.Builder(w, h, i + 1).create()
                val page = doc.startPage(info)
                try {
                    val c = page.canvas
                    c.drawColor(Color.WHITE)
                    val m = Matrix()
                    m.postScale(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                    c.drawBitmap(bmp, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                } finally {
                    doc.finishPage(page)
                }
            }
            write(doc, out)
        } finally {
            try { doc.close() } catch (_: Exception) {}
        }
    }

    private fun write(doc: PdfDocument, out: File) {
        FileOutputStream(out).use { fos -> doc.writeTo(fos) }
    }
}
