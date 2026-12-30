package com.nativerender.engine.viewmodel

import android.app.ActivityManager
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nativerender.engine.model.GpuInfo
import com.nativerender.engine.model.MemorySnapshot
import com.nativerender.engine.model.ProjectManifest
import com.nativerender.engine.model.RenderCheckpoint
import com.nativerender.engine.model.RenderConfig
import com.nativerender.engine.model.RenderProgress
import com.nativerender.engine.model.WorkflowStep
import com.nativerender.engine.renderer.RenderManager
import com.nativerender.engine.renderer.WebViewRenderHost
import com.nativerender.engine.server.LocalProjectServer
import com.nativerender.engine.service.RenderForegroundService
import com.nativerender.engine.zip.ZipProjectImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class RenderViewModel(application: Application) : AndroidViewModel(application) {

    private val importer = ZipProjectImporter(application)
    val renderManager = RenderManager(application)

    private val _step = MutableStateFlow(WorkflowStep.IMPORT)
    val step: StateFlow<WorkflowStep> = _step.asStateFlow()

    private val _manifest = MutableStateFlow<ProjectManifest?>(null)
    val manifest: StateFlow<ProjectManifest?> = _manifest.asStateFlow()

    private val _config = MutableStateFlow(RenderConfig())
    val config: StateFlow<RenderConfig> = _config.asStateFlow()

    private val _gpuInfo = MutableStateFlow(GpuInfo())
    val gpuInfo: StateFlow<GpuInfo> = _gpuInfo.asStateFlow()

    private val _memory = MutableStateFlow(MemorySnapshot())
    val memory: StateFlow<MemorySnapshot> = _memory.asStateFlow()

    private val _checkpoint = MutableStateFlow<RenderCheckpoint?>(null)
    val checkpoint: StateFlow<RenderCheckpoint?> = _checkpoint.asStateFlow()

    private val _statusLog = MutableStateFlow<List<String>>(emptyList())
    val statusLog: StateFlow<List<String>> = _statusLog.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _runtimeReady = MutableStateFlow(false)
    val runtimeReady: StateFlow<Boolean> = _runtimeReady.asStateFlow()

    private val _exportedUri = MutableStateFlow<String?>(null)
    val exportedUri: StateFlow<String?> = _exportedUri.asStateFlow()

    val progress: StateFlow<RenderProgress> = renderManager.progress

    private var server: LocalProjectServer? = null
    private var renderHost: WebViewRenderHost? = null

    init {
        startMemoryPolling()
    }

    fun attachRenderHost(host: WebViewRenderHost) {
        renderHost = host
    }

    fun setStep(newStep: WorkflowStep) {
        _step.value = newStep
    }

    fun updateConfig(transform: (RenderConfig) -> RenderConfig) {
        _config.value = transform(_config.value)
    }

    fun importZip(uri: Uri) {
        viewModelScope.launch {
            _isBusy.value = true
            _runtimeReady.value = false
            appendLog("Memulai import ZIP...")
            try {
                val parsed = importer.importAndAnalyze(uri) { msg -> appendLog(msg) }
                _manifest.value = parsed
                _config.value = RenderConfig(
                    width = parsed.width,
                    height = parsed.height,
                    fps = parsed.fps,
                    startFrame = 0,
                    endFrame = (parsed.totalFrames - 1).coerceAtLeast(0),
                    singleFrame = 0
                )
                _checkpoint.value = renderManager.loadCheckpoint(parsed)
                appendLog("Proyek terdeteksi: ${parsed.projectName} (${parsed.width}x${parsed.height} @ ${parsed.fps}fps, ${parsed.totalFrames} frame)")
                _step.value = WorkflowStep.ANALYZE
                startLocalRuntime(parsed)
            } catch (e: Exception) {
                appendLog("ERROR import ZIP: ${e.message}")
            } finally {
                _isBusy.value = false
            }
        }
    }

    private suspend fun startLocalRuntime(manifest: ProjectManifest) {
        server?.stop()
        val srv = LocalProjectServer(File(manifest.rootDir))
        val port = srv.start()
        server = srv
        appendLog("HTTP server lokal aktif di http://127.0.0.1:$port/")

        val host = renderHost ?: run {
            appendLog("Menunggu WebView GPU host siap...")
            return
        }
        val url = srv.urlFor(manifest.entryHtmlPath.ifBlank { "web/render.html" })
        appendLog("Memuat $url ke WebView (Hardware Acceleration)...")
        val ok = runCatching { host.loadProject(url) }.getOrDefault(false)
        _runtimeReady.value = ok
        val gpu = runCatching { host.detectGpu() }.getOrDefault(GpuInfo())
        _gpuInfo.value = gpu
        appendLog("GPU terdeteksi: ${gpu.renderer} [${gpu.accelType.label}]")
        if (!ok) {
            appendLog("Peringatan: window.renderFrame(f) belum terkonfirmasi siap dalam batas waktu.")
        }
    }

    fun preparePreview() {
        val m = _manifest.value ?: return
        _step.value = WorkflowStep.PREVIEW
        if (!_runtimeReady.value) {
            viewModelScope.launch { startLocalRuntime(m) }
        }
    }

    fun startRender(resumeFromCheckpoint: Boolean = false) {
        val m = _manifest.value ?: return
        val host = renderHost ?: run {
            appendLog("ERROR: WebView renderer belum siap.")
            return
        }
        _step.value = WorkflowStep.RENDER
        val app = getApplication<Application>()
        val svcIntent = Intent(app, RenderForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(svcIntent)
        } else {
            app.startService(svcIntent)
        }

        viewModelScope.launch {
            val out = renderManager.runRender(m, _config.value, host, resumeFromCheckpoint)
            app.stopService(svcIntent)
            if (out != null) {
                appendLog("Render MP4 selesai: ${out.absolutePath}")
                _exportedUri.value = out.absolutePath
                _step.value = WorkflowStep.EXPORT
            }
            _checkpoint.value = renderManager.loadCheckpoint(m)
        }
    }

    fun saveToGallery() {
        val srcPath = progress.value.outputVideoPath ?: return
        val srcFile = File(srcPath)
        if (!srcFile.exists()) return

        viewModelScope.launch(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, srcFile.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/NativeRenderEngine")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@launch
            resolver.openOutputStream(uri)?.use { out ->
                srcFile.inputStream().use { it.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            withContext(Dispatchers.Main) {
                _exportedUri.value = uri.toString()
                appendLog("Video diekspor ke Movies/NativeRenderEngine/${srcFile.name}")
            }
        }
    }

    fun appendLog(line: String) {
        val current = _statusLog.value
        _statusLog.value = (current + line).takeLast(60)
    }

    private fun startMemoryPolling() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            while (true) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
                val maxMb = rt.maxMemory() / (1024 * 1024)
                _memory.value = MemorySnapshot(
                    appUsedMb = usedMb,
                    appMaxMb = maxMb,
                    deviceAvailableMb = mi.availMem / (1024 * 1024),
                    deviceTotalMb = mi.totalMem / (1024 * 1024)
                )
                delay(1500)
            }
        }
    }

    override fun onCleared() {
        server?.stop()
        renderHost?.destroy()
        super.onCleared()
    }
}
