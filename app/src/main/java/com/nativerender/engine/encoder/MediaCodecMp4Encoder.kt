package com.nativerender.engine.encoder

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Encoder video H.264 (video/avc) native berbasis Android MediaCodec + MediaMuxer.
 * Mempertahankan timestamp deterministik frameIndex * 1_000_000L / fps agar sinkron dengan audio.m4a.
 */
class MediaCodecMp4Encoder {

    data class EncodeRequest(
        val frameFiles: List<File>,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateMbps: Int,
        val audioFile: File?,
        val audioStartUs: Long = 0L,
        val outputFile: File
    )

    fun encode(
        request: EncodeRequest,
        onFrameEncoded: (encodedCount: Int, totalCount: Int) -> Unit,
        onStatus: (String) -> Unit
    ) {
        val evenWidth = request.width and 1.inv()
        val evenHeight = request.height and 1.inv()
        val mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
        val colorFormat = selectSupportedColorFormat(mimeType)

        val format = MediaFormat.createVideoFormat(mimeType, evenWidth, evenHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            setInteger(MediaFormat.KEY_BIT_RATE, request.bitrateMbps.coerceIn(2, 40) * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, request.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val codec = MediaCodec.createEncoderByType(mimeType)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val muxer = MediaMuxer(request.outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var muxerStarted = false

        val audioExtractor = request.audioFile?.takeIf { it.exists() }?.let { audio ->
            runCatching {
                val extractor = MediaExtractor()
                extractor.setDataSource(audio.absolutePath)
                var found = -1
                for (i in 0 until extractor.trackCount) {
                    val tf = extractor.getTrackFormat(i)
                    val m = tf.getString(MediaFormat.KEY_MIME) ?: ""
                    if (m.startsWith("audio/")) {
                        extractor.selectTrack(i)
                        found = i
                        break
                    }
                }
                if (found >= 0) extractor else {
                    extractor.release()
                    null
                }
            }.getOrNull()
        }

        val bufferInfo = MediaCodec.BufferInfo()
        val totalFrames = request.frameFiles.size
        val durationUs = (totalFrames.toLong() * 1_000_000L) / request.fps
        var yuvScratch: ByteArray? = null

        try {
            onStatus("Meng-encode video H.264...")
            for ((index, frameFile) in request.frameFiles.withIndex()) {
                val rawBitmap = BitmapFactory.decodeFile(frameFile.absolutePath)
                    ?: throw IllegalStateException("Gagal membaca frame sementara: ${frameFile.name}")

                val scaled = if (rawBitmap.width != evenWidth || rawBitmap.height != evenHeight) {
                    Bitmap.createScaledBitmap(rawBitmap, evenWidth, evenHeight, true).also {
                        rawBitmap.recycle()
                    }
                } else {
                    rawBitmap
                }

                val argb = IntArray(evenWidth * evenHeight)
                scaled.getPixels(argb, 0, evenWidth, 0, 0, evenWidth, evenHeight)
                scaled.recycle()

                val neededSize = evenWidth * evenHeight * 3 / 2
                val yuv = yuvScratch?.takeIf { it.size == neededSize } ?: ByteArray(neededSize).also {
                    yuvScratch = it
                }

                when (colorFormat) {
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar ->
                        encodeNV12(yuv, argb, evenWidth, evenHeight)
                    else ->
                        encodeI420(yuv, argb, evenWidth, evenHeight)
                }

                val inIndex = codec.dequeueInputBuffer(15_000L)
                if (inIndex >= 0) {
                    val inputBuf = codec.getInputBuffer(inIndex) ?: error("Input buffer null")
                    inputBuf.clear()
                    inputBuf.put(yuv)
                    val ptsUs = (index.toLong() * 1_000_000L) / request.fps
                    codec.queueInputBuffer(inIndex, 0, yuv.size, ptsUs, 0)
                }

                drainEncoder(
                    codec = codec,
                    muxer = muxer,
                    bufferInfo = bufferInfo,
                    endOfStream = false,
                    onOutputFormat = { vf ->
                        if (!muxerStarted) {
                            videoTrackIndex = muxer.addTrack(vf)
                            if (audioExtractor != null) {
                                val af = audioExtractor.getTrackFormat(audioExtractor.sampleTrackIndex)
                                audioTrackIndex = runCatching { muxer.addTrack(af) }.getOrDefault(-1)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    },
                    getVideoTrackIndex = { videoTrackIndex },
                    isMuxerStarted = { muxerStarted }
                )

                onFrameEncoded(index + 1, totalFrames)
            }

            // Kirim End-Of-Stream (EOS) ke encoder video
            val eosInput = codec.dequeueInputBuffer(15_000L)
            if (eosInput >= 0) {
                val ptsUs = (totalFrames.toLong() * 1_000_000L) / request.fps
                codec.queueInputBuffer(eosInput, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }

            drainEncoder(
                codec = codec,
                muxer = muxer,
                bufferInfo = bufferInfo,
                endOfStream = true,
                onOutputFormat = { vf ->
                    if (!muxerStarted) {
                        videoTrackIndex = muxer.addTrack(vf)
                        if (audioExtractor != null) {
                            val af = audioExtractor.getTrackFormat(audioExtractor.sampleTrackIndex)
                            audioTrackIndex = runCatching { muxer.addTrack(af) }.getOrDefault(-1)
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                },
                getVideoTrackIndex = { videoTrackIndex },
                isMuxerStarted = { muxerStarted }
            )

            // Muxing audio (passthrough AAC dari audio.m4a agar sinkron & lossless)
            if (muxerStarted && audioExtractor != null && audioTrackIndex >= 0) {
                onStatus("Menggabungkan audio ke MP4...")
                muxAudioTrack(audioExtractor, muxer, audioTrackIndex, request.audioStartUs, durationUs)
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { audioExtractor?.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun drainEncoder(
        codec: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        onOutputFormat: (MediaFormat) -> Unit,
        getVideoTrackIndex: () -> Int,
        isMuxerStarted: () -> Boolean
    ) {
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onOutputFormat(codec.outputFormat)
                }
                outIndex >= 0 -> {
                    val encodedData = codec.getOutputBuffer(outIndex)
                    if (encodedData != null && bufferInfo.size > 0 && isMuxerStarted()) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(getVideoTrackIndex(), encodedData, bufferInfo)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun muxAudioTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        audioTrackIndex: Int,
        audioStartUs: Long,
        durationUs: Long
    ) {
        val sampleBuf = ByteBuffer.allocate(256 * 1024)
        val info = MediaCodec.BufferInfo()
        val endUs = audioStartUs + durationUs

        if (audioStartUs > 0L) {
            extractor.seekTo(audioStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }

        while (true) {
            sampleBuf.clear()
            val sampleSize = extractor.readSampleData(sampleBuf, 0)
            if (sampleSize < 0) break
            val sampleTimeUs = extractor.sampleTime
            if (sampleTimeUs > endUs) break

            info.offset = 0
            info.size = sampleSize
            info.presentationTimeUs = (sampleTimeUs - audioStartUs).coerceAtLeast(0L)
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(audioTrackIndex, sampleBuf, info)
            extractor.advance()
        }
    }

    private fun selectSupportedColorFormat(mimeType: String): Int {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in codecList.codecInfos) {
            if (!info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) continue
            val caps = info.getCapabilitiesForType(mimeType)
            if (caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            }
            if (caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            }
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
    }

    private fun encodeNV12(yuv: ByteArray, argb: IntArray, width: Int, height: Int) {
        val frameSize = width * height
        var yIndex = 0
        var uvIndex = frameSize
        var index = 0
        for (j in 0 until height) {
            for (i in 0 until width) {
                val c = argb[index++]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yuv[yIndex++] = y.coerceIn(0, 255).toByte()
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    yuv[uvIndex++] = u.coerceIn(0, 255).toByte()
                    yuv[uvIndex++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
    }

    private fun encodeI420(yuv: ByteArray, argb: IntArray, width: Int, height: Int) {
        val frameSize = width * height
        var yIndex = 0
        var uIndex = frameSize
        var vIndex = frameSize + frameSize / 4
        var index = 0
        for (j in 0 until height) {
            for (i in 0 until width) {
                val c = argb[index++]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yuv[yIndex++] = y.coerceIn(0, 255).toByte()
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    yuv[uIndex++] = u.coerceIn(0, 255).toByte()
                    yuv[vIndex++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
    }
}
