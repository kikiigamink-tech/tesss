package com.nativerender.engine.model

import org.json.JSONArray
import org.json.JSONObject

enum class WorkflowStep(val label: String) {
    IMPORT("Import ZIP"),
    ANALYZE("Analisis"),
    PREVIEW("Preview"),
    SETTINGS("Pengaturan"),
    RENDER("Render"),
    EXPORT("Export MP4")
}

enum class RenderMode(val label: String) {
    FULL("Render Penuh"),
    RANGE("Rentang Frame"),
    SINGLE("Frame Tertentu")
}

enum class RenderStatus {
    IDLE,
    PREPARING,
    RENDERING_FRAMES,
    PAUSED,
    ENCODING_MP4,
    MUXING_AUDIO,
    EXPORTING,
    COMPLETED,
    CANCELLED,
    ERROR
}

enum class HardwareAccelType(val label: String) {
    UNKNOWN("Belum Terdeteksi"),
    HARDWARE_GPU("Hardware GPU"),
    SOFTWARE_RENDERER("Software (SwiftShader / CPU)")
}

data class GpuInfo(
    val webgl2Supported: Boolean = false,
    val vendor: String = "Unknown",
    val renderer: String = "Unknown",
    val maxTextureSize: Int = 0,
    val maxRenderbufferSize: Int = 0,
    val accelType: HardwareAccelType = HardwareAccelType.UNKNOWN,
    val rawDetails: String = ""
) {
    val isPhysicalGpu: Boolean get() = accelType == HardwareAccelType.HARDWARE_GPU
}

data class DetectedAssets(
    val jsFiles: List<String> = emptyList(),
    val jsonFiles: List<String> = emptyList(),
    val imageFiles: List<String> = emptyList(),
    val fontFiles: List<String> = emptyList(),
    val audioFiles: List<String> = emptyList(),
    val libraryFiles: List<String> = emptyList(),
    val otherFiles: List<String> = emptyList()
)

data class CompatibilityCheck(
    val hasRenderHtml: Boolean = false,
    val hasThreeModule: Boolean = false,
    val hasRenderMjs: Boolean = false,
    val hasBuildMjs: Boolean = false,
    val hasFilmJson: Boolean = false,
    val hasAudioFile: Boolean = false,
    val hasLibraryDir: Boolean = false,
    val detectedRenderSystem: String = "Unknown",
    val detectedEntryPoint: String = "",
    val warnings: List<String> = emptyList()
)

data class ProjectManifest(
    val projectName: String,
    val rootDir: String,
    val entryHtmlPath: String,
    val filmJsonPath: String?,
    val audioRelativePath: String?,
    val width: Int = 1080,
    val height: Int = 1920,
    val fps: Int = 30,
    val totalFrames: Int = 5307,
    val durationSeconds: Double = 176.9,
    val assets: DetectedAssets = DetectedAssets(),
    val compatibility: CompatibilityCheck = CompatibilityCheck()
)

data class RenderConfig(
    val mode: RenderMode = RenderMode.FULL,
    val width: Int = 1080,
    val height: Int = 1920,
    val fps: Int = 30,
    val startFrame: Int = 0,
    val endFrame: Int = 5306,
    val singleFrame: Int = 0,
    val jpegQuality: Int = 92,
    val videoBitrateMbps: Int = 12,
    val includeAudio: Boolean = true,
    val cleanupTempFrames: Boolean = true
)

data class RenderCheckpoint(
    val projectDir: String,
    val mode: RenderMode,
    val width: Int,
    val height: Int,
    val fps: Int,
    val startFrame: Int,
    val endFrame: Int,
    val lastCompletedFrame: Int,
    val totalFrames: Int,
    val jpegQuality: Int,
    val videoBitrateMbps: Int,
    val includeAudio: Boolean,
    val updatedAtMs: Long
) {
    fun toJson(): String = JSONObject().apply {
        put("projectDir", projectDir)
        put("mode", mode.name)
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("startFrame", startFrame)
        put("endFrame", endFrame)
        put("lastCompletedFrame", lastCompletedFrame)
        put("totalFrames", totalFrames)
        put("jpegQuality", jpegQuality)
        put("videoBitrateMbps", videoBitrateMbps)
        put("includeAudio", includeAudio)
        put("updatedAtMs", updatedAtMs)
    }.toString(2)

    companion object {
        fun fromJson(raw: String): RenderCheckpoint? = runCatching {
            val o = JSONObject(raw)
            RenderCheckpoint(
                projectDir = o.getString("projectDir"),
                mode = RenderMode.valueOf(o.getString("mode")),
                width = o.getInt("width"),
                height = o.getInt("height"),
                fps = o.getInt("fps"),
                startFrame = o.getInt("startFrame"),
                endFrame = o.getInt("endFrame"),
                lastCompletedFrame = o.getInt("lastCompletedFrame"),
                totalFrames = o.getInt("totalFrames"),
                jpegQuality = o.optInt("jpegQuality", 92),
                videoBitrateMbps = o.optInt("videoBitrateMbps", 12),
                includeAudio = o.optBoolean("includeAudio", true),
                updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis())
            )
        }.getOrNull()
    }
}

data class MemorySnapshot(
    val appUsedMb: Long = 0,
    val appMaxMb: Long = 0,
    val deviceAvailableMb: Long = 0,
    val deviceTotalMb: Long = 0
)

data class RenderProgress(
    val status: RenderStatus = RenderStatus.IDLE,
    val currentFrame: Int = 0,
    val completedFrames: Int = 0,
    val totalFrames: Int = 0,
    val encodingFrame: Int = 0,
    val avgFpsThroughput: Float = 0f,
    val etaSeconds: Long = 0,
    val message: String = "Siap",
    val outputVideoPath: String? = null,
    val errorDetail: String? = null
) {
    val fraction: Float
        get() = if (totalFrames <= 0) 0f else (completedFrames.toFloat() / totalFrames).coerceIn(0f, 1f)
}

fun JSONArray.toStringList(): List<String> = buildList {
    for (i in 0 until length()) {
        add(optString(i))
    }
}
