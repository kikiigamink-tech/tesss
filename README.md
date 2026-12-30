# Native Android Video Rendering Engine

Aplikasi Android mandiri (Kotlin + Jetpack Compose + Hardware-Accelerated WebView WebGL 2 + Android `MediaCodec`/`MediaMuxer`) untuk mengimpor satu file ZIP proyek animasi 3D (seperti `wifi-pos-ronda-fix-v2.zip`) dan merendernya menjadi video **MP4 (H.264 + audio)** langsung di perangkat Android tanpa mengubah source code animasi asli.

## Pemetaan Arsitektur Desktop -> Android

| Komponen Desktop (`tools/render.mjs`) | Adaptasi Android Native |
|---|---|
| Node.js HTTP server lokal | `LocalProjectServer.kt` (embedded loopback `127.0.0.1:<port>` dengan MIME ES Modules, CORS, Range audio, dan injeksi `/__engine/bridge.js` dinamis) |
| Chrome Headless + WebGL | `WebViewRenderHost.kt` (`LAYER_TYPE_HARDWARE`, WebGL 2, `gl.finish()`, capture canvas + overlay 2D deterministik) |
| Loop `window.renderFrame(f)` | `RenderManager.kt` (frame-by-frame berbasis indeks frame + checkpoint JSON `render_checkpoint.json` untuk pause/resume & pemulihan) |
| Deteksi GPU | `GpuInspector.kt` (`WEBGL_debug_renderer_info` membedakan GPU fisik vs SwiftShader/CPU) |
| FFmpeg H.264 + AAC muxing | `MediaCodecMp4Encoder.kt` (`video/avc` NV12/I420 + `MediaExtractor`/`MediaMuxer` passthrough AAC untuk `audio.m4a`) |
| Render panjang di latar belakang | `RenderForegroundService.kt` (foreground service + partial wake lock) |

## Alur UI

`IMPORT ZIP -> ANALISIS -> PREVIEW -> PENGATURAN -> RENDER -> EXPORT MP4`

Menampilkan:
- Nama proyek, entry point, sistem render, durasi, resolusi, FPS, jumlah frame.
- GPU aktual & status Hardware GPU vs Software (SwiftShader).
- RAM aplikasi & RAM bebas perangkat.
- Progress frame aktual (completed / total), throughput FPS, ETA.
- Status encoding H.264 / muxing audio & lokasi file MP4 akhir.

## Cara Build di Android Studio

1. Clone repository ini.
2. Buka root repository di **Android Studio** (Giraffe / Iguana / Ladybug atau lebih baru) dengan JDK 17.
3. Jalankan **Gradle Sync** lalu **Run** pada perangkat Android fisik (disarankan Android 8.0+ / API 26+ dengan GPU fisik Adreno / Mali / Immortalis / Xclipse).

## Catatan Pengujian & Kompatibilitas (`wifi-pos-ronda-fix-v2.zip`)

Karena file `wifi-pos-ronda-fix-v2.zip` tidak dilampirkan pada sesi pembuatan proyek ini, uji kompatibilitas aktual belum dijalankan terhadap arsip tersebut. Setelah APK dibangun di perangkat Android, verifikasi poin berikut terhadap output renderer desktop:

1. Import `wifi-pos-ronda-fix-v2.zip` dan pastikan analisis mendeteksi `web/render.html`, `web/lib/three.module.js`, `film.json`, `library/`, dan `audio.m4a`.
2. Pastikan badge GPU menunjukkan **Hardware GPU** (bukan SwiftShader).
3. Render rentang singkat (mis. frame `0` s.d. `90`) terlebih dahulu untuk membandingkan komposisi, pencahayaan, kamera, subtitle, dan sinkronisasi audio terhadap video desktop.
4. Lanjutkan dengan Render Penuh (`5.307` frame pada `1080x1920`, `30 FPS`). Jika proses terhenti, gunakan tombol **Lanjutkan Checkpoint** untuk melanjutkan dari frame terakhir yang selesai.
