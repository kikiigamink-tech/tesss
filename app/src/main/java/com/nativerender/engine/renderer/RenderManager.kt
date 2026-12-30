package com.nativerender.engine.renderer

import android.content.Context
import com.nativerender.engine.encoder.MediaCodecMp4Encoder
import com.nativerender.engine.model.ProjectManifest
import com.nativerender.engine.model.RenderCheckpoint
import com.nativerender.engine.model.RenderConfig
import com.nativerender.engine.model.RenderMode
import com.nativerender.engine.model.RenderProgress
import com.nativerender.engine.model.RenderStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class RenderManager(private val context: Context) {

    private val _progress = MutableStateFlow(RenderProgress())
    val progress: StateFlow<RenderProgress> = _progress.asStateFlow()

    private val paused = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val encoder = MediaCodecMp4Encoder()

    fun checkpointFile(manifest: ProjectManifest): File =
        File(manifest.rootDir, "render_checkpoint.json")

    fun loadCheckpoint(manifest: ProjectManifest): RenderCheckpoint? {
        val f = checkpointFile(manifest)
        return if (f.exists()) RenderCheckpoint.fromJson(f.readText(Charsets.UTF_8)) else null
    }

    fun pause() {
        paused.set(true)
        _progress.value = _progress.value.copy(
            status = RenderStatus.PAUSED,
            message = "Rendering dijeda pada frame ${_progress.value.currentFrame}"
        )
    }

    fun resume() {
        paused.set(false)
        if (_progress.value.status == RenderStatus.PAUSED) {
            _progress.value = _progress.value.copy(
                status = RenderStatus.RENDERING_FRAMES,
                message = "Melanjutkan rendering..."
            )
        }
    }

    fun cancel() {
        cancelled.set(true)
        paused.set(false)
    }

    suspend fun runRender(
        manifest: ProjectManifest,
        config: RenderConfig,
        host: WebViewRenderHost,
        resumeFromCheckpoint: Boolean = false
    ): File? = withContext(Dispatchers.IO) {
        paused.set(false)
        cancelled.set(false)

        val (startFrame, endFrame) = when (config.mode) {
            RenderMode.FULL -> 0 to (manifest.totalFrames - 1).coerceAtLeast(0)
            RenderMode.RANGE -> config.startFrame.coerceIn(0, manifest.totalFrames - 1) to
                config.endFrame.coerceIn(config.startFrame, manifest.totalFrames - 1)
            RenderMode.SINGLE -> config.singleFrame.coerceIn(0, manifest.totalFrames - 1) to
                config.singleFrame.coerceIn(0, manifest.totalFrames - 1)
        }

        val totalToRender = (endFrame - startFrame + 1).coerceAtLeast(1)
        val cacheDir = File(context.cacheDir, "render_frames_${manifest.projectName.replace(Regex("[^a-zA-Z0-9_-]"), "_")}")
            .apply { mkdirs() }

        val existingCheckpoint = if (resumeFromCheckpoint) loadCheckpoint(manifest) else null
        val beginAtFrame = if (existingCheckpoint != null &&
            existingCheckpoint.startFrame == startFrame &&
            existingCheckpoint.endFrame == endFrame &&
            existingCheckpoint.lastCompletedFrame >= startFrame
        ) {
            (existingCheckpoint.lastCompletedFrame + 1).coerceAtMost(endFrame + 1)
        } else {
            if (!resumeFromCheckpoint) {
                cacheDir.listFiles()?.forEach { it.delete() }
            }
            startFrame
        }

        val framesDirFiles = mutableListOf<File>()
        val startedAtMs = System.currentTimeMillis()
        var completed = (beginAtFrame - startFrame).coerceAtLeast(0)

        _progress.value = RenderProgress(
            status = RenderStatus.RENDERING_FRAMES,
            currentFrame = beginAtFrame,
            completedFrames = completed,
            totalFrames = totalToRender,
            message = "Merender frame $beginAtFrame dari $endFrame..."
        )

        try {
            // Daftarkan frame yang sudah selesai jika melanjutkan checkpoint.
            for (f in startFrame until beginAtFrame) {
                framesDirFiles += frameFileFor(cacheDir, f)
            }

            for (frameIndex in beginAtFrame..endFrame) {
                while (paused.get() && !cancelled.get()) {
                    delay(150)
                }
                if (cancelled.get()) {
                    _progress.value = _progress.value.copy(
                        status = RenderStatus.CANCELLED,
                        message = "Rendering dibatalkan. Checkpoint tersimpan di frame ${frameIndex - 1}."
                    )
                    return@withContext null
                }

                val jpegBytes = host.captureFrameJpeg(
                    frameIndex = frameIndex,
                    width = config.width,
                    height = config.height,
                    jpegQuality = config.jpegQuality
                )
                val outJpg = frameFileFor(cacheDir, frameIndex)
                outJpg.writeBytes(jpegBytes)
                framesDirFiles += outJpg

                completed++
                val elapsedSec = ((System.currentTimeMillis() - startedAtMs) / 1000f).coerceAtLeast(0.1f)
                val doneThisSession = (frameIndex - beginAtFrame + 1).coerceAtLeast(1)
                val throughput = doneThisSession / elapsedSec
                val remaining = (totalToRender - completed).coerceAtLeast(0)
                val eta = if (throughput > 0.01f) (remaining / throughput).toLong() else 0L

                checkpointFile(manifest).writeText(
                    RenderCheckpoint(
                        projectDir = manifest.rootDir,
                        mode = config.mode,
                        width = config.width,
                        height = config.height,
                        fps = config.fps,
                        startFrame = startFrame,
                        endFrame = endFrame,
                        lastCompletedFrame = frameIndex,
                        totalFrames = totalToRender,
                        jpegQuality = config.jpegQuality,
                        videoBitrateMbps = config.videoBitrateMbps,
                        includeAudio = config.includeAudio,
                        updatedAtMs = System.currentTimeMillis()
                    ).toJson(),
                    Charsets.UTF_8
                )

                _progress.value = RenderProgress(
                    status = RenderStatus.RENDERING_FRAMES,
                    currentFrame = frameIndex,
                    completedFrames = completed,
                    totalFrames = totalToRender,
                    avgFpsThroughput = throughput,
                    etaSeconds = eta,
                    message = "Frame $completed / $totalToRender (${String.format(Locale.US, "%.2f", throughput)} fps)"
                )
            }

            // Encode H.264 & muxing audio
            val outputDir = File(context.getExternalFilesDir(null), "renders").apply { mkdirs() }
            val safeName = manifest.projectName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val outputMp4 = File(outputDir, "${safeName}_${config.width}x${config.height}_${config.fps}fps.mp4")

            _progress.value = _progress.value.copy(
                status = RenderStatus.ENCODING_MP4,
                message = "Memulai encoding H.264 dengan Android MediaCodec..."
            )

            val audioFile = if (config.includeAudio && manifest.audioRelativePath != null) {
                File(manifest.rootDir, manifest.audioRelativePath).takeIf { it.exists() }
            } else {
                null
            }
            val audioStartUs = (startFrame.toLong() * 1_000_000L) / config.fps

            encoder.encode(
                request = MediaCodecMp4Encoder.EncodeRequest(
                    frameFiles = framesDirFiles,
                    width = config.width,
                    height = config.height,
                    fps = config.fps,
                    bitrateMbps = config.videoBitrateMbps,
                    audioFile = audioFile,
                    audioStartUs = audioStartUs,
                    outputFile = outputMp4
                ),
                onFrameEncoded = { encCount, totalEnc ->
                    _progress.value = _progress.value.copy(
                        status = RenderStatus.ENCODING_MP4,
                        encodingFrame = encCount,
                        message = "Encoding H.264: $encCount / $totalEnc frame"
                    )
                },
                onStatus = { statusText ->
                    val status = if (statusText.contains("audio", true)) {
                        RenderStatus.MUXING_AUDIO
                    } else {
                        RenderStatus.ENCODING_MP4
                    }
                    _progress.value = _progress.value.copy(status = status, message = statusText)
                }
            )

            checkpointFile(manifest).delete()
            if (config.cleanupTempFrames) {
                cacheDir.listFiles()?.forEach { it.delete() }
            }

            _progress.value = _progress.value.copy(
                status = RenderStatus.COMPLETED,
                completedFrames = totalToRender,
                outputVideoPath = outputMp4.absolutePath,
                message = "Selesai! Video MP4 siap diputar."
            )
            outputMp4
        } catch (e: Exception) {
            _progress.value = _progress.value.copy(
                status = RenderStatus.ERROR,
                message = "Render terhenti: ${e.message}",
                errorDetail = e.stackTraceToString().take(800)
            )
            null
        }
    }

    private fun frameFileFor(cacheDir: File, frameIndex: Int): File =
        File(cacheDir, String.format(Locale.US, "frame_%06d.jpg", frameIndex))
}
