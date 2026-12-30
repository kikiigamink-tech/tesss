package com.nativerender.engine

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nativerender.engine.model.HardwareAccelType
import com.nativerender.engine.model.RenderMode
import com.nativerender.engine.model.RenderStatus
import com.nativerender.engine.model.WorkflowStep
import com.nativerender.engine.renderer.WebViewRenderHost
import com.nativerender.engine.ui.theme.NativeRenderTheme
import com.nativerender.engine.ui.theme.StudioAccent
import com.nativerender.engine.ui.theme.StudioAmber
import com.nativerender.engine.ui.theme.StudioBg
import com.nativerender.engine.ui.theme.StudioBorder
import com.nativerender.engine.ui.theme.StudioGreen
import com.nativerender.engine.ui.theme.StudioRed
import com.nativerender.engine.ui.theme.StudioSurface
import com.nativerender.engine.ui.theme.TextPrimary
import com.nativerender.engine.ui.theme.TextSecondary
import com.nativerender.engine.viewmodel.RenderViewModel
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NativeRenderTheme {
                RenderStudioApp()
            }
        }
    }
}

@Composable
fun RenderStudioApp(vm: RenderViewModel = viewModel()) {
    val context = LocalContext.current
    val step by vm.step.collectAsState()
    val manifest by vm.manifest.collectAsState()
    val config by vm.config.collectAsState()
    val gpu by vm.gpuInfo.collectAsState()
    val mem by vm.memory.collectAsState()
    val progress by vm.progress.collectAsState()
    val checkpoint by vm.checkpoint.collectAsState()
    val logs by vm.statusLog.collectAsState()
    val isBusy by vm.isBusy.collectAsState()
    val ready by vm.runtimeReady.collectAsState()
    val exported by vm.exportedUri.collectAsState()

    val host = remember { WebViewRenderHost(context) { line -> vm.appendLog(line) } }
    DisposableEffect(host) {
        vm.attachRenderHost(host)
        onDispose { }
    }

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importZip(uri)
    }

    Scaffold(containerColor = StudioBg) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Native Android Video Render Engine",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary
            )
            Text(
                text = "ZIP Project -> WebGL 2 GPU -> MediaCodec H.264 MP4",
                fontSize = 12.sp,
                color = TextSecondary
            )

            // Workflow step indicator
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WorkflowStep.entries.forEach { s ->
                    val active = s == step
                    FilterChip(
                        selected = active,
                        onClick = { if (manifest != null || s == WorkflowStep.IMPORT) vm.setStep(s) },
                        label = { Text(s.label, fontSize = 11.sp) }
                    )
                }
            }

            // Telemetry header card
            StudioCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("GPU Status", fontSize = 11.sp, color = TextSecondary)
                        val gpuColor = when (gpu.accelType) {
                            HardwareAccelType.HARDWARE_GPU -> StudioGreen
                            HardwareAccelType.SOFTWARE_RENDERER -> StudioRed
                            HardwareAccelType.UNKNOWN -> StudioAmber
                        }
                        Text(gpu.renderer, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = gpuColor)
                        Text(gpu.accelType.label, fontSize = 11.sp, color = gpuColor)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("RAM", fontSize = 11.sp, color = TextSecondary)
                        Text("${mem.appUsedMb} / ${mem.appMaxMb} MB", fontSize = 12.sp, color = TextPrimary)
                        Text("Free HP: ${mem.deviceAvailableMb} MB", fontSize = 11.sp, color = TextSecondary)
                    }
                }
            }

            // Persistent offscreen/live WebView host so WebGL context stays alive across steps
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (step == WorkflowStep.PREVIEW) Modifier.aspectRatio(9f / 16f).clip(RoundedCornerShape(12.dp))
                        else Modifier.height(1.dp)
                    )
                    .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
            ) {
                AndroidView(factory = { host.webView }, modifier = Modifier.fillMaxSize())
            }

            when (step) {
                WorkflowStep.IMPORT -> StudioCard {
                    Text("1. Import Proyek Animasi ZIP", fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(
                        "Pilih satu file ZIP proyek (contoh: wifi-pos-ronda-fix-v2.zip). Aplikasi akan mengekstrak, memetakan aset, dan menyiapkan server HTTP lokal secara otomatis.",
                        fontSize = 13.sp,
                        color = TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        enabled = !isBusy,
                        onClick = { zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isBusy) "Mengekstrak & Menganalisis..." else "Pilih File ZIP Proyek")
                    }
                }

                WorkflowStep.ANALYZE -> manifest?.let { m ->
                    StudioCard {
                        Text("2. Hasil Analisis Proyek", fontWeight = FontWeight.Bold, color = TextPrimary)
                        InfoRow("Nama Proyek", m.projectName)
                        InfoRow("Entry Point", m.entryHtmlPath.ifBlank { "Tidak ditemukan" })
                        InfoRow("Sistem Render", m.compatibility.detectedRenderSystem)
                        InfoRow("Resolusi", "${m.width} x ${m.height}")
                        InfoRow("FPS", "${m.fps} FPS")
                        InfoRow("Total Frame", "${m.totalFrames} frame")
                        InfoRow("Durasi", String.format(Locale.US, "%.2f detik", m.durationSeconds))
                        InfoRow("Audio", m.audioRelativePath ?: "Tidak ada")
                        InfoRow(
                            "Aset Terdeteksi",
                            "JS: ${m.assets.jsFiles.size} | IMG: ${m.assets.imageFiles.size} | TTF: ${m.assets.fontFiles.size} | LIB: ${m.assets.libraryFiles.size}"
                        )
                        InfoRow("Status Runtime", if (ready) "Siap (window.renderFrame)" else "Memuat / Cek Log")

                        if (m.compatibility.warnings.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            m.compatibility.warnings.forEach { w ->
                                Text("• $w", fontSize = 12.sp, color = StudioAmber)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { vm.preparePreview() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Lanjut ke Preview WebGL 2")
                        }
                    }
                }

                WorkflowStep.PREVIEW -> StudioCard {
                    Text("3. Preview Live GPU", fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(
                        "Canvas di atas menjalankan proyek asli langsung di WebView WebGL 2 menggunakan GPU perangkat.",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { vm.setStep(WorkflowStep.SETTINGS) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Lanjut ke Pengaturan Render")
                    }
                }

                WorkflowStep.SETTINGS -> manifest?.let { m ->
                    StudioCard {
                        Text("4. Pengaturan Render", fontWeight = FontWeight.Bold, color = TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RenderMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = config.mode == mode,
                                    onClick = { vm.updateConfig { it.copy(mode = mode) } },
                                    label = { Text(mode.label, fontSize = 11.sp) }
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = config.width.toString(),
                                onValueChange = { v -> v.toIntOrNull()?.let { w -> vm.updateConfig { it.copy(width = w) } } },
                                label = { Text("Lebar") },
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = config.height.toString(),
                                onValueChange = { v -> v.toIntOrNull()?.let { h -> vm.updateConfig { it.copy(height = h) } } },
                                label = { Text("Tinggi") },
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = config.fps.toString(),
                                onValueChange = { v -> v.toIntOrNull()?.let { f -> vm.updateConfig { it.copy(fps = f.coerceAtLeast(1)) } } },
                                label = { Text("FPS") },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (config.mode == RenderMode.RANGE) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = config.startFrame.toString(),
                                    onValueChange = { v -> v.toIntOrNull()?.let { sf -> vm.updateConfig { it.copy(startFrame = sf) } } },
                                    label = { Text("Frame Awal") },
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = config.endFrame.toString(),
                                    onValueChange = { v -> v.toIntOrNull()?.let { ef -> vm.updateConfig { it.copy(endFrame = ef) } } },
                                    label = { Text("Frame Akhir") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        if (config.mode == RenderMode.SINGLE) {
                            OutlinedTextField(
                                value = config.singleFrame.toString(),
                                onValueChange = { v -> v.toIntOrNull()?.let { sf -> vm.updateConfig { it.copy(singleFrame = sf) } } },
                                label = { Text("Nomor Frame") },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Text("Kualitas JPEG Sementara: ${config.jpegQuality}%", fontSize = 12.sp, color = TextSecondary)
                        Slider(
                            value = config.jpegQuality.toFloat(),
                            onValueChange = { v -> vm.updateConfig { it.copy(jpegQuality = v.toInt()) } },
                            valueRange = 60f..100f
                        )
                        Text("Bitrate H.264: ${config.videoBitrateMbps} Mbps", fontSize = 12.sp, color = TextSecondary)
                        Slider(
                            value = config.videoBitrateMbps.toFloat(),
                            onValueChange = { v -> vm.updateConfig { it.copy(videoBitrateMbps = v.toInt()) } },
                            valueRange = 4f..30f
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Gabungkan Audio (${m.audioRelativePath ?: "tidak ada"})", fontSize = 12.sp, color = TextPrimary)
                            Switch(
                                checked = config.includeAudio && m.audioRelativePath != null,
                                onCheckedChange = { checked -> vm.updateConfig { it.copy(includeAudio = checked) } }
                            )
                        }
                        checkpoint?.let { cp ->
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = { vm.startRender(resumeFromCheckpoint = true) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Lanjutkan Checkpoint (Frame ${cp.lastCompletedFrame})")
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = { vm.startRender(resumeFromCheckpoint = false) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Mulai Render MP4")
                        }
                    }
                }

                WorkflowStep.RENDER -> StudioCard {
                    Text("5. Progress Rendering", fontWeight = FontWeight.Bold, color = TextPrimary)
                    InfoRow("Status", progress.status.name)
                    InfoRow("Frame Selesai", "${progress.completedFrames} / ${progress.totalFrames}")
                    InfoRow("Kecepatan Aktual", String.format(Locale.US, "%.2f fps", progress.avgFpsThroughput))
                    InfoRow("Estimasi Sisa", "${progress.etaSeconds} detik")
                    LinearProgressIndicator(
                        progress = { progress.fraction },
                        modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(6.dp))
                    )
                    Text(progress.message, fontSize = 12.sp, color = TextSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        if (progress.status == RenderStatus.PAUSED) {
                            Button(onClick = { vm.renderManager.resume() }, modifier = Modifier.weight(1f)) {
                                Text("Lanjutkan")
                            }
                        } else if (progress.status == RenderStatus.RENDERING_FRAMES) {
                            OutlinedButton(onClick = { vm.renderManager.pause() }, modifier = Modifier.weight(1f)) {
                                Text("Pause")
                            }
                        }
                        OutlinedButton(onClick = { vm.renderManager.cancel() }, modifier = Modifier.weight(1f)) {
                            Text("Batal")
                        }
                    }
                }

                WorkflowStep.EXPORT -> StudioCard {
                    Text("6. Export Video MP4", fontWeight = FontWeight.Bold, color = StudioGreen)
                    InfoRow("Lokasi File", exported ?: progress.outputVideoPath ?: "-")
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { vm.saveToGallery() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Simpan ke Galeri (Movies/NativeRenderEngine)")
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = { vm.setStep(WorkflowStep.SETTINGS) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Render Ulang dengan Pengaturan Lain")
                    }
                }
            }

            // Live engine log console
            StudioCard {
                Text("Log Engine", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                Text(
                    text = if (logs.isEmpty()) "Menunggu aksi..." else logs.takeLast(12).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = TextPrimary,
                    lineHeight = 14.sp
                )
            }
        }
    }
}

@Composable
private fun StudioCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = StudioSurface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 12.sp, color = TextSecondary)
        Spacer(Modifier.width(12.dp))
        Text(value, fontSize = 12.sp, color = TextPrimary, fontWeight = FontWeight.Medium)
    }
}
