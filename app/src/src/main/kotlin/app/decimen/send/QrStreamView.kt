package app.decimen.send

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import com.google.zxing.common.BitMatrix

/** Renders the animated QR stream. A background thread pushes each frame via
 *  [setBitmap]; this view only ever blits the prepared bitmap, so drawing
 *  stays one cheap drawBitmap per frame. */
class QrStreamView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var render: Bitmap? = null
    private val bitmapLock = Any()

    /** Swap in a pre-rendered bitmap (safe from any thread). */
    fun setBitmap(bmp: Bitmap) {
        synchronized(bitmapLock) {
            render = bmp
        }
        postInvalidate()
    }

    /** The bitmap currently being displayed (may be null before the first frame). */
    fun currentBitmap(): Bitmap? = render

    companion object {
        /** Bulk pixel writes (~177² × scale fills + scale identical-row copies)
         *  replace the per-module drawRect loop (which was ~31k JNI calls per
         *  frame). Pre-allocated row buffer + System.arraycopy makes rendering
         *  a QR an order of magnitude faster than drawRect. */
        fun render(matrix: BitMatrix, scalePx: Int): Bitmap {
            val cols = matrix.width
            val total = (cols + 8) * scalePx
            val off = 4 * scalePx
            val white = -1
            val black = 0xff000000.toInt()
            val pixels = IntArray(total * total)
            java.util.Arrays.fill(pixels, white)
            val rowPixels = IntArray(total)
            java.util.Arrays.fill(rowPixels, white)
            for (y in 0 until cols) {
                java.util.Arrays.fill(rowPixels, white)
                for (x in 0 until cols) {
                    if (matrix.get(x, y)) {
                        val start = off + x * scalePx
                        java.util.Arrays.fill(rowPixels, start, start + scalePx, black)
                    }
                }
                val rowBase = (off + y * scalePx) * total
                for (py in 0 until scalePx) {
                    System.arraycopy(rowPixels, 0, pixels, rowBase + py * total, total)
                }
            }
            val bmp = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, total, 0, 0, total, total)
            return bmp
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) h else w
        setMeasuredDimension(w, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(15, 23, 42))
        val bmp = render ?: return
        val s = minOf(width, height)
        val margin = (s * 0.05f).toInt()
        val dst = s - 2 * margin
        canvas.drawBitmap(
            bmp, null,
            Rect(margin, margin, margin + dst, margin + dst), null,
        )
    }
}
