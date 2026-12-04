package android.webkit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.View

// Framework stubs (compile-check only, NOT shipped).
class WebSettings {
    var javaScriptEnabled: Boolean = false
    var loadsImagesAutomatically: Boolean = false
    var useWideViewPort: Boolean = false
    var defaultTextEncodingName: String = "utf-8"
    var blockNetworkImage: Boolean = false
    var blockNetworkLoads: Boolean = false
    var cacheMode: Int = 0
    var domStorageEnabled: Boolean = false
    var allowFileAccess: Boolean = false

    companion object {
        const val LOAD_NO_CACHE = 2
        const val LOAD_DEFAULT = -1
    }
}

open class WebViewClient {
    open fun onPageFinished(view: WebView, url: String) {}
    open fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {}
    open fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {}
    open fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {}
    open fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
}

class WebResourceRequest {
    val url: android.net.Uri = android.net.Uri.parse("about:blank")
    val isForMainFrame: Boolean = true
    val method: String = "GET"
}

class WebResourceError {
    val errorCode: Int = -1
    val description: CharSequence = "stub error"
}

class WebResourceResponse {
    val statusCode: Int = 200
}

@SuppressLint("SetJavaScriptEnabled")
open class WebView(context: Context) : View(context) {
    val settings: WebSettings = WebSettings()
    var webViewClient: WebViewClient? = null
        set(value) { field = value }

    fun setInitialScale(scale: Int) {}
    fun loadDataWithBaseURL(baseUrl: String?, data: String, mimeType: String, encoding: String, historyUrl: String?) {}
    fun stopLoading() {}
    fun destroy() {}
    fun goBack() {}
    fun canGoBack(): Boolean = false
    fun evaluateJavascript(script: String, callback: ((String?) -> Unit)? = null) {}

    companion object {
        fun enableSlowWholeDocumentDraw() {}
    }
}
