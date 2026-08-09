// Full-screen QR player + recorder. Phone screens are small, so this dedicated
// screen shows the animated QR stream as large as the device allows, with the
// recording controls tucked into a bar at the bottom.
//
// Recording restarts the stream from seq 0 (a clean replay) before capturing,
// and auto-stops once it has recorded ~K×1.5 frames — enough distinct frames
// for a receiver to rebuild the file with margin, even if the receiving side
// misses some frames during playback.

package app.decimen.send

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import app.decimen.R
import app.decimen.core.FrameCapacity
import app.decimen.core.Format
import app.decimen.core.LTEncoder
import app.decimen.core.Progress
import app.decimen.core.Protocol.FrameHeader
import app.decimen.core.Protocol.fnv1a
import app.decimen.core.Protocol.packFrame
import app.decimen.databinding.ActivityQrPlayerBinding
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.random.Random

/** Payload handed from the sender screen to the full-screen player. Lives as an
 *  object so a 64 MB container never travels through an Intent. */
object QrPlayerPayload {
    var container: ByteArray? = null
    var name: String = ""
    var size: Int = 0
    var frameBytes: Int = 2952
    var fps: Int = 60
    var ecc: String = "L"
}

class QrPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQrPlayerBinding
    // Three producer threads — saturate the encode+render+feed pipeline so the
    // recorder runs at the surface's actual limit (not at one thread's rate).
    private val genExecutor = Executors.newFixedThreadPool(3)
    private val frameQueue = java.util.concurrent.LinkedBlockingQueue<Bitmap>(4)
    private val nextSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val uiHandler = Handler(Looper.getMainLooper())
    // Fixed recording parameters (independent of the sender's live settings):
    // 120 fps + 2952 B/frame (V40) — V40 is QR's max capacity, and 120 fps
    // lets the encoder run as fast as the surface allows, minimizing the
    // total record time for large files. Three producer threads saturate the
    // encoder surface without over-queuing.
    private val RECORD_FPS = 120
    private val RECORD_FRAME_BYTES = 2952

    @Volatile
    private var isRecording = false
    @Volatile
    private var recorder: QrVideoRecorder? = null

    private var encoder: LTEncoder? = null
    private var header: FrameHeader? = null
    private var generation = 0
    private var recordingFile: File? = null
    private var targetFrames = 0
    private var recordingStartSeq = 0
    private var recStartTime = 0L

    private val recTimer = Handler(Looper.getMainLooper())
    private val recTick = object : Runnable {
        override fun run() {
            val s = ((SystemClock.elapsedRealtime() - recStartTime) / 1000).toInt()
            binding.recTime.text = "正在录制 ${"%02d:%02d".format(s / 60, s % 60)}"
            recTimer.postDelayed(this, 1000)
        }
    }

    // Progress tick: reads the producer-driven nextSeq counter every 250ms and
    // repaints the progress bar. Decoupled from the producer threads so
    // encoding latency doesn't drag down the UI.
    private val progressTick = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val frames = nextSeq.get() - recordingStartSeq
            updateRecordProgress(frames)
            uiHandler.postDelayed(this, 250)
        }
    }

    // Display tick at 30 fps — decoupled from the recording rate so the UI
    // stays smooth even while the encoder is fed at 60 fps.
    private val displayTick = object : Runnable {
        override fun run() {
            val bmp = frameQueue.poll()
            if (bmp != null) binding.qrView.setBitmap(bmp)
            uiHandler.postDelayed(this, 33)
        }
    }

    private var lastName = ""
    private var lastSize = 0L
    private var lastK = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQrPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.playerBack.setOnClickListener { finish() }
        binding.recordBtn.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }

        val payload = QrPlayerPayload.container
        if (payload == null) {
            binding.playerStatus.text = "没有可播放的内容"
            binding.recordBtn.isEnabled = false
            return
        }
        binding.playerInfo.text =
            "${QrPlayerPayload.name} · ${Format.bytes(QrPlayerPayload.size.toLong())}"
        startStreaming()
    }

    override fun onDestroy() {
        super.onDestroy()
        generation++
        isRecording = false
        uiHandler.removeCallbacks(displayTick)
        frameQueue.clear()
        recTimer.removeCallbacksAndMessages(null)
        uiHandler.removeCallbacksAndMessages(null)
        recorder?.let { r ->
            Thread { r.stop() }.start()
        }
        recorder = null
        genExecutor.shutdownNow()
        QrPlayerPayload.container = null
    }

    private fun startStreaming() {
        val payload = QrPlayerPayload.container ?: return
        generation++
        val token = generation
        val sessionId = (Random.nextInt(0xffff) + 1) and 0xffff
        val blockLen = FrameCapacity.blockLength(RECORD_FRAME_BYTES)
        val enc = LTEncoder(payload, blockLen, sessionId)
        encoder = enc
        header = FrameHeader(
            sessionId = sessionId,
            seq = 0,
            k = enc.k,
            blockLen = blockLen,
            totalLen = payload.size,
            payloadFnv = fnv1a(payload),
        )
        val h = header!!
        lastName = QrPlayerPayload.name
        lastSize = QrPlayerPayload.size.toLong()
        lastK = enc.k
        nextSeq.set(0)
        frameQueue.clear()
        binding.playerInfo.text =
            "${QrPlayerPayload.name} · ${Format.bytes(QrPlayerPayload.size.toLong())} · K = ${enc.k}"

        // Smooth 30 fps display tick independent of the 60 fps encode rate.
        uiHandler.removeCallbacks(displayTick)
        uiHandler.post(displayTick)

        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to eccLevel(QrPlayerPayload.ecc),
            EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            EncodeHintType.QR_MASK_PATTERN to 4,
        )
        // Three producers, each pacing at RECORD_FPS / 3 → ~RECORD_FPS combined.
        // Sleep is halved to give each thread more headroom to keep the
        // encoder surface saturated.
        val perThreadSleepMs = 1000L / RECORD_FPS
        repeat(3) {
            genExecutor.execute {
                try {
                    val writer = QRCodeWriter()
                    while (token == generation) {
                        val s = nextSeq.getAndIncrement()
                        val bytes = packFrame(h.copy(seq = s), enc.encode(s))
                        val matrix = writer.encode(
                            String(bytes, Charsets.ISO_8859_1),
                            BarcodeFormat.QR_CODE, 0, 0, hints,
                        )
                        val bmp = QrStreamView.render(matrix, 5)
                        frameQueue.put(bmp)
                        // Feed the recorder directly from the producer — that's
                        // what makes a long file finish as fast as the encoder
                        // can run. `recorder?.feed` on a full surface just
                        // drops the frame silently.
                        recorder?.feed(bmp)
                        // Auto-stop is based on frames emitted SINCE the
                        // recording started, not the absolute seq — that way
                        // starting a recording mid-stream works.
                        if (recorder != null && s + 1 - recordingStartSeq >= targetFrames) {
                            uiHandler.post { stopRecording() }
                            return@execute
                        }
                        Thread.sleep(perThreadSleepMs)
                    }
                } catch (e: Exception) {
                    uiHandler.post {
                        if (token == generation) {
                            binding.playerStatus.text = e.message ?: "播放失败"
                        }
                    }
                }
            }
        }
    }

    private fun startRecording() {
        if (recorder != null) return
        val k = encoder?.k ?: 1
        try {
            val dir = File(getExternalFilesDir(null), "rec").apply { mkdirs() }
            val file = File(dir, "decimen-stream-${System.currentTimeMillis()}.mp4")
            val rec = QrVideoRecorder(720, 720, RECORD_FPS)
            rec.start(file.absolutePath)
            recorder = rec
            recordingFile = file
            isRecording = true
            // Don't reset nextSeq — the recording starts from whatever seq
            // the producers are at right now. Resetting used to race with the
            // producers and let the auto-stop check trip early on seq==0.
            recordingStartSeq = nextSeq.get()
            // 1.5× the block count: plenty of margin for the fountain
            // (theoretical minimum ~1.15×); 2× was wasteful and was what made
            // a 3–4 min video take forever to record.
            targetFrames = ceil(k * 1.5).toInt() + 1
            recStartTime = SystemClock.elapsedRealtime()
            binding.recIndicator.visibility = android.view.View.VISIBLE
            recTimer.removeCallbacks(recTick)
            recTimer.post(recTick)
            uiHandler.removeCallbacks(progressTick)
            uiHandler.post(progressTick)
            binding.recordBtn.text = "停止录制并保存"
            binding.playerStatus.text =
                "正在录制 · 约需 $targetFrames 帧 · 录够自动停止"
            updateRecordProgress(0)
        } catch (e: Exception) {
            Toast.makeText(this, "无法开始录制：${e.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        recTimer.removeCallbacks(recTick)
        uiHandler.removeCallbacks(progressTick)
        binding.recIndicator.visibility = android.view.View.GONE
        val rec = recorder
        recorder = null
        binding.recordBtn.text = "开始录制"
        binding.playerStatus.text = "正在保存视频…"
        val file = recordingFile
        recordingFile = null
        Thread {
            rec?.stop()
            if (file != null && file.exists() && file.length() > 0) {
                try {
                    saveVideoToGallery(file)
                    uiHandler.post {
                        binding.playerStatus.text = "录制完成 · 已保存到 视频/Decimen"
                    }
                } catch (e: Exception) {
                    uiHandler.post {
                        binding.playerStatus.text = "保存失败：${e.message ?: "未知错误"}"
                    }
                }
            } else {
                uiHandler.post { binding.playerStatus.text = "未录制到内容" }
            }
        }.start()
    }

    private fun updateRecordProgress(frames: Int) {
        if (targetFrames <= 0) return
        val pct = minOf(1000, (frames.toLong() * 1000 / targetFrames).toInt())
        binding.playerProgress.progress = pct
        binding.playerStatus.text =
            "正在录制 · $frames / $targetFrames 帧 · 录够自动停止"
    }

    private fun saveVideoToGallery(file: File) {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Decimen")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: throw IllegalStateException("no media store slot")
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
            } finally {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            file.delete()
        } else {
            val dst = File(getExternalFilesDir(null), "videos").apply { mkdirs() }
            file.copyTo(File(dst, file.name), overwrite = true)
        }
    }

    private fun eccLevel(ecc: String): ErrorCorrectionLevel = when (ecc) {
        "M" -> ErrorCorrectionLevel.M
        "Q" -> ErrorCorrectionLevel.Q
        "H" -> ErrorCorrectionLevel.H
        else -> ErrorCorrectionLevel.L
    }
}
