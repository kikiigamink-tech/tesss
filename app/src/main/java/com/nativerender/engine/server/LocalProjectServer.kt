package com.nativerender.engine.server

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Server HTTP lokal berbasis loopback (127.0.0.1) untuk menggantikan HTTP server Node.js
 * dari tools/render.mjs agar ES Modules Three.js, fetch('film.json'), font TTF, texture JPG/PNG,
 * dan audio M4A dapat dimuat tanpa error CORS dari protokol file://.
 */
class LocalProjectServer(private val rootDir: File) {

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()

    var port: Int = -1
        private set

    fun start(): Int {
        if (running.get() && port > 0) return port
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        running.set(true)

        executor.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return port
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = -1
    }

    fun urlFor(relativePath: String): String {
        val clean = relativePath.trimStart('/')
        return "http://127.0.0.1:$port/$clean"
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val method = parts[0].uppercase()
                val rawTarget = parts[1].substringBefore('?')
                val decodedPath = URLDecoder.decode(rawTarget, "UTF-8").trimStart('/')

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val out = client.getOutputStream()
                if (method == "OPTIONS") {
                    writeHeaders(out, 204, "No Content", "text/plain", 0)
                    return
                }

                if (decodedPath == "__engine/bridge.js") {
                    val bytes = ENGINE_BRIDGE_JS.toByteArray(StandardCharsets.UTF_8)
                    writeHeaders(out, 200, "OK", "application/javascript; charset=utf-8", bytes.size.toLong())
                    out.write(bytes)
                    out.flush()
                    return
                }

                val targetFile = resolveSafeFile(decodedPath)
                if (targetFile == null || !targetFile.exists() || !targetFile.isFile) {
                    val msg = "404 Not Found: $decodedPath".toByteArray(StandardCharsets.UTF_8)
                    writeHeaders(out, 404, "Not Found", "text/plain; charset=utf-8", msg.size.toLong())
                    out.write(msg)
                    out.flush()
                    return
                }

                val mime = mimeTypeFor(targetFile.name)
                // Suntikkan skrip bridge ke file HTML entry point secara dinamis tanpa mengubah file asli.
                if (mime.startsWith("text/html")) {
                    val html = targetFile.readText(StandardCharsets.UTF_8)
                    val patched = injectBridgeScript(html)
                    val bytes = patched.toByteArray(StandardCharsets.UTF_8)
                    writeHeaders(out, 200, "OK", mime, bytes.size.toLong())
                    if (method != "HEAD") out.write(bytes)
                    out.flush()
                    return
                }

                val totalLen = targetFile.length()
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    serveRange(out, targetFile, mime, totalLen, rangeHeader, method == "HEAD")
                } else {
                    writeHeaders(out, 200, "OK", mime, totalLen, acceptRanges = true)
                    if (method != "HEAD") {
                        BufferedInputStream(FileInputStream(targetFile)).use { it.copyTo(out) }
                    }
                    out.flush()
                }
            } catch (_: Exception) {
                // Abaikan disconnect klien normal (mis. WebView membatalkan prefetch).
            }
        }
    }

    private fun serveRange(
        out: OutputStream,
        file: File,
        mime: String,
        totalLen: Long,
        rangeHeader: String,
        headOnly: Boolean
    ) {
        val spec = rangeHeader.removePrefix("bytes=").substringBefore(',')
        val start = spec.substringBefore('-').toLongOrNull() ?: 0L
        val end = spec.substringAfter('-').toLongOrNull()?.coerceAtMost(totalLen - 1) ?: (totalLen - 1)
        val contentLen = (end - start + 1).coerceAtLeast(0L)

        val headers = buildString {
            append("HTTP/1.1 206 Partial Content\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: $contentLen\r\n")
            append("Content-Range: bytes $start-$end/$totalLen\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        if (!headOnly && contentLen > 0) {
            FileInputStream(file).use { fis ->
                fis.skip(start)
                val buf = ByteArray(16 * 1024)
                var remaining = contentLen
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val r = fis.read(buf, 0, toRead)
                    if (r == -1) break
                    out.write(buf, 0, r)
                    remaining -= r
                }
            }
        }
        out.flush()
    }

    private fun resolveSafeFile(relativePath: String): File? {
        val clean = if (relativePath.isEmpty()) "web/render.html" else relativePath
        val file = File(rootDir, clean)
        val rootCanonical = rootDir.canonicalPath + File.separator
        val fileCanonical = file.canonicalPath
        return if (fileCanonical.startsWith(rootCanonical) || fileCanonical == rootDir.canonicalPath) {
            file
        } else {
            null
        }
    }

    private fun injectBridgeScript(html: String): String {
        val tag = """<script src="/__engine/bridge.js"></script>"""
        return when {
            html.contains("</head>", ignoreCase = true) ->
                html.replaceFirst(Regex("</head>", RegexOption.IGNORE_CASE), "$tag\n</head>")
            html.contains("<body", ignoreCase = true) ->
                html.replaceFirst(Regex("<body", RegexOption.IGNORE_CASE), "$tag\n<body")
            else -> "$tag\n$html"
        }
    }

    private fun writeHeaders(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        contentLength: Long,
        acceptRanges: Boolean = false
    ) {
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $contentLength\r\n")
            if (acceptRanges) append("Accept-Ranges: bytes\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: *\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
    }

    private fun mimeTypeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html; charset=utf-8"
        "js", "mjs" -> "application/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "wasm" -> "application/wasm"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "mp4" -> "video/mp4"
        "txt", "md" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    companion object {
        private val ENGINE_BRIDGE_JS = """
(function () {
  if (window.__NATIVE_RENDER_BRIDGE_READY__) return;
  window.__NATIVE_RENDER_BRIDGE_READY__ = true;

  function findRenderCanvas() {
    return document.querySelector('canvas#renderCanvas')
      || document.querySelector('canvas#c')
      || document.querySelector('canvas');
  }

  function collectWebGLInfo() {
    const out = {
      webgl2Supported: false,
      vendor: 'Unknown',
      renderer: 'Unknown',
      maxTextureSize: 0,
      maxRenderbufferSize: 0,
      rawDetails: ''
    };
    try {
      const c = document.createElement('canvas');
      const gl = c.getContext('webgl2', { antialias: false, preserveDrawingBuffer: true });
      if (gl) {
        out.webgl2Supported = true;
        const dbg = gl.getExtension('WEBGL_debug_renderer_info');
        if (dbg) {
          out.vendor = String(gl.getParameter(dbg.UNMASKED_VENDOR_WEBGL) || 'Unknown');
          out.renderer = String(gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) || 'Unknown');
        } else {
          out.vendor = String(gl.getParameter(gl.VENDOR) || 'Unknown');
          out.renderer = String(gl.getParameter(gl.RENDERER) || 'Unknown');
        }
        out.maxTextureSize = Number(gl.getParameter(gl.MAX_TEXTURE_SIZE) || 0);
        out.maxRenderbufferSize = Number(gl.getParameter(gl.MAX_RENDERBUFFER_SIZE) || 0);
        out.rawDetails = String(gl.getParameter(gl.VERSION) || '') + ' | ' + String(gl.getParameter(gl.SHADING_LANGUAGE_VERSION) || '');
      }
    } catch (e) {
      out.rawDetails = 'Error: ' + (e && e.message ? e.message : String(e));
    }
    return out;
  }

  function compositeCanvasToJpeg(targetW, targetH, quality) {
    const src = findRenderCanvas();
    if (!src) throw new Error('Canvas WebGL tidak ditemukan di DOM.');

    // Jika proyek memiliki canvas utama WebGL + overlay 2D terpisah, gabungkan keduanya.
    const canvases = Array.from(document.querySelectorAll('canvas'));
    const outCanvas = window.__ENGINE_EXPORT_CANVAS__ || (window.__ENGINE_EXPORT_CANVAS__ = document.createElement('canvas'));
    if (outCanvas.width !== targetW || outCanvas.height !== targetH) {
      outCanvas.width = targetW;
      outCanvas.height = targetH;
    }
    const ctx = outCanvas.getContext('2d', { alpha: false });
    ctx.clearRect(0, 0, targetW, targetH);
    ctx.fillStyle = '#000000';
    ctx.fillRect(0, 0, targetW, targetH);

    if (canvases.length === 1) {
      ctx.drawImage(src, 0, 0, targetW, targetH);
    } else {
      for (const c of canvases) {
        if (c === outCanvas) continue;
        if (c.width > 0 && c.height > 0 && getComputedStyle(c).display !== 'none' && getComputedStyle(c).visibility !== 'hidden') {
          ctx.drawImage(c, 0, 0, targetW, targetH);
        }
      }
    }
    return outCanvas.toDataURL('image/jpeg', quality);
  }

  window.__NATIVE_ENGINE__ = {
    getGpuInfo: function () {
      return JSON.stringify(collectWebGLInfo());
    },
    hasRenderFrame: function () {
      return typeof window.renderFrame === 'function';
    },
    isProjectReady: function () {
      if (window.__READY__ === true || window.ready === true) return true;
      return typeof window.renderFrame === 'function' && !!findRenderCanvas();
    },
    renderSingleFrame: async function (frameIndex, targetW, targetH, jpegQuality) {
      try {
        if (typeof window.renderFrame !== 'function') {
          throw new Error('Fungsi window.renderFrame(f) belum tersedia di proyek.');
        }
        const maybePromise = window.renderFrame(frameIndex);
        if (maybePromise && typeof maybePromise.then === 'function') {
          await maybePromise;
        }
        const src = findRenderCanvas();
        if (src) {
          const gl = src.getContext('webgl2') || src.getContext('webgl');
          if (gl && typeof gl.finish === 'function') gl.finish();
        }
        const dataUrl = compositeCanvasToJpeg(targetW, targetH, jpegQuality);
        const commaIdx = dataUrl.indexOf(',');
        const base64 = commaIdx >= 0 ? dataUrl.substring(commaIdx + 1) : dataUrl;
        if (window.AndroidRendererBridge && typeof window.AndroidRendererBridge.onFrameCaptured === 'function') {
          window.AndroidRendererBridge.onFrameCaptured(frameIndex, base64, '');
        }
      } catch (err) {
        const msg = err && err.message ? err.message : String(err);
        if (window.AndroidRendererBridge && typeof window.AndroidRendererBridge.onFrameCaptured === 'function') {
          window.AndroidRendererBridge.onFrameCaptured(frameIndex, '', msg);
        }
      }
    }
  };
})();
"""
    }
}
