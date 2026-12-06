package com.wigglecam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Locks every frame onto the subject the user tapped, so the subject stays frozen
 * while the background swings around it.
 *
 * For each frame we estimate (position of subject, scale relative to the reference frame)
 * with a coarse-to-fine normalised cross-correlation search. Lens focal-length metadata
 * gives the starting scale, so a 1x and a 3x lens can be matched against each other.
 */
object Aligner {

    class Result(
        val frames: List<Bitmap>,
        /** Ping-pong playback order (indices into [frames]). */
        val loop: IntArray,
        /** Frame to use as the still / "frozen" photo. */
        val primary: Int,
        val report: String,
    )

    private class Gray(val w: Int, val h: Int, val px: FloatArray) {
        private val sum: DoubleArray by lazy { integral(false) }
        private val sum2: DoubleArray by lazy { integral(true) }

        private fun integral(squared: Boolean): DoubleArray {
            val s = DoubleArray((w + 1) * (h + 1))
            for (y in 0 until h) {
                var row = 0.0
                for (x in 0 until w) {
                    val v = px[y * w + x].toDouble()
                    row += if (squared) v * v else v
                    s[(y + 1) * (w + 1) + x + 1] = s[y * (w + 1) + x + 1] + row
                }
            }
            return s
        }

        fun rect(squared: Boolean, x: Int, y: Int, rw: Int, rh: Int): Double {
            val s = if (squared) sum2 else sum
            val W = w + 1
            return s[(y + rh) * W + x + rw] - s[y * W + x + rw] - s[(y + rh) * W + x] + s[y * W + x]
        }
    }

    private class Template(val w: Int, val h: Int, val data: FloatArray, val norm: Double, val ox: Float, val oy: Float)

    private class Match(val x: Float, val y: Float, val score: Float)

    /** Where the subject is in every frame and how each frame is scaled relative to frame 0. */
    class Alignment(
        val input: List<CapturedFrame>,
        val pos: Array<PointF>,
        val scale: FloatArray,
        val hint: FloatArray,
        val score: FloatArray,
        val order: List<Int>,
        val sweep: Boolean,
        val dropped: Int,
    )

    fun align(
        input: List<CapturedFrame>,
        subject: PointF,
        sweep: Boolean,
        progress: (String) -> Unit = {},
    ): Alignment {
        require(input.size >= 2) { "Need at least two frames" }
        val ref = input[0].bitmap
        val n = input.size
        val refLong = max(ref.width, ref.height).toFloat()
        val kc = min(1f, 240f / refLong)
        val km = min(1f, 720f / refLong)
        val kf = min(1f, 1800f / refLong)

        val refC = gray(ref, kc)
        val refM = gray(ref, km)
        val refF = gray(ref, kf)
        val tC = template(refC, subject.x * kc, subject.y * kc, 28)
        val tM = template(refM, subject.x * km, subject.y * km, 72)
        val tF = template(refF, subject.x * kf, subject.y * kf, 144)
        val grid = gridTemplates(refM, 40)

        val pos = Array(n) { PointF(subject.x, subject.y) }
        val scale = FloatArray(n) { 1f }
        val hints = FloatArray(n) { 1f }
        val score = FloatArray(n) { 1f }
        val refPpt = input[0].pxPerTan

        for (i in 1 until n) {
            progress("Matching frame ${i + 1}/$n…")
            val bmp = input[i].bitmap
            val ppt = input[i].pxPerTan
            val hint = if (ppt.isFinite() && refPpt.isFinite() && refPpt > 0f) ppt / refPpt else 1f
            hints[i] = hint

            // Coarse: full search over a wide, log-spaced range of scales (lens metadata can be well off).
            val factors = if (sweep) floatArrayOf(0.94f, 0.97f, 1f, 1.03f, 1.06f)
            else FloatArray(13) { k -> exp(ln(0.72f) + k * (ln(1.39f) - ln(0.72f)) / 12f) }
            var bestS = hint
            var bestQ = Match(0f, 0f, -2f)
            for (f in factors) {
                val sc = hint * f
                val m = search(gray(bmp, kc / sc), tC, null, null, 0)
                if (m.score > bestQ.score) { bestQ = m; bestS = sc }
            }
            var s = bestS
            var p = PointF(bestQ.x * s / kc, bestQ.y * s / kc)

            // Mid: locate subject, then measure true scale from a grid of patches across the frame.
            val rM = ceil(km / kc).toInt() * 2 + 4
            repeat(3) { pass ->
                val g = gray(bmp, km / s)
                val m = search(g, tM, p.x * km / s, p.y * km / s, if (pass == 0) rM else 6)
                p = PointF(m.x * s / km, m.y * s / km)
                val ratio = gridScale(g, grid, subject.x * km, subject.y * km, m.x, m.y)
                if (ratio != null) s *= ratio
            }

            // Fine: subject position with sub-pixel refinement.
            val rF = ceil(kf / km).toInt() * 2 + 3
            val mf = search(gray(bmp, kf / s), tF, p.x * kf / s, p.y * kf / s, rF)
            pos[i] = PointF(mf.x * s / kf, mf.y * s / kf)
            scale[i] = s
            score[i] = mf.score
        }

        // Drop frames where the subject could not be found, as long as two remain.
        var keep = (0 until n).filter { it == 0 || score[it] >= 0.35f }
        if (keep.size < 2) keep = (0 until n).toList()

        // Order frames by viewpoint so the playback swings smoothly.
        val order: List<Int> = if (sweep) keep else {
            val dx = keep.associateWith { (input[it].bitmap.width / 2f - pos[it].x) / scale[it] }
            val dy = keep.associateWith { (input[it].bitmap.height / 2f - pos[it].y) / scale[it] }
            val useX = variance(dx.values) >= variance(dy.values)
            keep.sortedBy { if (useX) dx[it]!! else dy[it]!! }
        }
        return Alignment(input, pos, scale, hints, score, order, sweep, n - keep.size)
    }

    /**
     * Renders the aligned loop. [zoomAdjust] multiplies the scale of every frame except the
     * reference (manual fine-tune); the subject stays locked either way.
     */
    fun render(a: Alignment, zoomAdjust: Float = 1f, maxOut: Int = 1440): Result {
        val input = a.input
        val order = a.order
        val pos = a.pos
        val scale = FloatArray(a.scale.size) { i -> if (i == 0) 1f else a.scale[i] * zoomAdjust }

        // Largest window (in reference pixels) around the subject that every frame can supply.
        var left = Float.MAX_VALUE; var right = Float.MAX_VALUE
        var top = Float.MAX_VALUE; var bottom = Float.MAX_VALUE
        for (i in order) {
            val b = input[i].bitmap
            left = min(left, pos[i].x / scale[i])
            right = min(right, (b.width - pos[i].x) / scale[i])
            top = min(top, pos[i].y / scale[i])
            bottom = min(bottom, (b.height - pos[i].y) / scale[i])
        }
        left = max(left, 1f); right = max(right, 1f); top = max(top, 1f); bottom = max(bottom, 1f)
        val cropW = left + right
        val cropH = top + bottom
        val k = min(1f, maxOut / max(cropW, cropH))
        val outW = max(2, (cropW * k).toInt() and 1.inv())
        val outH = max(2, (cropH * k).toInt() and 1.inv())

        val rendered = order.map { i ->
            val s = scale[i]
            renderCrop(input[i].bitmap, pos[i].x - s * left, pos[i].y - s * top, s * cropW, s * cropH, outW, outH)
        }

        // Match colour/brightness of every frame to the reference (lenses differ a lot).
        val refIdx = order.indexOf(0).coerceAtLeast(0)
        val refMean = meanRgb(rendered[refIdx])
        val frames = rendered.mapIndexed { idx, b ->
            if (idx == refIdx) b else {
                val m = meanRgb(b)
                val g = FloatArray(3) { c -> (refMean[c] / max(m[c], 1f)).coerceIn(0.75f, 1.33f) }
                val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(g[0], g[1], g[2], 1f) })
                }
                Canvas(out).drawBitmap(b, 0f, 0f, paint)
                b.recycle()
                out
            }
        }

        val count = frames.size
        val loop = if (count == 2) intArrayOf(0, 1) else ((0 until count) + (count - 2 downTo 1)).toIntArray()
        val primary = if (a.sweep) count / 2 else refIdx
        val report = buildString {
            append(String.format(Locale.US, "Output %dx%d · %d frames", outW, outH, count))
            if (a.dropped > 0) append(" · dropped ${a.dropped} (subject not found)")
            append("\n")
            append(order.filter { it != 0 }.joinToString("  ") { i ->
                String.format(
                    Locale.US, "%s: match %.2f, zoom ×%.3f (lens data ×%.3f)",
                    input[i].label, a.score[i], scale[i], a.hint[i],
                )
            })
        }
        return Result(frames, loop, primary, report)
    }

    /** A grid of textured patches across the reference (mid level) used to measure scale. */
    private fun gridTemplates(g: Gray, size: Int): List<Pair<PointF, Template>> {
        val out = mutableListOf<Pair<PointF, Template>>()
        for (gy in 1..5) for (gx in 1..5) {
            val c = PointF(g.w * gx / 6f, g.h * gy / 6f)
            val t = template(g, c.x, c.y, size)
            // Skip flat patches (sky, walls): they match anywhere.
            if (t.norm / (t.w * t.h) < 60.0) continue
            out += c to t
        }
        return out
    }

    /**
     * Matches the grid patches in [g] (frame rendered at the current scale estimate) and returns
     * the residual scale: the median ratio of patch-to-patch distances. Parallax only shifts
     * patches by depth, so a robust median of many pairs isolates the zoom difference.
     */
    private fun gridScale(
        g: Gray, grid: List<Pair<PointF, Template>>, refSx: Float, refSy: Float, sx: Float, sy: Float,
    ): Float? {
        val radius = max(16, (0.05f * max(g.w, g.h)).toInt())
        val ref = mutableListOf<PointF>()
        val got = mutableListOf<PointF>()
        for ((c, t) in grid) {
            val m = search(g, t, sx + (c.x - refSx), sy + (c.y - refSy), radius)
            if (m.score >= 0.75f) { ref += c; got += PointF(m.x, m.y) }
        }
        if (ref.size < 4) return null
        val minDist = 0.15f * max(g.w, g.h)
        val ratios = mutableListOf<Float>()
        for (a in ref.indices) for (b in a + 1 until ref.size) {
            val d0 = hypot(ref[a].x - ref[b].x, ref[a].y - ref[b].y)
            if (d0 < minDist) continue
            ratios += hypot(got[a].x - got[b].x, got[a].y - got[b].y) / d0
        }
        if (ratios.size < 4) return null
        ratios.sort()
        return ratios[ratios.size / 2].coerceIn(0.8f, 1.25f)
    }

    // ---------------------------------------------------------------------------------

    private fun variance(v: Collection<Float>): Float {
        if (v.isEmpty()) return 0f
        val mean = v.sum() / v.size
        return v.sumOf { ((it - mean) * (it - mean)).toDouble() }.toFloat() / v.size
    }

    /** Downscale with repeated halving first so large reductions don't alias. */
    private fun scaled(src: Bitmap, factor: Float): Bitmap {
        val tw = max(8, (src.width * factor).roundToInt())
        val th = max(8, (src.height * factor).roundToInt())
        var b = src
        while (b.width / 2 >= tw && b.height / 2 >= th) {
            val nb = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
            if (b !== src) b.recycle()
            b = nb
        }
        if (b.width == tw && b.height == th) return b
        val out = Bitmap.createScaledBitmap(b, tw, th, true)
        if (b !== src && out !== b) b.recycle()
        return out
    }

    private fun gray(src: Bitmap, factor: Float): Gray {
        val b = scaled(src, factor)
        val w = b.width
        val h = b.height
        val argb = IntArray(w * h)
        b.getPixels(argb, 0, w, 0, 0, w, h)
        if (b !== src) b.recycle()
        val px = FloatArray(w * h) { i ->
            val c = argb[i]
            0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        return Gray(w, h, px)
    }

    private fun template(g: Gray, cx: Float, cy: Float, size: Int): Template {
        val t = min(size, min(g.w, g.h) - 2).coerceAtLeast(4)
        val x0 = (cx - t / 2f).roundToInt().coerceIn(0, g.w - t)
        val y0 = (cy - t / 2f).roundToInt().coerceIn(0, g.h - t)
        val d = FloatArray(t * t)
        var mean = 0.0
        for (j in 0 until t) for (i in 0 until t) {
            val v = g.px[(y0 + j) * g.w + x0 + i]
            d[j * t + i] = v
            mean += v
        }
        mean /= d.size
        var norm = 0.0
        for (i in d.indices) {
            d[i] = (d[i] - mean).toFloat()
            norm += d[i].toDouble() * d[i]
        }
        return Template(t, t, d, norm, cx - x0, cy - y0)
    }

    private fun ncc(g: Gray, t: Template, x: Int, y: Int): Float {
        var num = 0f
        for (j in 0 until t.h) {
            val ro = (y + j) * g.w + x
            val to = j * t.w
            for (i in 0 until t.w) num += t.data[to + i] * g.px[ro + i]
        }
        val n = (t.w * t.h).toDouble()
        val s = g.rect(false, x, y, t.w, t.h)
        val v = g.rect(true, x, y, t.w, t.h) - s * s / n
        if (v <= 1e-3 || t.norm <= 1e-6) return 0f
        return (num / sqrt(t.norm * v)).toFloat()
    }

    /**
     * Finds the subject in [g]. With a predicted subject position (cx, cy) only a window of
     * +-[radius] is searched; otherwise the whole image. Returns subject coordinates in [g].
     */
    private fun search(g: Gray, t: Template, cx: Float?, cy: Float?, radius: Int): Match {
        val maxX = g.w - t.w
        val maxY = g.h - t.h
        if (maxX < 0 || maxY < 0) return Match(cx ?: 0f, cy ?: 0f, 0f)
        val x0: Int; val x1: Int; val y0: Int; val y1: Int
        if (cx == null || cy == null) {
            x0 = 0; x1 = maxX; y0 = 0; y1 = maxY
        } else {
            val px = (cx - t.ox).roundToInt()
            val py = (cy - t.oy).roundToInt()
            x0 = (px - radius).coerceIn(0, maxX); x1 = (px + radius).coerceIn(0, maxX)
            y0 = (py - radius).coerceIn(0, maxY); y1 = (py + radius).coerceIn(0, maxY)
        }
        var best = -2f
        var bx = x0
        var by = y0
        for (y in y0..y1) for (x in x0..x1) {
            val s = ncc(g, t, x, y)
            if (s > best) { best = s; bx = x; by = y }
        }
        var fx = bx.toFloat()
        var fy = by.toFloat()
        if (bx in 1 until maxX) fx += peak(ncc(g, t, bx - 1, by), best, ncc(g, t, bx + 1, by))
        if (by in 1 until maxY) fy += peak(ncc(g, t, bx, by - 1), best, ncc(g, t, bx, by + 1))
        return Match(fx + t.ox, fy + t.oy, best)
    }

    /** Sub-pixel offset of a parabola's peak through three samples. */
    private fun peak(a: Float, b: Float, c: Float): Float {
        val d = a - 2 * b + c
        return if (d < -1e-6f) (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f) else 0f
    }

    private fun renderCrop(src: Bitmap, left: Float, top: Float, w: Float, h: Float, outW: Int, outH: Int): Bitmap {
        val x0 = floor(left).toInt().coerceIn(0, src.width - 1)
        val y0 = floor(top).toInt().coerceIn(0, src.height - 1)
        val x1 = ceil(left + w).toInt().coerceIn(x0 + 1, src.width)
        val y1 = ceil(top + h).toInt().coerceIn(y0 + 1, src.height)
        var b = Bitmap.createBitmap(src, x0, y0, x1 - x0, y1 - y0)
        var bx = left - x0
        var by = top - y0
        var bw = w
        var bh = h
        while (outW / bw < 0.5f && b.width >= 4 && b.height >= 4) {
            val nb = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
            val fx = nb.width.toFloat() / b.width
            val fy = nb.height.toFloat() / b.height
            bx *= fx; bw *= fx; by *= fy; bh *= fy
            if (b !== src) b.recycle()
            b = nb
        }
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val m = Matrix().apply {
            postTranslate(-bx, -by)
            postScale(outW / bw, outH / bh)
        }
        Canvas(out).drawBitmap(b, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        if (b !== src) b.recycle()
        return out
    }

    private fun meanRgb(b: Bitmap): FloatArray {
        val s = Bitmap.createScaledBitmap(b, 64, 64, true)
        val px = IntArray(64 * 64)
        s.getPixels(px, 0, 64, 0, 0, 64, 64)
        if (s !== b) s.recycle()
        val m = FloatArray(3)
        for (c in px) {
            m[0] += ((c shr 16) and 0xFF).toFloat()
            m[1] += ((c shr 8) and 0xFF).toFloat()
            m[2] += (c and 0xFF).toFloat()
        }
        for (i in 0..2) m[i] /= px.size
        return m
    }
}
