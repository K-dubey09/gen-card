package android.graphics.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.OutputStream

// Framework stubs (compile-check only, NOT shipped).
class PdfDocument {
    class PageInfo private constructor(val width: Int, val height: Int, val pageNumber: Int) {
        class Builder(private val w: Int, private val h: Int, private val n: Int) {
            fun create(): PageInfo = PageInfo(w, h, n)
        }
    }

    class Page(val canvas: Canvas, val info: PageInfo) {
        fun finish() {}
    }

    fun startPage(info: PageInfo): Page = Page(Canvas(), info)
    fun finishPage(page: Page) {}
    fun writeTo(stream: OutputStream) {}
    fun writeToStream(stream: OutputStream) {}
    fun close() {}
}

class PdfRenderer(fd: ParcelFileDescriptor) {
    val pageCount: Int get() = 1

    fun openPage(index: Int): Page = Page()

    fun close() {}

    class Page {
        val width: Int get() = 1240
        val height: Int get() = 1754

        fun render(
            destination: Bitmap,
            srcRect: Rect? = null,
            transform: Matrix? = null,
            renderMode: Int = RENDER_MODE_FOR_DISPLAY
        ) {
        }

        fun close() {}

        companion object {
            const val RENDER_MODE_FOR_DISPLAY = 1
            const val RENDER_MODE_FOR_PRINT = 2
        }
    }
}
