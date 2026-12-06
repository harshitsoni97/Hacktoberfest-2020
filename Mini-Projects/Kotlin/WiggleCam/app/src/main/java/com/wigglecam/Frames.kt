package com.wigglecam

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import java.nio.ByteBuffer

/** A captured, upright frame ready for alignment. */
class CapturedFrame(
    val bitmap: Bitmap,
    val label: String,
    val timestampNs: Long,
    /** Pixels per unit tan(angle) along the bitmap's sensor-native width; NaN when unknown. */
    val pxPerTan: Float,
)

/** Shared hand-off between the camera screen and the review screen. */
object WiggleSession {
    var frames: List<CapturedFrame> = emptyList()
    var mode: CaptureMode = CaptureMode.SYNC
    var notes: String = ""
}

/** CPU copy of a YUV_420_888 image so the camera buffer can be released immediately. */
class YuvFrame private constructor(
    val width: Int,
    val height: Int,
    private val y: ByteArray,
    private val u: ByteArray,
    private val v: ByteArray,
    private val yRow: Int,
    private val yPix: Int,
    private val uvRow: Int,
    private val uvPix: Int,
    val timestampNs: Long,
) {
    companion object {
        fun copy(image: Image): YuvFrame {
            val p = image.planes
            return YuvFrame(
                image.width, image.height,
                bytes(p[0].buffer), bytes(p[1].buffer), bytes(p[2].buffer),
                p[0].rowStride, p[0].pixelStride, p[1].rowStride, p[1].pixelStride,
                image.timestamp,
            )
        }

        private fun bytes(b: ByteBuffer): ByteArray {
            val d = b.duplicate()
            d.rewind()
            return ByteArray(d.remaining()).also { d.get(it) }
        }
    }

    /** Full-range BT.601 YUV -> ARGB, then rotated clockwise by [rotation] degrees. */
    fun toBitmap(rotation: Int): Bitmap {
        val w = width
        val h = height
        val out = IntArray(w * h)
        for (row in 0 until h) {
            val yo = row * yRow
            val uvo = (row shr 1) * uvRow
            val oo = row * w
            for (col in 0 until w) {
                val yy = y[yo + col * yPix].toInt() and 0xFF
                val ci = uvo + (col shr 1) * uvPix
                val uu = (u[ci].toInt() and 0xFF) - 128
                val vv = (v[ci].toInt() and 0xFF) - 128
                val r = (yy + ((359 * vv) shr 8)).coerceIn(0, 255)
                val g = (yy - ((88 * uu + 183 * vv) shr 8)).coerceIn(0, 255)
                val b = (yy + ((454 * uu) shr 8)).coerceIn(0, 255)
                out[oo + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        if (rotation % 360 == 0) return bmp
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, w, h, m, true)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }
}
