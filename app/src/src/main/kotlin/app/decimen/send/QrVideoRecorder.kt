// Records the animated QR stream straight to an MP4 (H.264) using a MediaCodec
// encoder input surface — no screen-capture permission needed, and the video
// contains only the QR frames, which is exactly what a replay on another screen
// should look like. The fountain stream is endless and distinct-frame based, so
// a longer recording always means more distinct frames for the receiving end.

package app.decimen.send

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface

class QrVideoRecorder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var drainThread: Thread? = null
    private var stopped = false

    fun start(path: String) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec!!.configure(
            format,
            null as Surface?,
            null as android.media.MediaCrypto?,
            MediaCodec.CONFIGURE_FLAG_ENCODE,
        )
        inputSurface = codec!!.createInputSurface()
        muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        codec!!.start()
        drainThread = Thread { drainLoop() }.apply { start() }
    }

    /** Queue one QR frame. Drawn synchronously into the encoder surface. */
    fun feed(bitmap: Bitmap) {
        val s = inputSurface ?: return
        try {
            val canvas = s.lockCanvas(null)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(bitmap, null, Rect(0, 0, width, height), null)
            s.unlockCanvasAndPost(canvas)
        } catch (_: Exception) {
            // encoder surface busy/torn down — drop the frame, the fountain
            // receiver does not care about lost frames.
        }
    }

    /** Signal EOS, wait for the encoder to flush, finalize the muxer. */
    fun stop() {
        if (stopped) return
        stopped = true
        try {
            codec?.signalEndOfInputStream()
        } catch (_: Exception) {
        }
        try {
            drainThread?.join(3000)
        } catch (_: InterruptedException) {
        }
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            muxer?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        inputSurface?.release()
        inputSurface = null
        codec = null
        muxer = null
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (!stopped) {
                val outIndex = codec!!.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex >= 0 -> {
                        val buf = codec!!.getOutputBuffer(outIndex)
                        if (buf != null && info.size > 0 && muxerStarted) {
                            muxer!!.writeSampleData(trackIndex, buf, info)
                        }
                        codec!!.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer!!.addTrack(codec!!.outputFormat)
                            muxer!!.start()
                            muxerStarted = true
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }
}
