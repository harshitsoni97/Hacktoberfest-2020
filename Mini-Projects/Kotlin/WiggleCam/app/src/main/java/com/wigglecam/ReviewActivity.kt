package com.wigglecam

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

class ReviewActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var image: ImageView
    private lateinit var info: TextView
    private lateinit var saveButtons: List<Button>

    private var result: Aligner.Result? = null
    private var alignment: Aligner.Alignment? = null
    private var zoomAdjust = 1f
    private lateinit var zoomRow: LinearLayout
    private lateinit var zoomLabel: TextView
    private lateinit var zoomBar: SeekBar
    private var step = 0
    private var delayMs = 110
    private var working = false

    private val ticker = object : Runnable {
        override fun run() {
            val r = result ?: return
            step = (step + 1) % r.loop.size
            image.setImageBitmap(r.frames[r.loop[step]])
            handler.postDelayed(this, delayMs.toLong())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (WiggleSession.frames.size < 2) { finish(); return }
        setContentView(buildUi())
        showReference()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(ticker)
        scope.cancel()
    }

    private fun showReference() {
        handler.removeCallbacks(ticker)
        result = null
        alignment = null
        zoomRow.visibility = View.GONE
        saveButtons.forEach { it.isEnabled = false }
        image.setImageBitmap(WiggleSession.frames[0].bitmap)
        info.text = "${WiggleSession.notes}\nTap your subject — it becomes the pivot that stays frozen while everything else wiggles."
    }

    private fun onTap(x: Float, y: Float) {
        if (working) return
        if (result != null) { showReference(); return }
        val ref = WiggleSession.frames[0].bitmap
        val inv = Matrix()
        if (!image.imageMatrix.invert(inv)) return
        val pt = floatArrayOf(x - image.paddingLeft, y - image.paddingTop)
        inv.mapPoints(pt)
        if (pt[0] < 0 || pt[1] < 0 || pt[0] >= ref.width || pt[1] >= ref.height) return
        working = true
        scope.launch {
            try {
                val sweep = WiggleSession.mode == CaptureMode.SWEEP
                val a = withContext(Dispatchers.Default) {
                    Aligner.align(WiggleSession.frames, PointF(pt[0], pt[1]), sweep) { msg ->
                        handler.post { info.text = msg }
                    }
                }
                alignment = a
                zoomAdjust = 1f
                zoomBar.progress = ZOOM_STEPS / 2
                zoomRow.visibility = if (sweep) View.GONE else View.VISIBLE
                info.text = "Rendering…"
                show(withContext(Dispatchers.Default) { Aligner.render(a, zoomAdjust) })
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                info.text = "Alignment failed: ${t.message}"
            } finally {
                working = false
            }
        }
    }

    private fun show(r: Aligner.Result) {
        result = r
        step = 0
        info.text = "${r.report}\nTap the image to pick a different subject." +
            if (WiggleSession.mode != CaptureMode.SWEEP) "\nBackground still pumping in/out? Nudge Zoom match until it only slides sideways." else ""
        saveButtons.forEach { it.isEnabled = true }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun rerender() {
        val a = alignment ?: return
        if (working) return
        working = true
        val adj = zoomAdjust
        scope.launch {
            try {
                show(withContext(Dispatchers.Default) { Aligner.render(a, adj) })
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                info.text = "Render failed: ${t.message}"
            } finally {
                working = false
                if (adj != zoomAdjust) rerender()
            }
        }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun save(kind: String) {
        val r = result ?: return
        if (working) return
        working = true
        info.text = "Saving $kind…"
        scope.launch {
            try {
                val name = withContext(Dispatchers.Default) {
                    val loop = r.loop.map { r.frames[it] }
                    when (kind) {
                        "GIF" -> {
                            val small = shrink(r.frames, 720)
                            val seq = r.loop.map { small[it] }
                            val bytes = GifEncoder.encode(seq, delayMs)
                            small.forEach { if (!r.frames.contains(it)) it.recycle() }
                            "WIGGLE_${stamp()}.gif".also { MediaSaver.save(this@ReviewActivity, bytes, it, "image/gif") }
                        }
                        "MP4" -> {
                            val bytes = encodeMp4(repeatTo(loop, 6000))
                            "WIGGLE_${stamp()}.mp4".also { MediaSaver.save(this@ReviewActivity, bytes, it, "video/mp4") }
                        }
                        else -> {
                            val seq = repeatTo(loop, 3000)
                            val bytes = encodeMp4(seq)
                            val stillUs = seq.indexOf(r.frames[r.primary]).coerceAtLeast(0) * delayMs * 1000L
                            val mp = MotionPhoto.build(r.frames[r.primary], bytes, stillUs)
                            "WIGGLE_${stamp()}.MP.jpg".also { MediaSaver.save(this@ReviewActivity, mp, it, "image/jpeg") }
                        }
                    }
                }
                info.text = "Saved Pictures/WiggleCam or Movies/WiggleCam → $name"
                Toast.makeText(this@ReviewActivity, "Saved $name", Toast.LENGTH_SHORT).show()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                info.text = "Save failed: ${t.message}"
            } finally {
                working = false
            }
        }
    }

    private fun repeatTo(loop: List<Bitmap>, minMs: Int): List<Bitmap> {
        val times = max(1, (minMs + loop.size * delayMs - 1) / (loop.size * delayMs))
        return List(times) { loop }.flatten()
    }

    private fun encodeMp4(seq: List<Bitmap>): ByteArray {
        val f = File(cacheDir, "wiggle_tmp.mp4")
        try {
            Mp4Encoder.encode(seq, delayMs, f)
            return f.readBytes()
        } finally {
            f.delete()
        }
    }

    private fun shrink(frames: List<Bitmap>, maxSide: Int): List<Bitmap> = frames.map { b ->
        val k = maxSide.toFloat() / max(b.width, b.height)
        if (k >= 1f) b else Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(2), (b.height * k).toInt().coerceAtLeast(2), true)
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_UP) { onTap(ev.x, ev.y); v.performClick() }
                true
            }
        }
        root.addView(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        info = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(12), dp(6), dp(12), dp(6)) }
        root.addView(info)

        val speedLabel = TextView(this).apply { setTextColor(Color.WHITE); text = "Speed: $delayMs ms" }
        val speed = SeekBar(this).apply {
            max = 210; progress = delayMs - 40
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { delayMs = p + 40; speedLabel.text = "Speed: $delayMs ms" }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            addView(speedLabel)
            addView(speed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })

        zoomLabel = TextView(this).apply { setTextColor(Color.WHITE); text = "Zoom match: 0.0%" }
        zoomBar = SeekBar(this).apply {
            max = ZOOM_STEPS; progress = ZOOM_STEPS / 2
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    val pct = (p - ZOOM_STEPS / 2) * 0.25f
                    zoomAdjust = 1f + pct / 100f
                    zoomLabel.text = String.format(Locale.US, "Zoom match: %+.2f%%", pct)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) { rerender() }
            })
        }
        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
            addView(zoomLabel)
            addView(zoomBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(zoomRow)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), dp(4), dp(8), dp(8)) }
        saveButtons = listOf("Motion Photo", "MP4", "GIF").map { label ->
            Button(this).apply {
                text = label
                isEnabled = false
                setOnClickListener { save(if (label == "Motion Photo") "MOTION" else label) }
            }
        }
        saveButtons.forEach { row.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        root.addView(row)

        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        return root
    }

    companion object {
        /** ±10% in 0.25% steps. */
        const val ZOOM_STEPS = 80
    }
}
