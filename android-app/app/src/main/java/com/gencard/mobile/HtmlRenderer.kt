package com.gencard.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * Renders an HTML document to a bitmap with an offscreen WebView — 100% local,
 * no server involved. Used by the background Create/Cards workers.
 *
 * Reliability rules (the renderer used to HANG FOREVER here — a document
 * whose load never completes kept the job running indefinitely and, with
 * WorkManager's unique-name policy, made every later job look "queued"):
 *
 *  1. HARD DEADLINE — waiting for [WebViewClient.onPageFinished] is capped
 *     at [LOAD_TIMEOUT_MS]. Past the deadline the WebView is captured AS-IS:
 *     a page that painted 95% of its content still produces a usable image.
 *  2. FAIL FAST — a main-frame load error is recorded; if the capture then
 *     turns out blank we raise it instead of returning a white rectangle.
 *  3. NO SILENT BLANKS — a capture is rejected as "blank" only when combined
 *     with a timeout or a main-frame error, so legitimately white pages are
 *     still rendered fine.
 */
object HtmlRenderer {

    /** Hard cap on the rendered bitmap height (~ a very long page). */
    const val MAX_HEIGHT_PX = 20000

    /** A page that has not finished loading in 20 s is captured as-is. */
    const val LOAD_TIMEOUT_MS = 20_000L

    /** Extra paint window after onPageFinished (late images / web fonts). */
    private const val SETTLE_MS = 400L

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun render(context: Context, html: String, widthPx: Int): Bitmap =
        withContext(Dispatchers.Main) {
            // Allow capturing the full document (not just the viewport).
            WebView.enableSlowWholeDocumentDraw()

            val webView = WebView(context)
            try {
                webView.settings.apply {
                    javaScriptEnabled = true
                    loadsImagesAutomatically = true
                    useWideViewPort = false
                    defaultTextEncodingName = "utf-8"
                    blockNetworkImage = false
                    cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                }
                webView.setBackgroundColor(Color.WHITE)
                webView.visibility = View.INVISIBLE
                // 100% zoom → CSS pixels map 1:1 to device pixels: the HTML
                // author knows exactly how wide their canvas is. (Note: this is
                // a WebView method, not a WebSettings one.)
                webView.setInitialScale(100)

                var finished = false
                var mainFrameError: String? = null
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        finished = true
                    }

                    // minSdk is 26, so the WebResourceRequest overload always exists.
                    override fun onReceivedError(
                        view: WebView, request: WebResourceRequest, error: WebResourceError
                    ) {
                        if (request.isForMainFrame) {
                            mainFrameError = error?.description?.toString() ?: "unknown load error"
                        }
                    }
                }

                webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)

                // Cooperative, cancellable wait: poll the finish latch with a
                // deadline instead of suspending without a timeout (the old
                // suspendCancellableCoroutine waited FOREVER when the page
                // never fired onPageFinished — e.g. offline external resources
                // or a script that keeps navigating).
                val deadline = System.currentTimeMillis() + LOAD_TIMEOUT_MS
                while (!finished && System.currentTimeMillis() < deadline) {
                    delay(100)
                }
                if (finished) delay(SETTLE_MS) // let late images/fonts finish painting

                val bmp = capture(webView, widthPx)
                when {
                    finished && mainFrameError != null && looksBlank(bmp) ->
                        throw IllegalStateException("Render failed: $mainFrameError")
                    !finished && looksBlank(bmp) -> throw IllegalStateException(
                        "Render timed out after ${LOAD_TIMEOUT_MS / 1000}s and nothing was painted — " +
                            "the HTML keeps loading (external images/fonts offline?). " +
                            "Make the document self-contained (inline CSS/images) and retry."
                    )
                    else -> bmp
                }
            } finally {
                try { webView.stopLoading() } catch (_: Throwable) {}
                try { webView.destroy() } catch (_: Throwable) {}
            }
        }

    /** Measure → layout → draw the current WebView content into a bitmap. */
    private fun capture(view: WebView, widthPx: Int): Bitmap {
        val w = widthPx.coerceAtLeast(320)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        val h = max(1, view.measuredHeight).coerceAtMost(MAX_HEIGHT_PX)
        view.layout(0, 0, w, h)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        view.draw(canvas)
        return out
    }

    /**
     * True when a 5×5 pixel sample grid is uniformly white — i.e. the WebView
     * painted nothing. Only trusted together with a timeout or a main-frame
     * error, so an intentionally white page still renders as a white PNG.
     */
    private fun looksBlank(bmp: Bitmap): Boolean {
        if (bmp.width <= 0 || bmp.height <= 0) return true
        val step = 5
        for (gx in 0 until step) {
            for (gy in 0 until step) {
                val x = ((gx + 0.5) * bmp.width / step).toInt().coerceIn(0, bmp.width - 1)
                val y = ((gy + 0.5) * bmp.height / step).toInt().coerceIn(0, bmp.height - 1)
                if (bmp.getPixel(x, y) != Color.WHITE) return false
            }
        }
        return true
    }
}
