package com.wigglecam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var inventory: CameraInventory? = null
    private var engine: CaptureEngine? = null

    private lateinit var preview: AutoFitTextureView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var lensScroll: HorizontalScrollView
    private lateinit var lensRow: LinearLayout
    private lateinit var sweepRow: LinearLayout
    private lateinit var sweepLabel: TextView
    private lateinit var shutter: Button
    private lateinit var rotateBanner: TextView

    private val selected = LinkedHashSet<String>()
    private var mode = CaptureMode.SYNC
    private var sweepCount = 5
    private var syncReady = false
    private var previewJob: Job? = null
    private var busy = false
    private var deviceDeg = 0
    private lateinit var orientationListener: OrientationEventListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                // Hysteresis: only switch when clearly in a new quadrant (avoids flicker at 45°).
                val d = when (o) {
                    in 0..30, in 330..359 -> 0
                    in 60..120 -> 90
                    in 150..210 -> 180
                    in 240..300 -> 270
                    else -> deviceDeg
                }
                if (d != deviceDeg) { deviceDeg = d; updateHint() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        setupCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) setupCamera()
        else status.text = "Camera permission is required."
    }

    override fun onPause() {
        super.onPause()
        if (::orientationListener.isInitialized) orientationListener.disable()
        previewJob?.cancel()
        engine?.let { e -> scope.launch { runCatching { e.stop() } } }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        engine?.shutdown()
    }

    private fun setupCamera() {
        orientationListener.enable()
        if (inventory == null) {
            val inv = try { CameraInventory(this) } catch (t: Throwable) {
                status.text = "Camera unavailable: ${t.message}"; return
            }
            inventory = inv
            engine = CaptureEngine(this, inv)
            // Default: every lens of the biggest logical group (those can fire together).
            val group = inv.logicalGroups.maxByOrNull { it.value.size }?.value
            val defaults = inv.lenses.filter { group == null || it.id in group }.ifEmpty { inv.lenses }
            defaults.forEach { selected += it.id }
            buildLensChips(inv)
        }
        if (preview.isAvailable) restartPreview()
    }

    private fun restartPreview() {
        val e = engine ?: return
        val inv = inventory ?: return
        val st = preview.surfaceTexture ?: return
        previewJob?.cancel()
        previewJob = scope.launch {
            try {
                val lenses = selected.mapNotNull { inv.lens(it) }
                val r = e.start(st, mode, lenses)
                syncReady = r.syncReady
                preview.setAspect(r.previewSize.height, r.previewSize.width)
                status.text = r.message
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                syncReady = false
                status.text = "Camera error: ${t.message}"
            }
        }
        updateHint()
    }

    private val isLandscape get() = deviceDeg == 90 || deviceDeg == 270

    private fun onShutter() {
        val e = engine ?: return
        val inv = inventory ?: return
        if (busy) return
        if (!isLandscape) {
            Toast.makeText(this, "Turn the phone horizontal (landscape) first", Toast.LENGTH_SHORT).show()
            return
        }
        if (mode == CaptureMode.SYNC && !syncReady && selected.size >= 2) {
            AlertDialog.Builder(this)
                .setTitle("Lenses can't fire together")
                .setMessage("This phone refused every way of capturing ${selected.size} lenses at the same instant.\n\n" +
                    "Shooting them one after another only works for a perfectly still subject.\n\n" +
                    "Tip: untick lenses so only 1x + 3x are selected — pairs are much more likely to be accepted.")
                .setPositiveButton("Shoot in sequence") { _, _ -> doCapture(e, inv, forceSequence = true) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        doCapture(e, inv, forceSequence = false)
    }

    private fun doCapture(e: CaptureEngine, inv: CameraInventory, forceSequence: Boolean) {
        if (busy) return
        busy = true
        shutter.isEnabled = false
        scope.launch {
            try {
                previewJob?.join()
                val lenses = selected.mapNotNull { inv.lens(it) }.sortedBy { it.zoom }
                val shotDeg = deviceDeg
                val (frames, notes) = when {
                    mode == CaptureMode.SWEEP -> {
                        for (i in 3 downTo 1) { status.text = "Sweep starts in $i… get ready to slide sideways"; delay(600) }
                        status.text = "SLIDE NOW → keep the subject centred"
                        e.sweep(1800, sweepCount, shotDeg)
                    }
                    lenses.size < 2 -> error("Select at least two lenses")
                    mode == CaptureMode.SYNC && syncReady && !forceSequence -> {
                        status.text = "Capturing all lenses at once…"
                        e.captureSync(shotDeg)
                    }
                    else -> e.captureSequence(lenses, shotDeg) { status.text = it }
                }
                if (frames.size < 2) error("Need at least two frames")
                // Reference = 1x lens if present (best quality), else the first frame.
                val refIdx = if (mode == CaptureMode.SWEEP) frames.size / 2
                else frames.indices.minByOrNull { kotlin.math.abs(lensZoom(inv, frames[it].label) - 1.0) } ?: 0
                WiggleSession.frames = listOf(frames[refIdx]) + frames.filterIndexed { i, _ -> i != refIdx }
                WiggleSession.mode = mode
                WiggleSession.notes = notes
                startActivity(Intent(this@MainActivity, ReviewActivity::class.java))
            } catch (ce: CancellationException) {
                // A timeout is also a CancellationException: report it instead of hanging silently.
                if (ce !is TimeoutCancellationException) throw ce
                status.text = "Capture timed out: the camera stopped sending frames"
                Toast.makeText(this@MainActivity, status.text, Toast.LENGTH_LONG).show()
                restartPreview()
            } catch (t: Throwable) {
                status.text = "Capture failed: ${t.message}"
                Toast.makeText(this@MainActivity, "Capture failed: ${t.message}", Toast.LENGTH_LONG).show()
                restartPreview()
            } finally {
                busy = false
                updateHint()
            }
        }
    }

    private fun lensZoom(inv: CameraInventory, label: String): Double =
        inv.lenses.firstOrNull { it.zoomLabel == label }?.zoom ?: 99.0

    private fun updateHint() {
        hint.text = when {
            !isLandscape -> "Turn the phone horizontal to shoot — the lenses then sit side by side and the wiggle is horizontal."
            mode == CaptureMode.SWEEP -> "Landscape ✓ — 0.3–1 m from the subject works best. Slide ~10 cm, don't rotate."
            else -> "Landscape ✓ — lenses are side by side. Get close (30–80 cm) for visible parallax."
        }
        rotateBanner.visibility = if (isLandscape) View.GONE else View.VISIBLE
        rotateBanner.rotation = if (deviceDeg == 180) 180f else 0f
        shutter.isEnabled = isLandscape && !busy
        shutter.alpha = if (isLandscape) 1f else 0.35f
        lensScroll.visibility = if (mode == CaptureMode.SWEEP) View.GONE else View.VISIBLE
        sweepRow.visibility = if (mode == CaptureMode.SWEEP) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = AutoFitTextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { if (engine != null) restartPreview() }
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
        }
        root.addView(preview, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ))

        rotateBanner = TextView(this).apply {
            text = "↻\nTurn the phone horizontal"
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        root.addView(rotateBanner, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))

        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f
            setBackgroundColor(0x88000000.toInt()); setPadding(dp(10), dp(6), dp(10), dp(6))
            text = "Starting camera…"
        }
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        hint = TextView(this).apply { setTextColor(0xFFFFD23F.toInt()); textSize = 12f }
        panel.addView(hint)

        val modes = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(CaptureMode.SYNC to "Lens sync", CaptureMode.SEQUENCE to "Lens sequence", CaptureMode.SWEEP to "Sweep").forEach { (m, label) ->
            modes.addView(RadioButton(this).apply {
                id = View.generateViewId(); text = label; setTextColor(Color.WHITE); isChecked = m == mode
                setOnClickListener { if (mode != m) { mode = m; restartPreview() } }
            })
        }
        panel.addView(modes)

        lensRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lensScroll = HorizontalScrollView(this).apply { addView(lensRow) }
        panel.addView(lensScroll)

        sweepLabel = TextView(this).apply { setTextColor(Color.WHITE) }
        val sweepBar = SeekBar(this).apply {
            max = 6; progress = sweepCount - 3
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { sweepCount = p + 3; sweepLabel.text = "Frames: $sweepCount" }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        sweepLabel.text = "Frames: $sweepCount"
        sweepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(sweepLabel)
            addView(sweepBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        panel.addView(sweepRow)

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val info = Button(this).apply {
            text = "Lens info"
            setOnClickListener { showInfo() }
        }
        shutter = Button(this).apply {
            text = "●"; textSize = 30f; setTextColor(Color.BLACK)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(4), 0xFFFF5E5B.toInt()) }
            setOnClickListener { onShutter() }
        }
        bottom.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(shutter, LinearLayout.LayoutParams(dp(84), dp(84)).apply { setMargins(dp(16), dp(8), dp(16), 0) })
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        panel.addView(bottom)

        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        updateHintSafe()
        return root
    }

    private fun updateHintSafe() { if (::lensScroll.isInitialized && ::sweepRow.isInitialized && ::shutter.isInitialized) updateHint() }

    private fun buildLensChips(inv: CameraInventory) {
        lensRow.removeAllViews()
        if (inv.lenses.isEmpty()) {
            lensRow.addView(TextView(this).apply { text = "No back lenses visible to apps"; setTextColor(Color.WHITE) })
            return
        }
        for (l in inv.lenses) {
            lensRow.addView(CheckBox(this).apply {
                text = String.format(java.util.Locale.US, "%s (%.0fmm)", l.zoomLabel, l.eq35mm)
                setTextColor(Color.WHITE)
                isChecked = l.id in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected += l.id else selected -= l.id
                    restartPreview()
                }
            })
        }
    }

    private fun showInfo() {
        val inv = inventory ?: return
        AlertDialog.Builder(this)
            .setTitle("Cameras on this phone")
            .setMessage(inv.describe() + "\nStatus: ${status.text}" +
                (engine?.syncReport?.takeIf { it.isNotEmpty() }?.let { "\n\nSimultaneous-capture attempts:\n$it" } ?: ""))
            .setPositiveButton("OK", null)
            .show()
    }
}

/** TextureView that keeps the camera preview's aspect ratio. */
class AutoFitTextureView(context: Context) : TextureView(context) {
    private var rw = 3
    private var rh = 4

    fun setAspect(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || (w == rw && h == rh)) return
        rw = w; rh = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, w * rh / rw)
    }
}
