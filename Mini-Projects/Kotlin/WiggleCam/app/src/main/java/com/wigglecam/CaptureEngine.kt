package com.wigglecam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class CaptureMode { SYNC, SEQUENCE, SWEEP }

/**
 * Owns the camera. Every public call is serialised with a mutex so preview restarts,
 * captures and shutdowns never overlap.
 *
 * "Together" capture is attempted two ways:
 *  1. Logical multi-camera: one CameraDevice, one stream per physical lens, one capture
 *     request -> frames from the same instant (hardware-synchronised where the HAL supports it).
 *  2. Multi-device: each lens opened as its own CameraDevice, all streaming continuously;
 *     on the shutter we pick the frames whose sensor timestamps are closest together.
 */
class CaptureEngine(context: Context, private val inventory: CameraInventory) {

    class StartResult(val previewSize: Size, val syncReady: Boolean, val message: String)

    /** One lens streaming continuously into a reader (multi-device mode). */
    private class Stream(val lens: Lens, val reader: ImageReader) {
        val frames = ArrayDeque<YuvFrame>()
        @Volatile var armed = false
        @Volatile var seen = 0
    }

    private val manager: CameraManager = inventory.manager
    private val thread = HandlerThread("WiggleCam-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val mutex = Mutex()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var sweepReader: ImageReader? = null
    private var openedChars: CameraCharacteristics? = null

    private val extraDevices = mutableListOf<CameraDevice>()
    private val extraSessions = mutableListOf<CameraCaptureSession>()
    private var streams: List<Stream> = emptyList()
    private var streamsLogical = false
    @Volatile private var lostCamera: String? = null

    /** Human-readable log of the last attempt to set up simultaneous capture. */
    var syncReport: String = ""
        private set

    suspend fun start(texture: SurfaceTexture, mode: CaptureMode, lenses: List<Lens>): StartResult = mutex.withLock {
        closeInternal()
        var failure = ""
        if (mode == CaptureMode.SYNC && lenses.size >= 2) {
            val log = mutableListOf<String>()
            val parent = inventory.commonParent(lenses)
            if (parent != null) {
                try {
                    device = open(parent)
                    val pSize = preparePreview(parent, texture)
                    val ok = tryLogicalSync(lenses, log)
                    if (ok != null) { syncReport = log.joinToString("\n"); return StartResult(pSize, true, ok) }
                } catch (e: Exception) {
                    log += "Logical camera $parent: ${e.message}"
                }
                closeInternal()
            } else {
                log += "No logical camera hosts all of ${lenses.joinToString { it.zoomLabel }}"
            }
            val multi = tryMultiDevice(texture, lenses, log)
            syncReport = log.joinToString("\n")
            if (multi != null) return multi
            closeInternal()
            failure = "⚠ This phone would not fire ${lenses.joinToString(" + ") { it.zoomLabel }} together " +
                "(tried both methods; see Lens info). Try selecting only 1x + 3x."
        }

        val id = inventory.defaultBackId ?: error("No back camera")
        device = open(id)
        val pSize = preparePreview(id, texture)
        val surface = previewSurface!!
        val outputs = mutableListOf(OutputConfiguration(surface))
        if (mode == CaptureMode.SWEEP) {
            val yuv = openedChars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
            val s = chooseYuvSize(yuv, 1600) ?: Size(1280, 960)
            val r = ImageReader.newInstance(s.width, s.height, ImageFormat.YUV_420_888, 4)
            sweepReader = r
            outputs += OutputConfiguration(r.surface)
        }
        session = createSession(device!!, outputs)
        repeat(listOf(surface))
        val msg = when {
            failure.isNotEmpty() -> failure
            mode == CaptureMode.SWEEP -> "Sweep: press, then slide the phone ~10 cm sideways keeping the subject centred."
            mode == CaptureMode.SYNC -> "Pick at least two lenses."
            else -> "Lens sequence: each lens fires in turn (≈1 s each). Keep the subject still."
        }
        StartResult(pSize, false, msg)
    }

    /** Captures every selected lens at the same instant (whichever sync method is active). */
    suspend fun captureSync(deviceDeg: Int): Pair<List<CapturedFrame>, String> = mutex.withLock {
        if (streams.isEmpty()) error("Simultaneous capture is not set up")
        captureStreams(deviceDeg)
    }

    /** Opens each lens on its own and grabs one frame from each, in order. */
    suspend fun captureSequence(
        lenses: List<Lens>, deviceDeg: Int, progress: (String) -> Unit,
    ): Pair<List<CapturedFrame>, String> = mutex.withLock {
        closeInternal()
        val t0 = System.nanoTime()
        val frames = mutableListOf<CapturedFrame>()
        for ((i, lens) in lenses.withIndex()) {
            progress("Shooting ${lens.zoomLabel} (${i + 1}/${lenses.size})… hold still")
            val f = grabSingle(lens)
            frames += withContext(Dispatchers.Default) { frameOf(lens, f, deviceDeg) }
        }
        val secs = (System.nanoTime() - t0) / 1e9
        frames to String.format(Locale.US, "Sequential capture over %.1f s (not simultaneous)", secs)
    }

    /** Records frames while the user slides the phone, then keeps [count] evenly spaced ones. */
    suspend fun sweep(durationMs: Long, count: Int, deviceDeg: Int): Pair<List<CapturedFrame>, String> = mutex.withLock {
        val r = sweepReader ?: error("Sweep stream not ready")
        val surface = previewSurface ?: error("No preview")
        val buf = Collections.synchronizedList(mutableListOf<YuvFrame>())
        r.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            try { if (buf.size < MAX_SWEEP_FRAMES) buf.add(YuvFrame.copy(img)) } finally { img.close() }
        }, handler)
        repeat(listOf(surface, r.surface), lock3A = true)
        delay(durationMs)
        repeat(listOf(surface))
        delay(150)
        r.setOnImageAvailableListener(null, null)
        val all = synchronized(buf) { buf.toList() }
        if (all.size < 2) error("Only ${all.size} frames recorded")
        val n = count.coerceIn(2, all.size)
        val picks = (0 until n).map { all[(it * (all.size - 1).toFloat() / (n - 1)).roundToInt()] }
        val orientation = openedChars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val frames = withContext(Dispatchers.Default) {
            picks.mapIndexed { i, f ->
                CapturedFrame(f.toBitmap((orientation + deviceDeg) % 360), "sweep ${i + 1}", f.timestampNs, Float.NaN)
            }
        }
        frames to "Sweep: ${all.size} frames recorded, kept $n"
    }

    suspend fun stop() = mutex.withLock { closeInternal() }

    /** Non-suspending teardown for onDestroy. */
    fun shutdown() {
        closeInternal()
        thread.quitSafely()
    }

    // ------------------------------------------------------------- simultaneous setups

    /**
     * Candidate lens sets: the full selection first, then subsets that drop the hardest lens
     * (ultrawide / longest tele), ending with pairs that include the 1x lens.
     */
    private fun lensSets(lenses: List<Lens>): List<List<Lens>> {
        val out = mutableListOf(lenses)
        if (lenses.size > 3) {
            out += lenses.indices.map { skip -> lenses.filterIndexed { i, _ -> i != skip } }
                .sortedBy { set -> set.maxOf { it.zoom } / set.minOf { it.zoom } }
        }
        if (lenses.size > 2) {
            val pairs = lenses.indices.flatMap { i -> (i + 1 until lenses.size).map { j -> listOf(lenses[i], lenses[j]) } }
            out += pairs.sortedWith(compareBy<List<Lens>>(
                { p -> if (p.any { abs(it.zoom - 1.0) < 0.2 }) 0 else 1 },
                { p -> max(p[0].zoom, p[1].zoom) / min(p[0].zoom, p[1].zoom) },
            ))
        }
        return out
    }

    private suspend fun tryLogicalSync(lenses: List<Lens>, log: MutableList<String>): String? {
        val dev = device ?: return null
        val surface = previewSurface ?: return null
        var createBudget = 16
        var rejected = 0
        var deadSessions = 0
        val sets = lensSets(lenses)

        suspend fun attempt(set: List<Lens>, physicalPreview: Boolean, cap: Int, force: Boolean): String? {
            if (deadSessions >= 3) return null
            val readers = set.mapNotNull { l ->
                val s = chooseYuvSize(l.yuvSizes, cap) ?: return@mapNotNull null
                l to ImageReader.newInstance(s.width, s.height, ImageFormat.YUV_420_888, 4)
            }
            if (readers.size != set.size) { readers.forEach { it.second.close() }; return null }
            val outputs = mutableListOf(OutputConfiguration(surface).apply { if (physicalPreview) setPhysicalCameraId(set[0].id) })
            readers.forEach { (l, r) -> outputs += OutputConfiguration(r.surface).apply { setPhysicalCameraId(l.id) } }
            val supported = isSupported(dev, outputs)
            val shouldCreate = when {
                force -> createBudget > 0
                supported == true -> true
                supported == null -> createBudget > 0
                else -> false
            }
            if (!shouldCreate) { rejected++; readers.forEach { it.second.close() }; return null }
            if (supported != true) createBudget--
            val s = try {
                createSession(dev, outputs)
            } catch (e: Exception) {
                rejected++
                readers.forEach { it.second.close() }
                if (lostCamera != null) throw IllegalStateException("camera lost during setup")
                return null
            }
            session = s
            val desc = readers.joinToString(" + ") { (l, r) -> "${l.zoomLabel} ${r.width}x${r.height}" }
            val built = readers.map { (l, r) -> attachStream(l, r) }
            streams = built
            val dead = try {
                val req = physicalRequest(dev, set).apply {
                    addTarget(surface)
                    built.forEach { addTarget(it.reader.surface) }
                }.build()
                s.setRepeatingRequest(req, null, handler)
                awaitStreams(2500)
            } catch (e: Exception) {
                built
            }
            if (dead.isNotEmpty()) {
                log += "Logical camera accepted $desc but ${dead.joinToString { it.lens.zoomLabel }} sent no frames"
                runCatching { s.stopRepeating() }
                runCatching { s.close() }
                session = null
                built.forEach { runCatching { it.reader.close() } }
                streams = emptyList()
                deadSessions++
                return null
            }
            streamsLogical = true
            val partial = if (set.size < lenses.size) " (phone refused all ${lenses.size} at once)" else ""
            log += "Logical camera accepted: $desc${if (physicalPreview) ", preview on ${set[0].zoomLabel}" else ""}"
            return "✓ Simultaneous: $desc$partial"
        }

        for (set in sets) for (physicalPreview in listOf(false, true)) for (cap in SYNC_TIERS) {
            attempt(set, physicalPreview, cap, force = false)?.let { return it }
        }
        // The support query can be pessimistic on some HALs: really try a few small setups.
        for (set in sets.take(3)) for (cap in intArrayOf(1920, 1280, 640)) {
            attempt(set, false, cap, force = true)?.let { return it }
        }
        if (deadSessions > 0) log += "Gave up on the logical camera: it accepts setups but doesn't feed every lens"
        log += "Logical camera rejected $rejected stream combinations (sizes ${SYNC_TIERS.last()}–${SYNC_TIERS.first()}, " +
            "${sets.size} lens sets, preview on logical and physical)"
        return null
    }

    private suspend fun tryMultiDevice(texture: SurfaceTexture, lenses: List<Lens>, log: MutableList<String>): StartResult? {
        for (set in lensSets(lenses).take(4)) {
            closeInternal()
            lostCamera = null
            try {
                val opened = mutableListOf<Triple<Lens, CameraDevice, String?>>()
                val usedParents = mutableSetOf<String>()
                for (l in set) {
                    val direct = runCatching { open(l.id) }.getOrNull()
                    val entry = if (direct != null) {
                        Triple(l, direct, null)
                    } else {
                        val p = l.parents.firstOrNull { it !in usedParents }
                            ?: throw IllegalStateException("${l.zoomLabel} cannot be opened on its own")
                        usedParents += p
                        Triple(l, open(p), l.id)
                    }
                    opened += entry
                    if (device == null) device = entry.second else extraDevices += entry.second
                }
                val first = opened.first()
                val pSize = preparePreview(first.third?.let { first.second.id } ?: first.first.id, texture)
                val surface = previewSurface!!
                val built = mutableListOf<Stream>()
                for ((i, o) in opened.withIndex()) {
                    val (lens, dev, route) = o
                    val size = chooseYuvSize(lens.yuvSizes, 1920) ?: error("No YUV size for ${lens.zoomLabel}")
                    val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
                    built += attachStream(lens, reader)
                    streams = built.toList()
                    val outs = mutableListOf(OutputConfiguration(reader.surface).apply { route?.let { setPhysicalCameraId(it) } })
                    if (i == 0) outs.add(0, OutputConfiguration(surface))
                    val s = createSession(dev, outs)
                    if (i == 0) session = s else extraSessions += s
                    val req = (if (route != null) physicalRequest(dev, listOf(lens))
                    else dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).also {
                        applyAf(it, runCatching { manager.getCameraCharacteristics(dev.id) }.getOrNull())
                    }).apply {
                        addTarget(reader.surface)
                        if (i == 0) addTarget(surface)
                    }.build()
                    s.setRepeatingRequest(req, null, handler)
                }
                // Every lens must actually deliver frames, and none may have been evicted.
                val dead = awaitStreams(3000)
                if (lostCamera != null) error("camera $lostCamera was shut off when another lens opened")
                if (dead.isNotEmpty()) error("${dead.joinToString { it.lens.zoomLabel }} delivered no frames")
                streamsLogical = false
                val desc = set.joinToString(" + ") { it.zoomLabel }
                val partial = if (set.size < lenses.size) " (phone refused all ${lenses.size})" else ""
                log += "Multi-device accepted: $desc"
                return StartResult(pSize, true, "✓ Simultaneous ($desc, separate cameras, timestamp-matched)$partial")
            } catch (e: Exception) {
                log += "Multi-device ${set.joinToString("+") { it.zoomLabel }}: ${e.message}"
            }
        }
        return null
    }

    private fun attachStream(lens: Lens, reader: ImageReader): Stream {
        val stream = Stream(lens, reader)
        reader.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                stream.seen++
                if (stream.armed) synchronized(stream.frames) {
                    stream.frames.addLast(YuvFrame.copy(img))
                    while (stream.frames.size > 4) stream.frames.removeFirst()
                }
            } finally { img.close() }
        }, handler)
        return stream
    }

    /** Waits until every stream has delivered a few frames; returns the ones that didn't. */
    private suspend fun awaitStreams(timeoutMs: Long): List<Stream> {
        val start = streams.map { it.seen }
        withTimeoutOrNull(timeoutMs) {
            while (lostCamera == null && streams.withIndex().any { (i, s) -> s.seen - start[i] < 3 }) delay(20)
        }
        return streams.filterIndexed { i, s -> s.seen - start[i] < 3 }
    }

    private suspend fun captureStreams(deviceDeg: Int): Pair<List<CapturedFrame>, String> {
        streams.forEach { s -> synchronized(s.frames) { s.frames.clear() }; s.armed = true }
        try {
            val done = withTimeoutOrNull(4000) {
                while (streams.any { s -> synchronized(s.frames) { s.frames.size } < 3 }) delay(10)
            }
            if (done == null) {
                val dead = streams.filter { s -> synchronized(s.frames) { s.frames.isEmpty() } }
                error("No frames from ${dead.joinToString { it.lens.zoomLabel }.ifEmpty { "some lenses" }} — the camera stopped feeding them")
            }
        } finally {
            streams.forEach { it.armed = false }
        }
        val lists = streams.map { s -> synchronized(s.frames) { s.frames.toList() } }
        // Choose the frame set whose sensor timestamps are closest together.
        var best: List<YuvFrame>? = null
        var bestSkew = Long.MAX_VALUE
        for (anchor in lists[0]) {
            val pick = listOf(anchor) + lists.drop(1).map { l -> l.minByOrNull { abs(it.timestampNs - anchor.timestampNs) }!! }
            val skew = pick.maxOf { it.timestampNs } - pick.minOf { it.timestampNs }
            if (skew < bestSkew) { bestSkew = skew; best = pick }
        }
        val chosen = best ?: error("No frames")
        val frames = withContext(Dispatchers.Default) {
            streams.zip(chosen).map { (s, f) -> frameOf(s.lens, f, deviceDeg) }
        }
        val how = if (streamsLogical) "one logical camera" else "separate cameras"
        return frames to String.format(Locale.US, "Simultaneous (%s), frames matched within %.1f ms", how, bestSkew / 1e6)
    }

    // ---------------------------------------------------------------------------------

    private fun frameOf(lens: Lens, f: YuvFrame, deviceDeg: Int) = CapturedFrame(
        f.toBitmap((lens.sensorOrientation + deviceDeg) % 360),
        lens.zoomLabel, f.timestampNs, lens.pxPerTan(f.width),
    )

    private suspend fun grabSingle(lens: Lens): YuvFrame {
        val size = chooseYuvSize(lens.yuvSizes, SYNC_TIERS.first()) ?: error("No YUV size for lens ${lens.id}")
        val dev = open(lens.openId)
        device = dev
        if (openedChars == null) openedChars = runCatching { manager.getCameraCharacteristics(lens.openId) }.getOrNull()
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        try {
            val cfg = OutputConfiguration(reader.surface).apply { if (lens.logicalParent != null) setPhysicalCameraId(lens.id) }
            val s = createSession(dev, listOf(cfg))
            val result = CompletableDeferred<YuvFrame>()
            var seen = 0
            reader.setOnImageAvailableListener({ rd ->
                val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    seen++
                    if (seen >= WARMUP_FRAMES && !result.isCompleted) result.complete(YuvFrame.copy(img))
                } finally { img.close() }
            }, handler)
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                applyAf(this)
            }.build()
            s.setRepeatingRequest(req, null, handler)
            val frame = withTimeoutOrNull(8000) { result.await() } ?: error("${lens.zoomLabel} sent no frames")
            runCatching { s.stopRepeating() }
            s.close()
            return frame
        } finally {
            dev.close()
            if (device === dev) device = null
            reader.close()
        }
    }

    private fun preparePreview(cameraId: String, texture: SurfaceTexture): Size {
        val chars = manager.getCameraCharacteristics(cameraId)
        openedChars = chars
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        val four3 = sizes.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f && it.width <= 1440 }
        val size = four3.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { abs(it.width - 1440) } ?: Size(1440, 1080)
        texture.setDefaultBufferSize(size.width, size.height)
        previewSurface = Surface(texture)
        return size
    }

    /** Continuous AF plus lens-distortion correction (keeps ultrawide geometry consistent with the others). */
    private fun applyAf(b: CaptureRequest.Builder, chars: CameraCharacteristics? = openedChars) {
        val c = chars ?: return
        val modes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (modes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        val dist = c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
        if (dist?.contains(CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY) == true) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        }
    }

    /** Builds a request that also sets per-physical-lens AF and distortion correction where allowed. */
    private fun physicalRequest(dev: CameraDevice, lenses: List<Lens>): CaptureRequest.Builder {
        val b = runCatching {
            dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW, lenses.map { it.id }.toSet())
        }.getOrElse { return dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).also { applyAf(it) } }
        applyAf(b)
        for (l in lenses) runCatching {
            val c = manager.getCameraCharacteristics(l.id)
            val dist = c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
            if (dist?.contains(CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY) == true) {
                b.setPhysicalCameraKey(
                    CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY, l.id,
                )
            }
        }
        return b
    }

    private fun repeat(targets: List<Surface>, lock3A: Boolean = false) {
        val dev = device ?: return
        val s = session ?: return
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        targets.forEach { b.addTarget(it) }
        applyAf(b)
        if (lock3A) {
            b.set(CaptureRequest.CONTROL_AE_LOCK, true)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        s.setRepeatingRequest(b.build(), null, handler)
    }

    private fun isSupported(dev: CameraDevice, outputs: List<OutputConfiguration>): Boolean? = try {
        dev.isSessionConfigurationSupported(
            SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, NOOP_SESSION_CALLBACK)
        )
    } catch (e: UnsupportedOperationException) {
        null
    } catch (e: IllegalArgumentException) {
        false
    } catch (e: Exception) {
        null
    }

    @SuppressLint("MissingPermission")
    private suspend fun open(id: String): CameraDevice = suspendCancellableCoroutine { cont ->
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (cont.isActive) cont.resume(camera) else camera.close()
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera $id disconnected"))
                else lostCamera = id
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera $id error $error"))
                else lostCamera = id
            }
        }, handler)
    }

    private suspend fun createSession(dev: CameraDevice, outputs: List<OutputConfiguration>): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(s) else s.close()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Stream combination rejected"))
                    }
                },
            )
            dev.createCaptureSession(cfg)
        }

    private fun closeInternal() {
        extraSessions.forEach { runCatching { it.close() } }
        extraSessions.clear()
        runCatching { session?.close() }
        session = null
        extraDevices.forEach { runCatching { it.close() } }
        extraDevices.clear()
        runCatching { device?.close() }
        device = null
        streams.forEach { runCatching { it.reader.close() } }
        streams = emptyList()
        runCatching { sweepReader?.close() }
        sweepReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        openedChars = null
        lostCamera = null
    }

    companion object {
        /** Long-side caps tried in turn until the HAL accepts the multi-stream combination. */
        val SYNC_TIERS = intArrayOf(3264, 2560, 1920, 1440, 1280, 960, 640)
        const val WARMUP_FRAMES = 12
        const val MAX_SWEEP_FRAMES = 48
        private val NOOP_SESSION_CALLBACK = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {}
            override fun onConfigureFailed(session: CameraCaptureSession) {}
        }
    }
}
