package app.decimen.receive

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import app.decimen.R
import app.decimen.core.Format
import app.decimen.core.LTDecoder
import app.decimen.core.Progress
import app.decimen.core.Protocol
import app.decimen.core.Protocol.FrameHeader
import app.decimen.core.Protocol.OpticalFile
import app.decimen.core.Protocol.fnv1a
import app.decimen.core.Protocol.parseFrame
import app.decimen.core.Protocol.streamIdentity
import app.decimen.core.Snippet
import app.decimen.databinding.FragmentReceiveBinding
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverFragment : Fragment() {

    private var _binding: FragmentReceiveBinding? = null
    private val b get() = _binding!!

    private val mainExecutor get() = ContextCompat.getMainExecutor(requireContext())
    private val analyzeExecutor = Executors.newSingleThreadExecutor()
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private var cameraBound = false
    @Volatile
    private var done = false
    @Volatile
    private var decoder: LTDecoder? = null
    private var streamKey = ""
    private var startTs = 0L
    private var decodeCount = 0
    private var totalSeconds = 0.0

    private val busy = AtomicBoolean(false)

    // zxing-cpp native reader — the same C++ engine the web build drives via
    // WASM, ~10× faster than ZXing Java. read(ImageProxy) consumes CameraX
    // frames directly, and Result.getBytes() hands back the raw QR payload, so
    // no manual YUV extraction and no charset round-trip are needed.
    private val zxReader = zxingcpp.BarcodeReader().apply {
        options = zxingcpp.BarcodeReader.Options().apply {
            formats = setOf(zxingcpp.BarcodeReader.Format.QR_CODE)
            tryHarder = true
            tryRotate = false
            tryInvert = false
            tryDownscale = false
        }
    }

    // Timestamps of successful QR recognitions, for the live decode-rate line.
    private val decodeTimes = ArrayDeque<Long>()
    private var lastRateUpdate = 0L

    private val noSignalHandler = Handler(Looper.getMainLooper())
    private var noSignalShown = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) start() else {
                b.startBtn.isEnabled = true
                b.startBtn.text = "需要摄像头权限"
            }
        }

    private val saveLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
            if (uri != null) writeReceived(uri)
        }

    private val videoPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) startVideoScan(uri)
        }

    private var pendingFile: OpticalFile? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentReceiveBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        b.startBtn.setOnClickListener { requestCamera() }
        b.importVideoBtn.setOnClickListener { videoPickerLauncher.launch(arrayOf("video/*")) }
        b.videoScanCancel.setOnClickListener { stopVideoScan(); resetToIdle() }
        b.resultSave.setOnClickListener { pendingFile?.let { launchSave(it) } }
        b.resultAgain.setOnClickListener {
            resetToIdle()
            requestCamera()
        }
        b.noSignalClose.setOnClickListener { hideNoSignal() }
        updateNoSignalBody()
    }

    override fun onDestroyView() {
        stopVideoScan()
        teardownCamera()
        noSignalHandler.removeCallbacksAndMessages(null)
        uiHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        super.onDestroy()
        analyzeExecutor.shutdownNow()
        ioExecutor.shutdownNow()
    }

    private fun requestCamera() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            start()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ------------------------------------------------------------- camera

    private fun start() {
        if (cameraBound) return
        b.startBtn.isEnabled = false
        b.startBtn.text = "启动中…"
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(b.preview.surfaceProvider)

                // 1280×720 with the zxing-cpp decoder: it keeps up with the full
                // camera rate, so we can afford full resolution — which is what
                // lets small or distant QRs decode at all.
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analyzeExecutor) { image -> analyze(image) }

                provider.unbindAll()
                provider.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                cameraBound = true
                onCameraRunning()
            } catch (e: Exception) {
                onCameraError(e.message ?: "无法启动摄像头。")
            }
        }, mainExecutor)
    }

    private fun onCameraRunning() {
        b.idleOverlay.visibility = View.GONE
        b.preview.visibility = View.VISIBLE
        b.scanOverlay.visibility = View.VISIBLE
        b.progressPanel.visibility = View.GONE
        b.resultPanel.visibility = View.GONE
        b.cameraStatus.text = "扫描中…"
        b.decodeRate.text = "识别 0.0 帧/秒"
        decodeTimes.clear()
        lastRateUpdate = 0L
        done = false
        decodeCount = 0
        noSignalShown = false
        noSignalHandler.removeCallbacksAndMessages(null)
        noSignalHandler.postDelayed({ showNoSignalIfIdle() }, 8000)
    }

    private fun onCameraError(message: String) {
        b.startBtn.isEnabled = true
        b.startBtn.text = "重试"
        b.cameraStatus.text = message
    }

    private fun teardownCamera() {
        if (cameraBound) {
            val future = ProcessCameraProvider.getInstance(requireContext())
            future.addListener({
                future.get().unbindAll()
            }, mainExecutor)
            cameraBound = false
        }
    }

    // -------------------------------------------------------------- decode

    private fun analyze(image: ImageProxy) {
        if (done || !busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        try {
            framesAnalyzed++
            val results = zxReader.read(image)
            if (results.isNotEmpty()) {
                val bytes = results[0].bytes
                if (bytes != null && bytes.isNotEmpty()) {
                    recordDecode()
                    handleDecoded(bytes)
                }
            }
            maybeLogDiagnostics()
        } catch (_: Exception) {
            // not a QR frame this time
        } finally {
            busy.set(false)
            image.close()
        }
    }

    private var framesAnalyzed = 0
    private var framesSkipped = 0
    private var lastDiagLog = 0L

    /** Log a heartbeat every ~2s so a USB-connected `adb logcat -s Decimen`
     *  can tell whether frames are reaching the decoder at all. */
    private fun maybeLogDiagnostics() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDiagLog < 2000) return
        lastDiagLog = now
        android.util.Log.d(
            "Decimen",
            "analyzed=$framesAnalyzed decodedWindow=${decodeTimes.size} " +
                "rate=${"%.1f".format(decodeTimes.size / 2.0)} readMs=${zxReader.lastReadTime}",
        )
    }

    // ------------------------------------------------------- video import

    @Volatile
    private var videoScanActive = false
    // One dedicated reader for video import — decode is inlined in the MediaCodec
    // loop now (zxing-cpp is fast at ~5ms/frame, so the 2-thread pool +
    // semaphore it had was just overhead). MediaCodec output is the actual
    // bottleneck (usually ≤120fps), so inlining is strictly faster.
    private val videoReader = zxingcpp.BarcodeReader().apply {
        options = zxingcpp.BarcodeReader.Options().apply {
            formats = setOf(zxingcpp.BarcodeReader.Format.QR_CODE)
            tryHarder = false
            tryRotate = false
            tryInvert = false
            tryDownscale = false
        }
    }

    /** Decode a previously exported QR video by feeding every codec-decoded
     *  frame into the QR→fountain pipeline. Lets a receiver rebuild the file
     *  from a recording of the sender's screen, no live camera needed. */
    private fun startVideoScan(uri: Uri) {
        stopVideoScan()
        done = false
        decoder = null
        streamKey = ""
        b.idleOverlay.visibility = View.GONE
        b.preview.visibility = View.GONE
        b.scanOverlay.visibility = View.GONE
        b.progressPanel.visibility = View.GONE
        b.resultPanel.visibility = View.GONE
        b.videoScanOverlay.visibility = View.VISIBLE
        b.videoScanStatus.text = "正在解析二维码视频…"
        b.progressBar.progress = 0
        videoScanActive = true
        ioExecutor.execute { decodeVideoFile(uri) }
    }

    private fun decodeVideoFile(uri: Uri) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(requireContext(), uri, null)
            var track = -1
            for (i in 0 until extractor.trackCount) {
                if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    track = i
                    break
                }
            }
            if (track < 0) throw IllegalStateException("该视频没有视频轨道。")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("未知视频格式。")
            // No output surface: the decoder hands back YUV images via
            // getOutputImage(), whose layout is consistent across devices. (An
            // ImageReader surface fights device-specific buffer formats — this
            // emulator's decoder renders RGB_565, others render RGBA or YUV.)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var sawInputEOS = false
            var sawOutputEOS = false
            var framesDecoded = 0
            var framesAttempted = 0
            var lastProgressUpdate = 0L
            var lastImageDiag = ""
            var colorFormat = 0
            var outW = 0
            var outH = 0
            // Progress ticker — fires even when no frames are decoding, so the
            // user can tell whether the import is actually running (previously
            // a stuck pipeline showed nothing until it gave up).
            fun maybeUpdateProgress() {
                val now = SystemClock.elapsedRealtime()
                if (now - lastProgressUpdate < 500) return
                lastProgressUpdate = now
                val f = framesAttempted
                val d = framesDecoded
                val distinct = decoder?.framesNew ?: 0
                val solved = decoder?.solvedCount ?: 0
                val diag = if (lastImageDiag.isNotEmpty()) " · 格式 $lastImageDiag" else ""
                uiHandler.post {
                    if (videoScanActive && !done) {
                        b.videoScanStatus.text =
                            "已尝试 $f 帧 · 解码 $d · 已收 $distinct 不同帧 · 解出 $solved 块$diag"
                    }
                }
            }
            // Initial progress so the user sees the text as soon as the import
            // starts (otherwise nothing updates until the first frame is
            // decoded, which if decode is broken means forever).
            maybeUpdateProgress()
            while (!sawOutputEOS && videoScanActive && !done) {
                if (!sawInputEOS) {
                    val inIndex = codec.dequeueInputBuffer(10000)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex) ?: continue
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEOS = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 1000)
                if (outIndex >= 0) {
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = codec.outputFormat
                        colorFormat = try {
                            of.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                        } catch (_: Exception) {
                            0
                        }
                        outW = try { of.getInteger(MediaFormat.KEY_WIDTH) } catch (_: Exception) { 0 }
                        outH = try { of.getInteger(MediaFormat.KEY_HEIGHT) } catch (_: Exception) { 0 }
                        continue
                    }
                    framesAttempted++
                    var bmp: Bitmap? = null
                    // Primary: getOutputImage + plane read.
                    try {
                        val image = codec.getOutputImage(outIndex)
                        if (image != null) {
                            val img = image
                            val diag = try {
                                "format=${img.format} planes=${img.planes.size} " +
                                    "ps=${img.planes.firstOrNull()?.pixelStride} " +
                                    "rs=${img.planes.firstOrNull()?.rowStride}"
                            } catch (_: Exception) {
                                "planes?" + "format=${img.format}"
                            }
                            try {
                                bmp = imageToBitmap(img)
                                if (bmp == null) {
                                    lastImageDiag = diag
                                    android.util.Log.d("Decimen", "video frame rejected: $diag")
                                }
                            } catch (e: Exception) {
                                lastImageDiag = "err=${e.javaClass.simpleName} $diag"
                                android.util.Log.d("Decimen", "video frame convert error: $diag")
                            } finally {
                                img.close()
                            }
                        }
                    } catch (_: Exception) {
                    }
                    // Fallback: raw output buffer interpreted by color format —
                    // getOutputImage's planes can be unreadable on some hardware
                    // decoders (the "格式 ?" symptom), but the raw YUV bytes are
                    // always there. For any YUV420 layout the Y plane is the
                    // first w*h bytes.
                    if (bmp == null && colorFormat != 0 && outW > 0 && outH > 0) {
                        try {
                            val buf = codec.getOutputBuffer(outIndex)
                            if (buf != null) {
                                bmp = rawBufferToBitmap(buf, outW, outH, colorFormat)
                                if (bmp != null && lastImageDiag.isNotEmpty()) {
                                    lastImageDiag = "rawOK format=$colorFormat"
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (bmp != null) {
                        framesDecoded++
                        val results = videoReader.read(bmp, Rect(0, 0, bmp.width, bmp.height), 0)
                        if (results.isNotEmpty()) {
                            val bytes = results[0].bytes
                            if (bytes != null && bytes.isNotEmpty()) {
                                recordDecode()
                                handleDecoded(bytes)
                            }
                        }
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEOS = true
                    maybeUpdateProgress()
                }
            }
            // Video ran to its end but the fountain never completed. Run this
            // check as a pool-like final sweep so the UI shows the status even
            // if the last few decodes race with the completion check.
            if (sawOutputEOS) {
                uiHandler.post {
                    if (videoScanActive && !done) {
                        val k = decoder?.k ?: 0
                        val solved = decoder?.solvedCount ?: 0
                        b.videoScanStatus.text =
                            "视频已播完（解出 $solved/$k 块），但帧数不足以还原。" +
                                "请重新录制更长时间（录到自动停止）后再导入。"
                    }
                }
            }
        } catch (e: Exception) {
            uiHandler.post {
                if (videoScanActive && !done) {
                    b.videoScanStatus.text = "解析失败：${e.message ?: "未知错误"}"
                }
            }
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }

    /** Interpret a raw decoder output buffer as a bitmap, by color format.
     *  Falls back to this when getOutputImage()'s planes are unreadable (the
     *  "格式 ?" symptom on some hardware decoders). For every YUV420 layout
     *  (planar / semiplanar / flexible) the Y plane is the first w*h bytes, so
     *  QR recognition only needs those bytes as grayscale. RGB_565 / RGBA are
     *  handled explicitly. */
    private fun rawBufferToBitmap(buf: ByteBuffer, w: Int, h: Int, colorFormat: Int): Bitmap? {
        try {
            if (w < 10 || h < 10) return null
            val available = buf.remaining()
            val pixels = IntArray(w * h)
            when (colorFormat) {
                // YUV420 variants — Y plane first.
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                -> {
                    if (available < w * h) return null
                    for (i in 0 until w * h) {
                        val v = buf.get(i).toInt() and 0xff
                        pixels[i] = 0xff000000.toInt() or (v shl 16) or (v shl 8) or v
                    }
                }
                // RGB_565 — 2 bytes per pixel, little-endian (value 4 =
                // PixelFormat.RGB_565; no MediaCodecInfo constant for it).
                4 -> {
                    if (available < w * h * 2) return null
                    for (i in 0 until w * h) {
                        val lo = buf.get(2 * i).toInt() and 0xff
                        val hi = buf.get(2 * i + 1).toInt() and 0xff
                        val s = lo or (hi shl 8)
                        val rr = ((s ushr 11) and 0x1f) shl 3
                        val gg = ((s ushr 5) and 0x3f) shl 2
                        val bb = (s and 0x1f) shl 3
                        pixels[i] = 0xff000000.toInt() or (rr shl 16) or (gg shl 8) or bb
                    }
                }
                // RGBA_8888 — 4 bytes per pixel.
                MediaCodecInfo.CodecCapabilities.COLOR_FormatRGBAFlexible -> {
                    if (available < w * h * 4) return null
                    for (i in 0 until w * h) {
                        val idx = 4 * i
                        val al = buf.get(idx).toInt() and 0xff
                        val rr = buf.get(idx + 1).toInt() and 0xff
                        val gg = buf.get(idx + 2).toInt() and 0xff
                        val bb = buf.get(idx + 3).toInt() and 0xff
                        pixels[i] = (al shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                }
                else -> return null
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            return null
        }
    }

    /** ARGB bitmap from a decoded Image. Dispatches on plane count / pixel
     *  stride so YUV_420_888 (Y-plane fast read), RGBA_8888 and RGB_565 (the
     *  format some hardware decoders produce) are all handled — this was the
     *  silent "frames all dropped" bug on the real device (RGB_565 was not
     *  covered before, imageToBitmap returned null for every frame). */
    private fun imageToBitmap(image: Image): Bitmap? {
        try {
            val w = image.width
            val h = image.height
            if (w < 10 || h < 10) return null
            val pixels = IntArray(w * h)
            val planes = image.planes
            if (planes.size == 3) {
                // YUV_420_888: Y-plane as grayscale (brightness is the only
                // thing QR recognition cares about). Bulk-copy the Y plane into
                // a local byte[] once (1 JNI get vs per-pixel get) — the per
                // pixel ByteBuffer.get was ~518k JNI calls per 720p frame and
                // dominated video-import decode time.
                val plane = planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val buf = plane.buffer ?: return null
                buf.rewind()
                if ((h - 1) * rowStride + w * pixelStride > buf.limit()) return null
                if (pixelStride == 1) {
                    val y = ByteArray(h * rowStride)
                    buf.get(y)
                    for (r in 0 until h) {
                        val base = r * rowStride
                        val off = r * w
                        for (c in 0 until w) {
                            val v = y[base + c].toInt() and 0xff
                            pixels[off + c] = 0xff000000.toInt() or (v shl 16) or (v shl 8) or v
                        }
                    }
                } else {
                    // pixelStride > 1 (rare): copy just the used bytes per row.
                    val row = ByteArray(w)
                    for (r in 0 until h) {
                        buf.position(r * rowStride)
                        buf.get(row)
                        val off = r * w
                        for (c in 0 until w) {
                            val v = row[c].toInt() and 0xff
                            pixels[off + c] = 0xff000000.toInt() or (v shl 16) or (v shl 8) or v
                        }
                    }
                }
            } else if (planes.size == 1) {
                val plane = planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val buf = plane.buffer ?: return null
                buf.rewind()
                if ((h - 1) * rowStride + w * pixelStride > buf.limit()) return null
                if (pixelStride == 1) {
                    // 8-bit grayscale (some decoders output a single luma plane).
                    for (r in 0 until h) {
                        val base = r * rowStride
                        val off = r * w
                        for (c in 0 until w) {
                            val v = buf.get(base + c).toInt() and 0xff
                            pixels[off + c] = 0xff000000.toInt() or (v shl 16) or (v shl 8) or v
                        }
                    }
                } else if (pixelStride == 2) {
                    // RGB_565 (pixelStride=2, rowStride may have padding).
                    // Each pixel is 2 bytes, little-endian: lo=R5|G6|B5. Some
                    // hardware decoders add row padding — rowStride handles it.
                    if ((h - 1) * rowStride + w * 2 > buf.limit()) return null
                    for (r in 0 until h) {
                        val rowBase = r * rowStride
                        val off = r * w
                        for (c in 0 until w) {
                            val idx = rowBase + c * 2
                            val lo = buf.get(idx).toInt() and 0xff
                            val hi = buf.get(idx + 1).toInt() and 0xff
                            val s = lo or (hi shl 8)
                            val rr = ((s ushr 11) and 0x1f) shl 3
                            val gg = ((s ushr 5) and 0x3f) shl 2
                            val bb = (s and 0x1f) shl 3
                            pixels[off + c] = 0xff000000.toInt() or (rr shl 16) or (gg shl 8) or bb
                        }
                    }
                } else if (pixelStride == 4) {
                    // RGBA_8888 (pixelStride=4, rowStride may have padding).
                    if ((h - 1) * rowStride + w * 4 > buf.limit()) return null
                    for (r in 0 until h) {
                        val rowBase = r * rowStride
                        val off = r * w
                        for (c in 0 until w) {
                            val idx = rowBase + c * 4
                            val al = buf.get(idx).toInt() and 0xff
                            val rr = buf.get(idx + 1).toInt() and 0xff
                            val gr = buf.get(idx + 2).toInt() and 0xff
                            val bl = buf.get(idx + 3).toInt() and 0xff
                            pixels[off + c] = (al shl 24) or (rr shl 16) or (gr shl 8) or bl
                        }
                    }
                } else {
                    return null
                }
            } else {
                return null
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            return null
        }
    }

    private fun stopVideoScan() {
        videoScanActive = false
        b.videoScanOverlay.visibility = View.GONE
    }

    /** Count this successful recognition in the sliding window and refresh the
     *  live rate line (throttled to every ~500ms). */
    @Synchronized
    private fun recordDecode() {
        val now = SystemClock.elapsedRealtime()
        decodeTimes.addLast(now)
        while (decodeTimes.isNotEmpty() && decodeTimes.first() < now - 2000) {
            decodeTimes.removeFirst()
        }
        if (now - lastRateUpdate > 500) {
            lastRateUpdate = now
            val rate = decodeTimes.size / 2.0
            val distinct = decoder?.framesNew ?: 0
            val solved = decoder?.solvedCount ?: 0
            uiHandler.post {
                if (!done && _binding != null) {
                    b.decodeRate.text =
                        "识别 ${"%.1f".format(rate)} 帧/秒 · 已收 $distinct · 解出 $solved"
                }
            }
        }
    }

    private fun handleDecoded(frameBytes: ByteArray) {
        val parsed = parseFrame(frameBytes) ?: return
        val (header, block) = parsed
        uiHandler.post { processFrame(header, block) }
    }

    private fun processFrame(header: FrameHeader, block: ByteArray) {
        if (done) return
        hideNoSignal()
        val identity = streamIdentity(header)
        if (decoder == null || streamKey != identity) {
            decoder = LTDecoder(header.k, header.blockLen, header.sessionId, header.totalLen)
            streamKey = identity
            startTs = SystemClock.elapsedRealtime()
            b.progressPanel.visibility = View.VISIBLE
            b.cameraStatus.text = "已锁定信号 · K = ${header.k}"
            if (videoScanActive) {
                b.videoScanStatus.text = "已识别到信号 · K = ${header.k} · 正在还原…"
            }
        }
        decoder!!.addFrame(header.seq, block)
        decodeCount++
        updateProgress()

        if (decoder!!.isComplete) {
            val payload = decoder!!.assemble()!!
            totalSeconds = (SystemClock.elapsedRealtime() - startTs) / 1000.0
            val ok = fnv1a(payload) == header.payloadFnv
            finish(payload, ok)
        }
    }

    private var lastProgressUi = 0L
    private fun updateProgress() {
        val d = decoder ?: return
        // Throttle the UI repaint: setText on four TextViews every frame
        // triggers measure+layout and made the scan stutter. Decode keeps
        // running; the numbers just refresh ~5×/s.
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressUi < 200) return
        lastProgressUi = now
        val elapsed = Math.max(0.0, (SystemClock.elapsedRealtime() - startTs) / 1000.0)
        val est = Progress.estimateTransferProgress(d.k, d.framesNew, elapsed, d.solvedCount)
        val percent = (est.fraction * 100).coerceIn(0.0, 99.0)
        b.progressBar.progress = (percent * 10).toInt()
        val shown = if (percent < 10) "%.1f".format(percent) else percent.toInt().toString()
        b.progressPercent.text = "$shown%"
        b.progressFrames.text = "${d.framesNew}/${d.k} 块 · ${d.framesNew} 帧"
        b.progressDetail.text = if (est.etaSeconds != null) {
            "约 ${Progress.formatDuration(est.etaSeconds)} · ${
                if (d.framesNew >= 4) goodputKbs(elapsed) else ""
            }"
        } else {
            if (est.phase == "decoding") "${d.framesNew} 帧 · 解码中" else "正在估算时间…"
        }
        b.progressRate.text = if (d.framesNew >= 4) "${goodputKbs(elapsed)} KB/s" else ""
    }

    private fun goodputKbs(elapsed: Double): String {
        val d = decoder ?: return "0"
        return "%.1f".format(
            d.framesNew * d.blockLen / Progress.expectedFountainOverhead(d.k) / 1024 / Math.max(0.1, elapsed),
        )
    }

    // ------------------------------------------------------------- finish

    private fun finish(payload: ByteArray, hashOk: Boolean) {
        done = true
        stopVideoScan()
        noSignalHandler.removeCallbacksAndMessages(null)
        b.progressBar.progress = 1000
        b.progressPercent.text = "100%"

        ioExecutor.execute {
            try {
                if (!hashOk) throw IllegalArgumentException("光通道校验和不匹配。")
                val file = Protocol.unpackFile(payload)
                if (!Protocol.verifyFile(file)) {
                    throw IllegalArgumentException("恢复的文件未通过 SHA-256 校验。")
                }
                uiHandler.post { showResult(file) }
            } catch (e: Exception) {
                uiHandler.post { showFailure(e.message ?: "传输失败。") }
            }
        }
    }

    private fun showResult(file: OpticalFile) {
        teardownCamera()
        b.preview.visibility = View.GONE
        b.scanOverlay.visibility = View.GONE
        b.progressPanel.visibility = View.GONE
        b.resultPanel.visibility = View.VISIBLE
        b.resultIcon.setImageResource(R.drawable.ic_check)

        val rate = "%.1f".format(payloadKbs(totalSeconds, file))
        val gzipNote = if (file.compression == "gzip") "已 gzip 解压 · " else ""
        if (Snippet.isSnippet(file)) {
            b.resultHeading.text = "收到文本"
            b.resultSummary.text =
                "文本在 ${"%.1f".format(totalSeconds)} 秒内收到 · $rate KB/s · ${gzipNote}SHA-256 校验通过"
            b.resultImage.visibility = View.GONE
            b.resultSave.text = "保存文本"
            pendingFile = file
        } else {
            b.resultHeading.text = "传输完成"
            b.resultSummary.text =
                "${file.name}\n${Format.bytes(file.bytes.size.toLong())} · ${"%.1f".format(totalSeconds)} 秒 · " +
                    "$rate KB/s · ${gzipNote}SHA-256 校验通过"
            pendingFile = file
            if (file.type.startsWith("image/")) {
                val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                val bmp = BitmapFactory.decodeByteArray(file.bytes, 0, file.bytes.size, options)
                if (bmp != null) {
                    b.resultImage.setImageBitmap(bmp)
                    b.resultImage.visibility = View.VISIBLE
                } else {
                    b.resultImage.visibility = View.GONE
                }
            } else {
                b.resultImage.visibility = View.GONE
            }
        }
    }

    private fun payloadKbs(seconds: Double, file: Protocol.OpticalFile): Double {
        // transmitted payload volume, discounting the fountain overhead
        val d = decoder
        return if (d != null && seconds > 0)
            d.framesNew * d.blockLen / Progress.expectedFountainOverhead(d.k) / 1024 / seconds
        else file.transmittedSize / 1024 / Math.max(1.0, seconds)
    }

    private fun showFailure(message: String) {
        teardownCamera()
        b.preview.visibility = View.GONE
        b.scanOverlay.visibility = View.GONE
        b.progressPanel.visibility = View.GONE
        b.resultPanel.visibility = View.VISIBLE
        b.resultIcon.setImageResource(R.drawable.ic_close)
        b.resultIcon.setColorFilter(ContextCompat.getColor(requireContext(), R.color.error))
        b.resultHeading.text = "传输失败"
        b.resultSummary.text = message
        b.resultImage.visibility = View.GONE
        b.resultSave.visibility = View.GONE
    }

    private fun resetToIdle() {
        done = false
        decoder = null
        streamKey = ""
        pendingFile = null
        b.resultPanel.visibility = View.GONE
        b.resultIcon.clearColorFilter()
        b.resultImage.setImageBitmap(null)
        b.resultSave.visibility = View.VISIBLE
        b.idleOverlay.visibility = View.VISIBLE
        b.startBtn.isEnabled = true
        b.startBtn.text = "启动摄像头"
    }

    // ---------------------------------------------------------------- save

    private fun launchSave(file: OpticalFile) {
        saveLauncher.launch(file.name)
    }

    private fun writeReceived(uri: Uri) {
        val file = pendingFile ?: return
        ioExecutor.execute {
            try {
                requireContext().contentResolver.openOutputStream(uri)?.use { it.write(file.bytes) }
                uiHandler.post { b.resultSave.text = "已保存" }
            } catch (e: Exception) {
                uiHandler.post { b.resultSave.text = "保存失败——请重试" }
            }
        }
    }

    // ----------------------------------------------------------- no signal

    private fun updateNoSignalBody() {
        b.noSignalBody.text =
            "几秒钟内没有解出任何帧。请在发送端调整：\n" +
                "· 把每帧字节数降到 1465\n" +
                "· 如果仍无效，把发送速度降到 24 帧/秒\n" +
                "· 让二维码充满取景框并保持稳定\n" +
                "· 把发送屏幕的亮度调到最高"
    }

    private fun showNoSignalIfIdle() {
        if (done || decodeCount > 0 || noSignalShown) return
        noSignalShown = true
        b.noSignal.visibility = View.VISIBLE
    }

    private fun hideNoSignal() {
        noSignalShown = false
        b.noSignal.visibility = View.GONE
        noSignalHandler.removeCallbacksAndMessages(null)
    }
}
