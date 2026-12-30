package com.nativerender.engine.renderer

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.nativerender.engine.gpu.GpuInspector
import com.nativerender.engine.model.GpuInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class WebViewRenderHost(
    context: Context,
    private val onConsoleLog: (String) -> Unit = {}
) {
    val webView: WebView = WebView(context)
    private var pendingFrameDeferred: CompletableDeferred<ByteArray>? = null
    private var pendingFrameIndex: Int = -1

    init {
        configureWebView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
        }

        webView.addJavascriptInterface(JsBridge(), "AndroidRendererBridge")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                onConsoleLog("[${msg.messageLevel()}] ${msg.message()}")
                return true
            }
        }
    }

    suspend fun loadProject(entryUrl: String, timeoutMs: Long = 30_000L): Boolean {
        val loaded = CompletableDeferred<Boolean>()

        withContext(Dispatchers.Main) {
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!loaded.isCompleted) loaded.complete(true)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true && !loaded.isCompleted) {
                        onConsoleLog("WebView error: ${error?.description}")
                        loaded.complete(false)
                    }
                }
            }
            webView.loadUrl(entryUrl)
        }

        val pageOk = withTimeout(timeoutMs) { loaded.await() }
        if (!pageOk) return false

        // Tunggu hingga Three.js & window.renderFrame(f) selesai diinisialisasi.
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val ready = evaluateJs("Boolean(window.__NATIVE_ENGINE__ && window.__NATIVE_ENGINE__.isProjectReady())")
            if (ready.trim() == "true") return true
            delay(250)
        }
        return false
    }

    suspend fun detectGpu(): GpuInfo {
        val raw = evaluateJs(
            "window.__NATIVE_ENGINE__ ? window.__NATIVE_ENGINE__.getGpuInfo() : '{}'"
        )
        return GpuInspector.parseFromJs(raw)
    }

    suspend fun captureFrameJpeg(
        frameIndex: Int,
        width: Int,
        height: Int,
        jpegQuality: Int,
        timeoutMs: Long = 20_000L
    ): ByteArray {
        val deferred = CompletableDeferred<ByteArray>()
        pendingFrameIndex = frameIndex
        pendingFrameDeferred = deferred
        val qFloat = (jpegQuality.coerceIn(30, 100)) / 100f

        withContext(Dispatchers.Main) {
            webView.evaluateJavascript(
                "window.__NATIVE_ENGINE__.renderSingleFrame($frameIndex, $width, $height, $qFloat);",
                null
            )
        }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } finally {
            pendingFrameDeferred = null
            pendingFrameIndex = -1
        }
    }

    private suspend fun evaluateJs(script: String): String = withContext(Dispatchers.Main) {
        val result = CompletableDeferred<String>()
        webView.evaluateJavascript(script) { value ->
            result.complete(value ?: "null")
        }
        result.await()
    }

    fun destroy() {
        webView.stopLoading()
        webView.destroy()
    }

    inner class JsBridge {
        @JavascriptInterface
        fun onFrameCaptured(frameIndex: Int, base64Jpeg: String, errorMsg: String) {
            val deferred = pendingFrameDeferred ?: return
            if (frameIndex != pendingFrameIndex || deferred.isCompleted) return

            if (errorMsg.isNotBlank()) {
                deferred.completeExceptionally(IllegalStateException("Frame $frameIndex gagal: $errorMsg"))
                return
            }

            try {
                val bytes = Base64.decode(base64Jpeg, Base64.DEFAULT)
                deferred.complete(bytes)
            } catch (e: Exception) {
                deferred.completeExceptionally(e)
            }
        }
    }
}
