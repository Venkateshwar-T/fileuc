package com.fileuc.mobile.fileops

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.ParcelFileDescriptor
import android.graphics.pdf.PdfRenderer
import android.view.Surface
import uniffi.fileuc_mobile_core.ConversionProgressCallback
import uniffi.fileuc_mobile_core.MobileConversionOptions
import uniffi.fileuc_mobile_core.encodeRgbaFramesToGif
import uniffi.fileuc_mobile_core.runMobileConversion
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android-native bridges for formats and media pipelines that leverage hardware/OS codecs
 * (ImageDecoder for HEIC/AVIF, PdfRenderer for PDF pages & raster compression,
 * MediaCodec/MediaMuxer/MediaMetadataRetriever for Video & Audio).
 */
internal object MobileMediaAndPdfBridge {

    private val MODERN_IMAGE_EXTS = setOf("heic", "heif", "avif")

    fun preDecodeModernImagesIfNeeded(
        inputs: List<File>,
        stageDir: File
    ): List<File> {
        return inputs.map { file ->
            val ext = file.extension.lowercase()
            if (ext !in MODERN_IMAGE_EXTS) {
                file
            } else {
                val bitmap = decodeBitmapCompat(file)
                    ?: throw IllegalStateException("Could not decode ${file.name}")
                val outFile = File(stageDir, "${file.nameWithoutExtension}.png")
                outFile.outputStream().use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                }
                bitmap.recycle()
                outFile
            }
        }
    }

    private fun decodeBitmapCompat(file: File): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull() ?: BitmapFactory.decodeFile(file.absolutePath)
        } else {
            BitmapFactory.decodeFile(file.absolutePath)
        }
    }

    fun renderPdfToImages(
        inputs: List<File>,
        outputDir: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ): Pair<List<File>, String> {
        val outFiles = ArrayList<File>()
        val folderName = if (inputs.size == 1) {
            "${inputs.first().nameWithoutExtension}_pages"
        } else {
            "pdf_pages"
        }
        var totalPages = 0
        val renderers = ArrayList<Triple<File, ParcelFileDescriptor, PdfRenderer>>()
        try {
            for (pdf in inputs) {
                val pfd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = PdfRenderer(pfd)
                totalPages += renderer.pageCount
                renderers.add(Triple(pdf, pfd, renderer))
            }
            if (totalPages == 0) {
                throw IllegalStateException("PDF has no renderable pages")
            }

            var completed = 0
            for ((srcFile, _, renderer) in renderers) {
                val stem = srcFile.nameWithoutExtension
                for (pageIdx in 0 until renderer.pageCount) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    renderer.openPage(pageIdx).use { page ->
                        val scale = min(2.5f, 1654f / page.width.coerceAtLeast(1))
                        val w = (page.width * scale).roundToInt().coerceIn(200, 2480)
                        val h = (page.height * scale).roundToInt().coerceIn(200, 3508)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pageNum = String.format("%03d", pageIdx + 1)
                            val outFile = File(outputDir, "${stem}_page_${pageNum}.png")
                            outFile.outputStream().use { fos ->
                                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
                            }
                            outFiles.add(outFile)
                        } finally {
                            bmp.recycle()
                        }
                    }
                    completed++
                    onProgress((completed * 100) / totalPages, "${srcFile.name} (p.${pageIdx + 1})")
                }
            }
        } finally {
            renderers.forEach { (_, pfd, renderer) ->
                runCatching { renderer.close() }
                runCatching { pfd.close() }
            }
        }
        return outFiles to folderName
    }

    /**
     * Stage-2 raster fallback for `reduce_size` on PDFs when lossless object-stream compression
     * could not meet targetBytes: streams pages one bitmap at a time so peak RAM stays ~12 MB
     * regardless of total page count, then repacks via Rust `to_pdf`.
     */
    fun rasterReducePdfFallback(
        inputPdf: File,
        targetBytes: Long,
        workDir: File,
        outputDir: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val qualities = listOf(82, 65, 48, 32, 20)
        val attemptDir = File(workDir, "pdf_raster_attempts").apply { mkdirs() }
        val jpgsByQuality = qualities.associateWith { ArrayList<String>() }
        val pfd = ParcelFileDescriptor.open(inputPdf, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            PdfRenderer(pfd).use { renderer ->
                val count = renderer.pageCount
                if (count <= 0) {
                    throw IllegalStateException("PDF contained 0 pages")
                }
                for (i in 0 until count) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    var bmp: Bitmap? = null
                    try {
                        renderer.openPage(i).use { page ->
                            val scale = min(1.5f, 1240f / page.width.coerceAtLeast(1))
                            val w = (page.width * scale).roundToInt().coerceIn(180, 1400)
                            val h = (page.height * scale).roundToInt().coerceIn(180, 2000)
                            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                                Canvas(it).drawColor(Color.WHITE)
                                page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            }
                        }
                        val rendered = bmp!!
                        for (q in qualities) {
                            val scaleDown = if (q <= 32) 0.72f else 1.0f
                            val scaled = if (scaleDown < 0.99f) {
                                Bitmap.createScaledBitmap(
                                    rendered,
                                    (rendered.width * scaleDown).roundToInt().coerceAtLeast(100),
                                    (rendered.height * scaleDown).roundToInt().coerceAtLeast(100),
                                    true
                                )
                            } else {
                                rendered
                            }
                            val jpgFile = File(attemptDir, "q${q}_p${i}.jpg")
                            jpgFile.outputStream().use { fos ->
                                scaled.compress(Bitmap.CompressFormat.JPEG, q, fos)
                            }
                            if (scaled !== rendered) scaled.recycle()
                            jpgsByQuality.getValue(q).add(jpgFile.absolutePath)
                        }
                    } finally {
                        bmp?.recycle()
                    }
                    onProgress(((i + 1) * 55) / count, "Rendering page ${i + 1}/$count")
                }
            }

            var bestPdf: File? = null
            for ((idx, q) in qualities.withIndex()) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val jpgPaths = jpgsByQuality.getValue(q)
                val subOutDir = File(attemptDir, "out_$q").apply { mkdirs() }
                val res = runMobileConversion(
                    actionId = "to_pdf",
                    inputPaths = jpgPaths,
                    outputDir = subOutDir.absolutePath,
                    options = MobileConversionOptions(null, null, null, null, null),
                    callback = object : ConversionProgressCallback {
                        override fun onProgress(percent: UByte, currentItem: String) {}
                        override fun isCancelled(): Boolean = isCancelled()
                    }
                )
                val built = res.outputPaths.firstOrNull()?.let { File(it) }
                if (built != null && built.exists()) {
                    if (bestPdf == null || built.length() < bestPdf.length()) {
                        bestPdf = built
                    }
                    onProgress(60 + ((idx + 1) * 35) / qualities.size, "Compressing PDF (Q$q)")
                    if (built.length() <= targetBytes) {
                        break
                    }
                }
            }

            val chosen = bestPdf ?: throw IllegalStateException("Failed to repackage PDF")
            val finalOut = File(outputDir, "${inputPdf.nameWithoutExtension}_reduced.pdf")
            chosen.copyTo(finalOut, overwrite = true)
            onProgress(100, finalOut.name)
            return finalOut
        } finally {
            runCatching { pfd.close() }
        }
    }

    fun videoToGifNative(
        inputVideo: File,
        outputDir: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val retriever = MediaMetadataRetriever()
        val frames = ArrayList<ByteArray>()
        var targetW = 0
        var targetH = 0
        try {
            retriever.setDataSource(inputVideo.absolutePath)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(500L) ?: 3000L

            val maxSamples = 36
            val stepMs = (durationMs / maxSamples).coerceAtLeast(120L)
            val timestamps = ArrayList<Long>()
            var t = 0L
            while (t < durationMs && timestamps.size < maxSamples) {
                timestamps.add(t)
                t += stepMs
            }
            if (timestamps.isEmpty()) timestamps.add(0L)

            val delayCs = ((stepMs / 10L).coerceIn(4L, 40L)).toUShort()
            for ((idx, tsMs) in timestamps.withIndex()) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                val raw = retriever.getFrameAtTime(
                    tsMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST
                ) ?: continue

                if (targetW == 0 || targetH == 0) {
                    val maxDim = 420f
                    val ratio = min(1f, maxDim / maxOf(raw.width, raw.height).coerceAtLeast(1))
                    targetW = ((raw.width * ratio).roundToInt() and 0xFFFE).coerceAtLeast(32)
                    targetH = ((raw.height * ratio).roundToInt() and 0xFFFE).coerceAtLeast(32)
                }
                val scaled = if (raw.width != targetW || raw.height != targetH) {
                    Bitmap.createScaledBitmap(raw, targetW, targetH, true).also { raw.recycle() }
                } else {
                    raw
                }
                val pixels = IntArray(targetW * targetH)
                scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
                scaled.recycle()

                val rgba = ByteArray(pixels.size * 4)
                var outIdx = 0
                for (px in pixels) {
                    rgba[outIdx++] = ((px shr 16) and 0xFF).toByte()
                    rgba[outIdx++] = ((px shr 8) and 0xFF).toByte()
                    rgba[outIdx++] = (px and 0xFF).toByte()
                    rgba[outIdx++] = ((px ushr 24) and 0xFF).toByte()
                }
                frames.add(rgba)
                onProgress(((idx + 1) * 55) / timestamps.size, "Sampling frame ${idx + 1}/${timestamps.size}")
            }

            if (frames.isEmpty()) {
                throw IllegalStateException("Could not read frames from ${inputVideo.name}")
            }

            val outFile = File(outputDir, "${inputVideo.nameWithoutExtension}.gif")
            encodeRgbaFramesToGif(
                framesRgba = frames,
                width = targetW.toUInt(),
                height = targetH.toUInt(),
                frameDelayCs = delayCs,
                outputPath = outFile.absolutePath,
                callback = object : ConversionProgressCallback {
                    override fun onProgress(percent: UByte, currentItem: String) {
                        val p = 55 + ((percent.toInt() * 45) / 100)
                        onProgress(p, currentItem)
                    }
                    override fun isCancelled(): Boolean = isCancelled()
                }
            )
            return outFile
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun extractAudioToM4aNative(
        inputFile: File,
        outputDir: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val extractor = MediaExtractor()
        extractor.setDataSource(inputFile.absolutePath)
        try {
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                throw IllegalStateException("No audio stream found in ${inputFile.name}")
            }

            val srcMime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val outFile = File(outputDir, "${inputFile.nameWithoutExtension}.m4a")
            if (srcMime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                remuxSingleAudioTrackToMp4(
                    extractor = extractor,
                    trackIndex = audioTrackIndex,
                    trackFormat = audioFormat,
                    outFile = outFile,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            } else {
                transcodeAudioToAacM4a(
                    extractor = extractor,
                    trackIndex = audioTrackIndex,
                    srcFormat = audioFormat,
                    outFile = outFile,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }
            return outFile
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun remuxSingleAudioTrackToMp4(
        extractor: MediaExtractor,
        trackIndex: Int,
        trackFormat: MediaFormat,
        outFile: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ) {
        extractor.selectTrack(trackIndex)
        val durationUs = trackFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            val outTrack = muxer.addTrack(trackFormat)
            muxer.start()
            muxerStarted = true
            val bufSize = trackFormat.getIntOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
            val buffer = ByteBuffer.allocate(bufSize.coerceAtLeast(64 * 1024))
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (isCancelled()) throw InterruptedException("Cancelled")
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = extractor.sampleTime
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                muxer.writeSampleData(outTrack, buffer, info)
                if (durationUs > 0L) {
                    val pct = ((info.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(1, 99)
                    onProgress(pct, outFile.name)
                }
                extractor.advance()
            }
            onProgress(100, outFile.name)
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun transcodeAudioToAacM4a(
        extractor: MediaExtractor,
        trackIndex: Int,
        srcFormat: MediaFormat,
        outFile: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ) {
        extractor.selectTrack(trackIndex)
        val srcMime = srcFormat.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalStateException("Missing audio MIME type")
        val durationUs = srcFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)
        val sampleRate = srcFormat.getIntOrDefault(MediaFormat.KEY_SAMPLE_RATE, 44_100)
        val channels = srcFormat.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2).coerceIn(1, 2)

        val decoder = MediaCodec.createDecoderByType(srcMime)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }

        var muxerStarted = false
        var outTrack = -1
        try {
            decoder.configure(srcFormat, null, null, 0)
            decoder.start()
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decInputDone = false
            var decOutputDone = false
            var encInputDone = false
            var encOutputDone = false

            while (!encOutputDone) {
                if (isCancelled()) throw InterruptedException("Cancelled")

                if (!decInputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decInputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decOutputDone && !encInputDone) {
                    val decOutIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                    if (decOutIdx >= 0) {
                        val decOutBuf = decoder.getOutputBuffer(decOutIdx)
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decInfo.size > 0 && decOutBuf != null) {
                            decOutBuf.position(decInfo.offset)
                            decOutBuf.limit(decInfo.offset + decInfo.size)
                            while (decOutBuf.hasRemaining()) {
                                val encInIdx = encoder.dequeueInputBuffer(10_000)
                                if (encInIdx >= 0) {
                                    val encInBuf = encoder.getInputBuffer(encInIdx)!!
                                    encInBuf.clear()
                                    val copyLen = min(decOutBuf.remaining(), encInBuf.remaining())
                                    val slice = decOutBuf.slice().apply { limit(copyLen) }
                                    encInBuf.put(slice)
                                    decOutBuf.position(decOutBuf.position() + copyLen)
                                    encoder.queueInputBuffer(encInIdx, 0, copyLen, decInfo.presentationTimeUs, 0)
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(decOutIdx, false)
                        if (isEos) {
                            decOutputDone = true
                            val encInIdx = encoder.dequeueInputBuffer(10_000)
                            if (encInIdx >= 0) {
                                encoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                encInputDone = true
                            }
                        }
                    }
                } else if (decOutputDone && !encInputDone) {
                    val encInIdx = encoder.dequeueInputBuffer(10_000)
                    if (encInIdx >= 0) {
                        encoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        encInputDone = true
                    }
                }

                val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 10_000)
                when {
                    encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            outTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    encOutIdx >= 0 -> {
                        val encOutBuf = encoder.getOutputBuffer(encOutIdx)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            encInfo.size > 0 && encOutBuf != null && muxerStarted
                        ) {
                            encOutBuf.position(encInfo.offset)
                            encOutBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(outTrack, encOutBuf, encInfo)
                            if (durationUs > 0L) {
                                val pct = ((encInfo.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(1, 99)
                                onProgress(pct, outFile.name)
                            }
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encOutputDone = true
                        }
                    }
                }
            }
            onProgress(100, outFile.name)
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    fun decodeAudioToWavNative(
        inputFile: File,
        outputDir: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val extractor = MediaExtractor()
        extractor.setDataSource(inputFile.absolutePath)
        var trackIdx = -1
        var srcFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                trackIdx = i
                srcFormat = fmt
                break
            }
        }
        if (trackIdx < 0 || srcFormat == null) {
            extractor.release()
            throw IllegalStateException("No audio stream found in ${inputFile.name}")
        }

        extractor.selectTrack(trackIdx)
        val mime = srcFormat.getString(MediaFormat.KEY_MIME)!!
        val durationUs = srcFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)
        var sampleRate = srcFormat.getIntOrDefault(MediaFormat.KEY_SAMPLE_RATE, 44_100)
        var channels = srcFormat.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2)

        val outFile = File(outputDir, "${inputFile.nameWithoutExtension}.wav")
        val decoder = MediaCodec.createDecoderByType(mime)
        val raf = RandomAccessFile(outFile, "rw")
        try {
            raf.setLength(0)
            raf.write(ByteArray(44))

            decoder.configure(srcFormat, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var totalPcmBytes = 0L

            while (!outputDone) {
                if (isCancelled()) throw InterruptedException("Cancelled")

                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        sampleRate = outFmt.getIntOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channels = outFmt.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channels)
                    }
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (info.size > 0 && outBuf != null) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            raf.write(chunk)
                            totalPcmBytes += chunk.size
                            if (durationUs > 0L) {
                                val pct = ((info.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(1, 99)
                                onProgress(pct, outFile.name)
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            writeWavHeader(raf, totalPcmBytes, sampleRate, channels, 16)
            onProgress(100, outFile.name)
            return outFile
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { extractor.release() }
            runCatching { raf.close() }
        }
    }

    private fun writeWavHeader(
        raf: RandomAccessFile,
        pcmDataLen: Long,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int
    ) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((pcmDataLen + 36L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmDataLen.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        raf.seek(0)
        raf.write(header.array())
    }

    /**
     * Hardware-accelerated video compressor: scales >1280p down to max 1280px (preserving aspect ratio
     * & rotation), re-encodes video track to ~1.8 Mbps H.264 MP4, and remuxes AAC audio stream.
     */
    fun compressVideoNative(
        inputVideo: File,
        outputDir: File,
        onProgress: (percent: Int, label: String) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val extractor = MediaExtractor()
        extractor.setDataSource(inputVideo.absolutePath)

        var videoTrackIdx = -1
        var audioTrackIdx = -1
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null

        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (videoTrackIdx < 0 && mime.startsWith("video/")) {
                videoTrackIdx = i
                videoFormat = fmt
            } else if (audioTrackIdx < 0 && mime.startsWith("audio/")) {
                audioTrackIdx = i
                audioFormat = fmt
            }
        }
        if (videoTrackIdx < 0 || videoFormat == null) {
            extractor.release()
            throw IllegalStateException("No video stream found in ${inputVideo.name}")
        }

        val srcW = videoFormat.getIntOrDefault(MediaFormat.KEY_WIDTH, 1280).coerceAtLeast(16)
        val srcH = videoFormat.getIntOrDefault(MediaFormat.KEY_HEIGHT, 720).coerceAtLeast(16)
        val rotation = videoFormat.getIntOrDefault("rotation-degrees", 0)
        val durationUs = videoFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)

        val maxDim = 1280f
        val scale = min(1f, maxDim / maxOf(srcW, srcH))
        val outW = ((srcW * scale).roundToInt() and 0xFFF0).coerceAtLeast(64)
        val outH = ((srcH * scale).roundToInt() and 0xFFF0).coerceAtLeast(64)
        val targetBitrate = (outW.toLong() * outH.toLong() * 2L).coerceIn(600_000L, 2_200_000L).toInt()

        val outFile = File(outputDir, "${inputVideo.nameWithoutExtension}_compressed.mp4")
        val videoMime = MediaFormat.MIMETYPE_VIDEO_AVC
        val encFormat = MediaFormat.createVideoFormat(videoMime, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, videoFormat.getIntOrDefault(MediaFormat.KEY_FRAME_RATE, 30).coerceIn(15, 60))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val srcMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
        val decoder = MediaCodec.createDecoderByType(srcMime)
        val encoder = MediaCodec.createEncoderByType(videoMime)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            if (rotation != 0) setOrientationHint(rotation)
        }

        val passthroughAudioFormat = audioFormat?.takeIf {
            audioTrackIdx >= 0 && it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
        }

        var eglInputSurface: CodecInputSurface? = null
        var glDecoderOutput: CodecOutputSurface? = null
        var muxerStarted = false
        var muxerVideoTrack = -1
        var muxerAudioTrack = -1

        try {
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            eglInputSurface = CodecInputSurface(encoder.createInputSurface())
            eglInputSurface.makeCurrent()
            glDecoderOutput = CodecOutputSurface()
            decoder.configure(videoFormat, glDecoderOutput.surface, null, 0)
            encoder.start()
            decoder.start()

            extractor.selectTrack(videoTrackIdx)
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decInputDone = false
            var decOutputDone = false
            var encOutputDone = false

            while (!encOutputDone) {
                if (isCancelled()) throw InterruptedException("Cancelled")

                if (!decInputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decInputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decOutputDone) {
                    val decOutIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                    if (decOutIdx >= 0) {
                        val doRender = decInfo.size > 0
                        decoder.releaseOutputBuffer(decOutIdx, doRender)
                        if (doRender) {
                            glDecoderOutput.awaitNewImage()
                            glDecoderOutput.drawImage()
                            eglInputSurface.setPresentationTime(decInfo.presentationTimeUs * 1000L)
                            eglInputSurface.swapBuffers()
                        }
                        if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decOutputDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                while (true) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 5_000)
                    if (encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (passthroughAudioFormat != null) {
                                muxerAudioTrack = muxer.addTrack(passthroughAudioFormat)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        val encOutBuf = encoder.getOutputBuffer(encOutIdx)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            encInfo.size > 0 && encOutBuf != null && muxerStarted
                        ) {
                            encOutBuf.position(encInfo.offset)
                            encOutBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerVideoTrack, encOutBuf, encInfo)
                            if (durationUs > 0L) {
                                val maxPct = if (passthroughAudioFormat != null) 90 else 99
                                val pct = ((encInfo.presentationTimeUs * maxPct) / durationUs).toInt().coerceIn(1, maxPct)
                                onProgress(pct, outFile.name)
                            }
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encOutputDone = true
                            break
                        }
                    }
                }
            }

            if (passthroughAudioFormat != null && muxerStarted && muxerAudioTrack >= 0) {
                extractor.unselectTrack(videoTrackIdx)
                extractor.selectTrack(audioTrackIdx)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val maxBuf = passthroughAudioFormat.getIntOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
                val audioBuf = ByteBuffer.allocate(maxBuf.coerceAtLeast(64 * 1024))
                val audioInfo = MediaCodec.BufferInfo()
                while (true) {
                    if (isCancelled()) throw InterruptedException("Cancelled")
                    audioInfo.offset = 0
                    audioInfo.size = extractor.readSampleData(audioBuf, 0)
                    if (audioInfo.size < 0) break
                    audioInfo.presentationTimeUs = extractor.sampleTime
                    audioInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    extractor.advance()
                }
            }
            onProgress(100, outFile.name)
            return outFile
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { glDecoderOutput?.release() }
            runCatching { eglInputSurface?.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { extractor.release() }
        }
    }

    private fun MediaFormat.getIntOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(default) else default

    private fun MediaFormat.getLongOrDefault(key: String, default: Long): Long =
        if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(default) else default

    /** Minimal EGL14 context wrapper for the MediaCodec encoder input Surface. */
    private class CodecInputSurface(private var surface: Surface?) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1)
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0)
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfAttribs, 0)
        }

        fun makeCurrent() {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        }

        fun setPresentationTime(nsecs: Long) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
        }

        fun swapBuffers() {
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
            surface?.release()
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            surface = null
        }
    }

    /** Minimal OpenGL ES 2.0 SurfaceTexture renderer drawing decoded OES frames onto encoder surface. */
    private class CodecOutputSurface : SurfaceTexture.OnFrameAvailableListener {
        private val frameSync = Object()
        private var frameAvailable = false
        private val textureId: Int
        private val surfaceTexture: SurfaceTexture
        val surface: Surface
        private val program: Int
        private val mvpHandle: Int
        private val stMatrixHandle: Int
        private val posHandle: Int
        private val texHandle: Int
        private val stMatrix = FloatArray(16)
        private val mvpMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
        private val quadVertices: FloatBuffer

        init {
            val vertData = floatArrayOf(
                -1f, -1f, 0f, 0f, 0f,
                1f, -1f, 0f, 1f, 0f,
                -1f, 1f, 0f, 0f, 1f,
                1f, 1f, 0f, 1f, 1f
            )
            quadVertices = ByteBuffer.allocateDirect(vertData.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(vertData); position(0) }

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            surfaceTexture = SurfaceTexture(textureId).apply { setOnFrameAvailableListener(this@CodecOutputSurface) }
            surface = Surface(surfaceTexture)

            val vs = """
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                varying vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """.trimIndent()
            val fs = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTextureCoord);
                }
            """.trimIndent()

            val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs)
            val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
            program = GLES20.glCreateProgram().also {
                GLES20.glAttachShader(it, vShader)
                GLES20.glAttachShader(it, fShader)
                GLES20.glLinkProgram(it)
            }
            posHandle = GLES20.glGetAttribLocation(program, "aPosition")
            texHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            mvpHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
            stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameSync) {
                frameAvailable = true
                frameSync.notifyAll()
            }
        }

        fun awaitNewImage() {
            synchronized(frameSync) {
                val deadline = System.currentTimeMillis() + 2_500L
                while (!frameAvailable) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) throw IllegalStateException("Timed out waiting for decoded video frame")
                    frameSync.wait(waitMs)
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
        }

        fun drawImage() {
            surfaceTexture.getTransformMatrix(stMatrix)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            quadVertices.position(0)
            GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, 20, quadVertices)
            GLES20.glEnableVertexAttribArray(posHandle)
            quadVertices.position(3)
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 20, quadVertices)
            GLES20.glEnableVertexAttribArray(texHandle)
            GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun release() {
            surface.release()
            surfaceTexture.release()
            GLES20.glDeleteProgram(program)
        }

        private fun compileShader(type: Int, src: String): Int =
            GLES20.glCreateShader(type).also {
                GLES20.glShaderSource(it, src)
                GLES20.glCompileShader(it)
            }
    }
}
