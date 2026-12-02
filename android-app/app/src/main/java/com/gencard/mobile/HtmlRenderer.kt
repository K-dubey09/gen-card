package com.gencard.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

/**
 * Renders an HTML document to a bitmap with an offscreen WebView — 100% local,
 * no server involved. Used by the background Create worker.
 */
object HtmlRenderer {

    /** Hard cap on the rendered bitmap height (~ a very long page). */
    const val MAX_HEIGHT_PX = 20000

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun render(context: Context, html: String, widthPx: Int): Bitmap =
        withContext(Dispatchers.Main) {
            // Allow capturing the full document (not just the viewport).
            WebView.enableSlowWholeDocumentDraw()

            val webView = WebView(context)
            val bitmap: Bitmap = try {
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

                suspendCancellableCoroutine { cont ->
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            // Small delay lets late images/webfonts finish painting.
                            view.postDelayed({
                                try {
                                    val w = widthPx.coerceAtLeast(320)
                                    val widthSpec = View.MeasureSpec.makeMeasureSpec(
                                        w, View.MeasureSpec.EXACTLY
                                    )
                                    val heightSpec = View.MeasureSpec.makeMeasureSpec(
                                        0, View.MeasureSpec.UNSPECIFIED
                                    )
                                    view.measure(widthSpec, heightSpec)
                                    val h = max(1, view.measuredHeight)
                                        .coerceAtMost(MAX_HEIGHT_PX)
                                    view.layout(0, 0, w, h)
                                    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    val canvas = Canvas(out)
                                    canvas.drawColor(Color.WHITE)
                                    view.draw(canvas)
                                    if (cont.isActive) cont.resume(out)
                                } catch (t: Throwable) {
                                    if (cont.isActive) cont.resumeWithException(t)
                                }
                            }, 400L)
                        }
                    }
                    webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                }
            } finally {
                try { webView.stopLoading() } catch (_: Throwable) {}
                try { webView.destroy() } catch (_: Throwable) {}
            }
            bitmap
        }
}
