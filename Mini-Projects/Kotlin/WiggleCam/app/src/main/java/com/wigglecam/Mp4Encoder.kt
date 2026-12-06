package com.wigglecam

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.util.IdentityHashMap
import kotlin.math.max

/** Encodes a frame sequence to H.264 MP4 with MediaCodec + MediaMuxer. */
object Mp4Encoder {

    private class Yuv(val y: ByteArray, val u: ByteArray, val v: ByteArray)

    /**
     * Encodes [sequence] (frames may repeat) with [frameMs] per frame into [out].
     * Returns the encoded size.
     */
    fun encode(sequence: List<Bitmap>, frameMs: Int, out: File): Pair<Int, Int> {
        val w = (sequence[0].width / 16) * 16
        val h = (sequence[0].height / 16) * 16
        require(w >= 16 && h >= 16) { "Frames too small" }
        val cache = IdentityHashMap<Bitmap, Yuv>()
        fun yuvOf(b: Bitmap) = cache.getOrPut(b) { toYuv(b, w, h) }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, max(2_000_000, w * h * 8))
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val info = MediaCodec.BufferInfo()
        val frameUs = frameMs * 1000L
        var track = -1
        var fed = 0
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        if (fed < sequence.size) {
                            val img = codec.getInputImage(i) ?: error("Encoder gave no input image")
                            fill(img, yuvOf(sequence[fed]), w, h)
                            codec.queueInputBuffer(i, 0, w * h * 3 / 2, fed * frameUs, 0)
                            fed++
                        } else {
                            codec.queueInputBuffer(i, 0, 0, fed * frameUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                } else if (o >= 0) {
                    val buf = codec.getOutputBuffer(o)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (buf != null && info.size > 0 && track >= 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            runCatching { if (track >= 0) muxer.stop() }
            muxer.release()
        }
        return w to h
    }

    private fun toYuv(src: Bitmap, w: Int, h: Int): Yuv {
        val b = if (src.width == w && src.height == h) src else Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        if (b !== src) b.recycle()
        val y = ByteArray(w * h)
        val u = ByteArray(w * h / 4)
        val v = ByteArray(w * h / 4)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val bl = c and 0xFF
            y[i] = (((66 * r + 129 * g + 25 * bl + 128) shr 8) + 16).toByte()
        }
        for (cy in 0 until h / 2) for (cx in 0 until w / 2) {
            var r = 0; var g = 0; var bl = 0
            for (dy in 0..1) for (dx in 0..1) {
                val c = px[(cy * 2 + dy) * w + cx * 2 + dx]
                r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; bl += c and 0xFF
            }
            r /= 4; g /= 4; bl /= 4
            val o = cy * (w / 2) + cx
            u[o] = (((-38 * r - 74 * g + 112 * bl + 128) shr 8) + 128).coerceIn(0, 255).toByte()
            v[o] = (((112 * r - 94 * g - 18 * bl + 128) shr 8) + 128).coerceIn(0, 255).toByte()
        }
        return Yuv(y, u, v)
    }

    private fun fill(img: Image, yuv: Yuv, w: Int, h: Int) {
        val planes = img.planes
        val srcs = arrayOf(yuv.y, yuv.u, yuv.v)
        for (p in 0..2) {
            val pw = if (p == 0) w else w / 2
            val ph = if (p == 0) h else h / 2
            val plane = planes[p]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val src = srcs[p]
            for (row in 0 until ph) {
                if (ps == 1) {
                    buf.position(row * rs)
                    buf.put(src, row * pw, pw)
                } else {
                    val base = row * rs
                    for (col in 0 until pw) buf.put(base + col * ps, src[row * pw + col])
                }
            }
        }
    }
}
