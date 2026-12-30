package com.nativerender.engine.zip

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.nativerender.engine.model.CompatibilityCheck
import com.nativerender.engine.model.DetectedAssets
import com.nativerender.engine.model.ProjectManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

class ZipProjectImporter(private val context: Context) {

    suspend fun importAndAnalyze(
        zipUri: Uri,
        onProgress: (String) -> Unit = {}
    ): ProjectManifest = withContext(Dispatchers.IO) {
        val displayName = resolveDisplayName(zipUri).removeSuffix(".zip")
        val projectsRoot = File(context.filesDir, "imported_projects").apply { mkdirs() }
        val targetDir = File(projectsRoot, displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_"))
        if (targetDir.exists()) {
            targetDir.deleteRecursively()
        }
        targetDir.mkdirs()

        onProgress("Mengekstrak arsip ZIP...")
        extractZipSafely(zipUri, targetDir)

        // Jika ZIP memiliki satu folder pembungkus di root, gunakan folder tersebut sebagai root proyek.
        val effectiveRoot = unwrapSingleRootFolder(targetDir)

        onProgress("Menganalisis struktur proyek & aset...")
        analyzeProjectDirectory(displayName, effectiveRoot)
    }

    private fun resolveDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        return cursor.getString(idx) ?: "project.zip"
                    }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "project.zip"
    }

    private fun extractZipSafely(zipUri: Uri, destinationDir: File) {
        val destCanonical = destinationDir.canonicalPath + File.separator
        val buffer = ByteArray(16 * 1024)

        context.contentResolver.openInputStream(zipUri)?.use { raw ->
            ZipInputStream(BufferedInputStream(raw)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(destinationDir, entry.name)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(destCanonical)) {
                        throw SecurityException("Entri ZIP tidak aman (Zip Slip): ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var read: Int
                            while (zis.read(buffer).also { read = it } != -1) {
                                fos.write(buffer, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } ?: throw IllegalStateException("Tidak dapat membuka file ZIP yang dipilih.")
    }

    private fun unwrapSingleRootFolder(dir: File): File {
        val children = dir.listFiles()?.filter { it.name != "__MACOSX" } ?: return dir
        if (children.size == 1 && children[0].isDirectory) {
            return children[0]
        }
        return dir
    }

    fun analyzeProjectDirectory(projectName: String, rootDir: File): ProjectManifest {
        val allRelFiles = rootDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(rootDir).path.replace(File.separatorChar, '/') }
            .sorted()
            .toList()

        val jsFiles = allRelFiles.filter {
            val l = it.lowercase()
            l.endsWith(".js") || l.endsWith(".mjs")
        }
        val jsonFiles = allRelFiles.filter { it.lowercase().endsWith(".json") }
        val imageFiles = allRelFiles.filter {
            val l = it.lowercase()
            l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".png") || l.endsWith(".webp")
        }
        val fontFiles = allRelFiles.filter {
            val l = it.lowercase()
            l.endsWith(".ttf") || l.endsWith(".otf") || l.endsWith(".woff") || l.endsWith(".woff2")
        }
        val audioFiles = allRelFiles.filter {
            val l = it.lowercase()
            l.endsWith(".m4a") || l.endsWith(".mp3") || l.endsWith(".wav") || l.endsWith(".aac")
        }
        val libraryFiles = allRelFiles.filter { it.startsWith("library/") || it.contains("/library/") }
        val categorized = (jsFiles + jsonFiles + imageFiles + fontFiles + audioFiles + libraryFiles).toSet()
        val otherFiles = allRelFiles.filterNot { it in categorized }

        val entryHtml = allRelFiles.firstOrNull { it.equals("web/render.html", ignoreCase = true) }
            ?: allRelFiles.firstOrNull { it.endsWith("render.html", ignoreCase = true) }
            ?: allRelFiles.firstOrNull { it.endsWith("index.html", ignoreCase = true) }
            ?: allRelFiles.firstOrNull { it.endsWith(".html", ignoreCase = true) }
            ?: ""

        val filmJsonPath = allRelFiles.firstOrNull { it.equals("film.json", ignoreCase = true) }
            ?: allRelFiles.firstOrNull { it.endsWith("/film.json", ignoreCase = true) }

        val audioPath = allRelFiles.firstOrNull { it.equals("audio.m4a", ignoreCase = true) }
            ?: audioFiles.firstOrNull { it.lowercase().endsWith(".m4a") }
            ?: audioFiles.firstOrNull()

        val hasThreeModule = allRelFiles.any {
            it.endsWith("three.module.js", ignoreCase = true) || it.endsWith("three.min.js", ignoreCase = true)
        }
        val hasRenderMjs = allRelFiles.any { it.endsWith("tools/render.mjs", ignoreCase = true) }
        val hasBuildMjs = allRelFiles.any { it.endsWith("tools/build.mjs", ignoreCase = true) }

        val warnings = mutableListOf<String>()
        if (entryHtml.isEmpty()) warnings += "Entry point HTML (web/render.html) tidak ditemukan."
        if (!hasThreeModule) warnings += "web/lib/three.module.js tidak terdeteksi; pastikan modul Three.js tersedia."
        if (audioPath == null) warnings += "Tidak ada file audio (.m4a/.mp3/.wav) terdeteksi."

        val renderSystem = when {
            hasThreeModule && entryHtml.endsWith("render.html", true) ->
                "Three.js ES Modules + WebGL 2 + window.renderFrame(f)"
            hasThreeModule -> "Three.js WebGL"
            entryHtml.isNotEmpty() -> "HTML5 Canvas / Web Runtime"
            else -> "Tidak Terdeteksi"
        }

        // Parse film.json bila ada
        var width = 1080
        var height = 1920
        var fps = 30
        var totalFrames = 5307
        var durationSeconds = totalFrames.toDouble() / fps
        var resolvedAudio = audioPath

        if (filmJsonPath != null) {
            runCatching {
                val json = JSONObject(File(rootDir, filmJsonPath).readText(Charsets.UTF_8))
                width = json.optInt("width", width)
                height = json.optInt("height", height)
                fps = json.optInt("fps", fps).coerceAtLeast(1)

                val explicitFrames = listOf("totalFrames", "frames", "frameCount")
                    .firstOrNull { json.has(it) && json.optInt(it, 0) > 0 }
                    ?.let { json.optInt(it) }

                val explicitDuration = listOf("duration", "durationSec", "durationSeconds")
                    .firstOrNull { json.has(it) && json.optDouble(it, 0.0) > 0.0 }
                    ?.let { json.optDouble(it) }

                if (explicitFrames != null) {
                    totalFrames = explicitFrames
                    durationSeconds = explicitDuration ?: (totalFrames.toDouble() / fps)
                } else if (explicitDuration != null) {
                    durationSeconds = explicitDuration
                    totalFrames = (durationSeconds * fps).roundToInt().coerceAtLeast(1)
                }

                val jsonAudio = json.optString("audio", "")
                if (jsonAudio.isNotBlank() && File(rootDir, jsonAudio).exists()) {
                    resolvedAudio = jsonAudio
                }
            }.onFailure {
                warnings += "film.json ditemukan tetapi gagal diparsing: ${it.message}"
            }
        }

        val resolvedProjectName = if (filmJsonPath != null) {
            runCatching {
                val json = JSONObject(File(rootDir, filmJsonPath).readText(Charsets.UTF_8))
                json.optString("title", "").ifBlank { json.optString("name", "") }
            }.getOrNull().orEmpty().ifBlank { projectName }
        } else {
            projectName
        }

        return ProjectManifest(
            projectName = resolvedProjectName,
            rootDir = rootDir.absolutePath,
            entryHtmlPath = entryHtml,
            filmJsonPath = filmJsonPath,
            audioRelativePath = resolvedAudio,
            width = width,
            height = height,
            fps = fps,
            totalFrames = totalFrames,
            durationSeconds = durationSeconds,
            assets = DetectedAssets(
                jsFiles = jsFiles,
                jsonFiles = jsonFiles,
                imageFiles = imageFiles,
                fontFiles = fontFiles,
                audioFiles = audioFiles,
                libraryFiles = libraryFiles,
                otherFiles = otherFiles
            ),
            compatibility = CompatibilityCheck(
                hasRenderHtml = entryHtml.endsWith("render.html", ignoreCase = true),
                hasThreeModule = hasThreeModule,
                hasRenderMjs = hasRenderMjs,
                hasBuildMjs = hasBuildMjs,
                hasFilmJson = filmJsonPath != null,
                hasAudioFile = resolvedAudio != null,
                hasLibraryDir = libraryFiles.isNotEmpty(),
                detectedRenderSystem = renderSystem,
                detectedEntryPoint = entryHtml,
                warnings = warnings
            )
        )
    }
}
