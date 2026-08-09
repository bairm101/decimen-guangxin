package app.decimen.send

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import app.decimen.R
import app.decimen.core.FrameCapacity
import app.decimen.core.Format
import app.decimen.core.Protocol
import app.decimen.core.Protocol.FrameHeader
import app.decimen.core.Protocol.fnv1a
import app.decimen.core.Protocol.packFrame
import app.decimen.core.Progress
import app.decimen.core.SendSettings
import app.decimen.core.Snippet
import app.decimen.core.LTEncoder
import app.decimen.databinding.FragmentSendBinding
import com.google.android.material.snackbar.Snackbar
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.concurrent.Executors
import kotlin.random.Random

class SenderFragment : Fragment() {

    private var _binding: FragmentSendBinding? = null
    private val b get() = _binding!!

    private val genExecutor = Executors.newFixedThreadPool(2)
    private val uiHandler = Handler(Looper.getMainLooper())

    // Producer–consumer for the QR stream: two generator threads encode+render
    // frames into this bounded queue (backpressure throttles them to the display
    // rate), and displayTick on the main thread drains one per frame interval.
    private val frameQueue = java.util.concurrent.LinkedBlockingQueue<android.graphics.Bitmap>(4)
    private val nextSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val versionWidth = java.util.concurrent.atomic.AtomicInteger(-1)
    private val displayHandler = Handler(Looper.getMainLooper())
    private var displayIntervalMs = 16L
    private var lastUiUpdate = 0L
    private val displayTick = object : Runnable {
        override fun run() {
            if (!streaming) return
            val bmp = frameQueue.poll()
            if (bmp != null && _binding != null) {
                b.qrView.setBitmap(bmp)
            }
            // setText / setProgress every frame triggers measure+layout churn
            // that makes the stream visibly stutter. Refresh the status line
            // and progress bar at ~4 Hz instead; the QR itself still updates at
            // full rate.
            val now = SystemClock.elapsedRealtime()
            if (now - lastUiUpdate > 250 && _binding != null) {
                lastUiUpdate = now
                updateStreamProgress(nextSeq.get(), lastK)
                val v = versionWidth.get()
                if (b.sendStatus.text.startsWith("正在传输")) {
                    b.sendStatus.text =
                        "正在传输 ${lastName} · ${Format.bytes(lastSize.toLong())} · " +
                            "$lastFps 帧/秒 · V$v · ECC $lastEcc · K = $lastK"
                }
            }
            displayHandler.postDelayed(this, displayIntervalMs)
        }
    }
    private var lastK = 1
    private var lastName = ""
    private var lastSize = 0
    private var lastFps = 60
    private var lastEcc = "L"

    private data class SelectedPayload(
        val name: String,
        val size: Int,
        val packed: Protocol.PackedOpticalFile,
        val isSnippet: Boolean,
    )

    private var selected: SelectedPayload? = null
    private var generation = 0
    private var streaming = false

    private val fileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) loadFile(uri)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSendBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupSettingsSpinners()
        setupModeToggle()
        setupFileButton()
        setupSnippetButton()
        b.saveQr.setOnClickListener { launchPlayer() }
        updateModeUI()
        updateFileUI()
    }

    override fun onDestroyView() {
        stopTransfer()
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        super.onDestroy()
        genExecutor.shutdownNow()
    }

    // ------------------------------------------------------------- settings

    private fun setupSettingsSpinners() {
        val fpsValues = listOf("10 帧/秒", "15 帧/秒", "20 帧/秒", "24 帧/秒", "30 帧/秒", "60 帧/秒")
        val bytesValues = listOf("500 B", "1000 B", "1465 B", "1850 B", "2331 B", "2952 B")
        val eccValues = listOf("L", "M", "Q", "H")

        b.spinnerFps.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, fpsValues))
        b.spinnerFps.setText("30 帧/秒", false)
        b.spinnerBytes.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, bytesValues))
        b.spinnerBytes.setText("1465 B", false)
        b.spinnerEcc.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, eccValues))
        b.spinnerEcc.setText("L", false)

        val restart = android.widget.AdapterView.OnItemClickListener { _, _, _, _ ->
            if (streaming) startStream()
        }
        b.spinnerFps.setOnItemClickListener(restart)
        b.spinnerBytes.setOnItemClickListener(restart)
        b.spinnerEcc.setOnItemClickListener(restart)
    }

    private fun currentFps(): Int =
        b.spinnerFps.text.toString().removeSuffix(" 帧/秒").trim().toIntOrNull() ?: 30

    private fun currentFrameBytes(): Int =
        b.spinnerBytes.text.toString().removeSuffix(" B").trim().toIntOrNull() ?: 1465

    private fun currentEcc(): String = b.spinnerEcc.text.toString().trim().ifEmpty { "L" }

    // ----------------------------------------------------------------- mode

    private fun setupModeToggle() {
        b.btnFileMode.addOnCheckedChangeListener { _, checked ->
            if (checked) {
                stopTransfer()
                updateModeUI()
            }
        }
        b.btnTextMode.addOnCheckedChangeListener { _, checked ->
            if (checked) {
                stopTransfer()
                updateModeUI()
            }
        }
    }

    private fun isTextMode(): Boolean = b.btnTextMode.isChecked

    private fun updateModeUI() {
        val text = isTextMode()
        b.fileCard.visibility = if (text) View.GONE else View.VISIBLE
        b.textCard.visibility = if (text) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ file

    private fun setupFileButton() {
        b.fileAction.setOnClickListener {
            if (selected != null) {
                stopTransfer()
            } else {
                fileLauncher.launch(arrayOf("*/*"))
            }
        }
    }

    private fun loadFile(uri: Uri) {
        val resolver = requireContext().contentResolver
        val meta = resolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getString(0)
                val s = try {
                    c.getLong(1)
                } catch (_: Exception) {
                    -1L
                }
                n to s
            } else null
        }

        // Some providers (notably some Chinese ROM file managers) return a null
        // DISPLAY_NAME; fall back to the URI's last path segment so the received
        // file keeps its real name and extension.
        val name = meta?.first?.takeIf { it.isNotBlank() } ?: fallbackName(uri)
        val sizeHint = meta?.second ?: -1L

        // Refuse instantly, off the size the picker reported, before reading a
        // big video into memory just to discover it can't go.
        if (sizeHint > Protocol.MAX_FILE_BYTES) {
            showSnackbar("该文件有 ${Format.bytes(sizeHint)}，超过 ${Protocol.MAX_FILE_LABEL} 上限。")
            return
        }

        val preparing = showSnackbar("正在准备 $name…", Snackbar.LENGTH_INDEFINITE)
        Thread {
            try {
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("无法打开所选文件。")
                if (bytes.isEmpty()) throw IllegalArgumentException("该文件为空——没有可发送的内容。")
                if (bytes.size > Protocol.MAX_FILE_BYTES) {
                    throw IllegalArgumentException("该文件有 ${Format.bytes(bytes.size.toLong())}，超过 ${Protocol.MAX_FILE_LABEL} 上限。")
                }
                val packed = Protocol.packFile(name, resolver.getType(uri) ?: "application/octet-stream", bytes)
                uiHandler.post {
                    preparing.dismiss()
                    selected = SelectedPayload(name, bytes.size, packed, isSnippet = false)
                    updateFileUI()
                    startStream()
                }
            } catch (e: OutOfMemoryError) {
                uiHandler.post {
                    preparing.dismiss()
                    showSnackbar("内存不足——文件太大，请选择更小的文件。")
                }
            } catch (e: Exception) {
                uiHandler.post {
                    preparing.dismiss()
                    showSnackbar(e.message ?: "无法读取该文件。")
                }
            }
        }.start()
    }

    private fun showSnackbar(
        message: String,
        duration: Int = Snackbar.LENGTH_LONG,
    ): Snackbar = Snackbar.make(b.root, message, duration).apply { show() }

    /** Real filename from a content URI when the provider hid DISPLAY_NAME. */
    private fun fallbackName(uri: Uri): String {
        val seg = uri.lastPathSegment?.let { Uri.decode(it) } ?: return "transfer.bin"
        val base = seg.substringAfterLast('/').substringAfterLast(':').trim()
        return base.takeIf { it.isNotBlank() } ?: "transfer.bin"
    }

    /** Open the full-screen QR player, which streams the same payload huge on
     *  the small phone screen and records it to a video (replaying from seq 0).
     *  The embedded stream is paused while the player is on top and resumed on
     *  return (see onResume). */
    private fun launchPlayer() {
        val sel = selected ?: return
        QrPlayerPayload.container = sel.packed.container
        QrPlayerPayload.name = sel.name
        QrPlayerPayload.size = sel.size
        QrPlayerPayload.frameBytes = currentFrameBytes()
        QrPlayerPayload.fps = currentFps()
        QrPlayerPayload.ecc = currentEcc()
        generation++
        streaming = false
        b.qrSection.visibility = View.GONE
        startActivity(Intent(requireContext(), QrPlayerActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the full-screen player: bring the embedded stream up
        // again so the transfer keeps flowing.
        if (_binding != null && selected != null && !streaming) startStream()
    }

    private fun updateFileUI() {
        val sel = selected
        if (sel == null) {
            b.fileAction.text = "选择文件"
            b.fileSelected.visibility = View.GONE
        } else {
            b.fileAction.text = "停止传输"
            b.fileSelected.visibility = View.VISIBLE
            b.fileSelected.text = "${sel.name} · ${Format.bytes(sel.size.toLong())}"
        }
    }

    // --------------------------------------------------------------- snippet

    private fun setupSnippetButton() {
        b.sendSnippet.setOnClickListener {
            val text = b.snippetInput.text?.toString() ?: ""
            if (text.trim().isEmpty()) {
                showSnackbar("发送前请先粘贴或输入一些文本。")
                return@setOnClickListener
            }
            Thread {
                try {
                    val packed = Snippet.packSnippet(text)
                    uiHandler.post {
                        selected = SelectedPayload("文本片段", packed.originalSize, packed, isSnippet = true)
                        updateFileUI()
                        startStream()
                    }
                } catch (e: Exception) {
                    uiHandler.post { showSnackbar(e.message ?: "无法打包文本。") }
                }
            }.start()
        }
    }

    // ---------------------------------------------------------------- stream

    private fun startStream() {
        val sel = selected ?: return
        val payload = sel.packed.container
        val frameBytes = currentFrameBytes()
        val ecc = currentEcc()

        // ZXing's encoder is stricter than node-qrcode: this combo must fit
        // inside the version the frame's own length forces, or generation dies
        // with "Data too big" on the very first frame.
        val maxForEcc = SendSettings.maxContentBytesForEcc(ecc)
        if (frameBytes > maxForEcc) {
            showSnackbar(
                "ECC $ecc 下每帧最多放 $maxForEcc 字节，当前是 $frameBytes。" +
                    "请把每帧字节数降到 $maxForEcc 或以下，或把纠错等级降到 L。",
            )
            return
        }

        if (!FrameCapacity.fitsInOneStream(payload.size, frameBytes)) {
            val suggestion = FrameCapacity.smallestSufficientFrameSize(payload.size, SendSettings.FRAME_BYTES_OPTIONS)
            showSnackbar(
                "${Format.bytes(payload.size.toLong())} 需要 ${FrameCapacity.sourceBlockCount(payload.size, frameBytes)} " +
                    "个数据块，但每帧 $frameBytes 字节时，帧号最多只能到 " +
                    "${FrameCapacity.MAX_SOURCE_BLOCKS}。请把每帧字节数提到 ${suggestion ?: "更大"} 或以上。",
            )
            return
        }

        generation++
        val token = generation
        streaming = true
        val sessionId = (Random.nextInt(0xffff) + 1) and 0xffff
        val blockLen = FrameCapacity.blockLength(frameBytes)
        val encoder = LTEncoder(payload, blockLen, sessionId)
        val header = FrameHeader(
            sessionId = sessionId,
            seq = 0,
            k = encoder.k,
            blockLen = blockLen,
            totalLen = payload.size,
            payloadFnv = fnv1a(payload),
        )
        val fps = currentFps()
        lastK = encoder.k
        lastName = sel.name
        lastSize = sel.size
        lastFps = fps
        lastEcc = ecc
        displayIntervalMs = 1000L / fps
        nextSeq.set(0)
        versionWidth.set(-1)
        frameQueue.clear()

        b.qrSection.visibility = View.VISIBLE
        b.sendStatus.text =
            "正在传输 ${sel.name} · ${Format.bytes(sel.size.toLong())} · ${fps} 帧/秒 · V? · ECC $ecc · K = ${encoder.k}"
        displayHandler.removeCallbacks(displayTick)
        displayHandler.post(displayTick)

        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to eccLevel(ecc),
            EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            // Pinned mask: any valid mask decodes, and skipping the 8-way
            // mask evaluation speeds generation ~4× (same trick the web sender
            // uses).
            EncodeHintType.QR_MASK_PATTERN to 4,
        )
        val h = header!!
        val enc = encoder
        // Producers: two threads encode+render frames into the bounded queue.
        // Order doesn't matter to the receiver (the fountain accepts any distinct
        // frames), so parallel generation just makes more frames available per
        // second. Backpressure (put on a full queue) keeps generation in step
        // with the display.
        repeat(2) {
            genExecutor.execute {
                try {
                    val writer = QRCodeWriter()
                    while (streaming && token == generation) {
                        val s = nextSeq.getAndIncrement()
                        val bytes = packFrame(h.copy(seq = s), enc.encode(s))
                        val matrix = writer.encode(
                            String(bytes, Charsets.ISO_8859_1),
                            BarcodeFormat.QR_CODE, 0, 0, hints,
                        )
                        versionWidth.compareAndSet(-1, matrix.width)
                        frameQueue.put(QrStreamView.render(matrix, 5))
                    }
                } catch (e: Exception) {
                    uiHandler.post {
                        if (token == generation) {
                            streaming = false
                            displayHandler.removeCallbacks(displayTick)
                            b.qrSection.visibility = View.GONE
                            b.sendStatus.text = e.message ?: "传输失败。"
                        }
                    }
                }
            }
        }
    }

    private fun eccLevel(ecc: String): ErrorCorrectionLevel = when (ecc) {
        "M" -> ErrorCorrectionLevel.M
        "Q" -> ErrorCorrectionLevel.Q
        "H" -> ErrorCorrectionLevel.H
        else -> ErrorCorrectionLevel.L
    }

    /** Sender-side progress: frames emitted vs the minimum the receiver needs
     *  (~K·1.15 distinct frames). The stream keeps going past 100% as fountain
     *  redundancy, which is exactly what makes dropped frames harmless. */
    private fun updateStreamProgress(framesEmitted: Int, k: Int) {
        val minFrames = maxOf(1, k)
        val expected = maxOf(
            minFrames + 1,
            Math.ceil(minFrames * Progress.expectedFountainOverhead(minFrames)).toInt(),
        )
        val pct = minOf(100, (framesEmitted.toDouble() / expected * 100).toInt())
        b.streamProgress.progress = pct * 10
        b.streamProgressLabel.text =
            if (pct >= 100) "≥100% · 冗余传输中"
            else "$pct% · $framesEmitted 帧 / 约需 $expected 帧"
    }

    private fun stopTransfer() {
        if (!streaming && selected == null) return
        generation++
        streaming = false
        displayHandler.removeCallbacks(displayTick)
        frameQueue.clear()
        selected = null
        b.qrSection.visibility = View.GONE
        b.streamProgress.progress = 0
        b.streamProgressLabel.text = "0%"
        b.sendStatus.text = ""
        updateFileUI()
    }
}
