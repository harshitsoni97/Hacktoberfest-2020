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
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt

enum class CaptureMode { SYNC, SEQUENCE, SWEEP }

/**
 * Owns the camera. Every public call is serialised with a mutex so preview restarts,
 * captures and shutdowns never overlap.
 */
class CaptureEngine(context: Context, private val inventory: CameraInventory) {

    class StartResult(val previewSize: Size, val syncReady: Boolean, val message: String)

    private val manager: CameraManager = inventory.manager
    private val thread = HandlerThread("WiggleCam-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val mutex = Mutex()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var syncReaders: List<Pair<Lens, ImageReader>> = emptyList()
    private var sweepReader: ImageReader? = null
    private var openedChars: CameraCharacteristics? = null

    suspend fun start(texture: SurfaceTexture, mode: CaptureMode, lenses: List<Lens>): StartResult = mutex.withLock {
        closeInternal()
        val parent = if (mode == CaptureMode.SYNC && lenses.size >= 2) inventory.commonParent(lenses) else null
        if (parent != null) {
            val dev = open(parent)
            val pSize = preparePreview(parent, texture)
            val surface = previewSurface!!
            for (cap in SYNC_TIERS) {
                val readers = lenses.mapNotNull { l ->
                    val s = chooseYuvSize(l.yuvSizes, cap) ?: return@mapNotNull null
                    l to ImageReader.newInstance(s.width, s.height, ImageFormat.YUV_420_888, 2)
                }
                if (readers.size != lenses.size) { readers.forEach { it.second.close() }; continue }
                val outputs = mutableListOf(OutputConfiguration(surface))
                readers.forEach { (l, r) -> outputs += OutputConfiguration(r.surface).apply { setPhysicalCameraId(l.id) } }
                if (isSupported(dev, outputs) == false) { readers.forEach { it.second.close() }; continue }
                val s = try {
                    createSession(dev, outputs)
                } catch (e: Exception) {
                    readers.forEach { it.second.close() }; continue
                }
                session = s
                syncReaders = readers
                repeat(listOf(surface))
                val desc = readers.joinToString { (l, r) -> "${l.zoomLabel} ${r.width}x${r.height}" }
                return StartResult(pSize, true, "Sync ready via logical camera $parent: $desc")
            }
            session = createSession(dev, listOf(OutputConfiguration(surface)))
            repeat(listOf(surface))
            return StartResult(
                pSize, false,
                "The camera HAL refused to stream these lenses together, so they will be shot one after another. Keep the subject still.",
            )
        }

        val id = inventory.defaultBackId ?: error("No back camera")
        val dev = open(id)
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
        session = createSession(dev, outputs)
        repeat(listOf(surface))
        val msg = when {
            mode == CaptureMode.SWEEP -> "Sweep: press, then slide the phone ~10 cm sideways keeping the subject centred."
            mode == CaptureMode.SYNC && lenses.size < 2 -> "Pick at least two lenses."
            mode == CaptureMode.SYNC -> "These lenses don't share a logical camera, so they will be shot one after another."
            else -> "Lens sequence: each lens fires in turn (≈1 s each). Keep the subject still."
        }
        StartResult(pSize, false, msg)
    }

    /** One capture request that hits every physical stream at once. */
    suspend fun captureSync(deviceDeg: Int): Pair<List<CapturedFrame>, String> = mutex.withLock {
        val dev = device ?: error("Camera closed")
        val s = session ?: error("No session")
        val surface = previewSurface ?: error("No preview")
        val waits = syncReaders.map { (lens, reader) ->
            val d = CompletableDeferred<YuvFrame>()
            reader.setOnImageAvailableListener({ rd ->
                val img = rd.acquireNextImage() ?: return@setOnImageAvailableListener
                try { if (!d.isCompleted) d.complete(YuvFrame.copy(img)) } finally { img.close() }
            }, handler)
            lens to d
        }
        val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(surface)
            syncReaders.forEach { addTarget(it.second.surface) }
        }.build()
        s.capture(req, null, handler)
        val yuv = withTimeout(6000) { waits.map { it.second.await() } }
        val skewMs = (yuv.maxOf { it.timestampNs } - yuv.minOf { it.timestampNs }) / 1e6
        val frames = withContext(Dispatchers.Default) {
            waits.zip(yuv).map { (w, f) -> frameOf(w.first, f, deviceDeg) }
        }
        frames to String.format(Locale.US, "Synchronised capture, sensor timestamp spread %.1f ms", skewMs)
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
        frames to String.format(Locale.US, "Sequential capture over %.1f s", secs)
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

    // ---------------------------------------------------------------------------------

    private fun frameOf(lens: Lens, f: YuvFrame, deviceDeg: Int) = CapturedFrame(
        f.toBitmap((lens.sensorOrientation + deviceDeg) % 360),
        lens.zoomLabel, f.timestampNs, lens.pxPerTan(f.width),
    )

    private suspend fun grabSingle(lens: Lens): YuvFrame {
        val size = chooseYuvSize(lens.yuvSizes, SYNC_TIERS.first()) ?: error("No YUV size for lens ${lens.id}")
        val dev = open(lens.openId)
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
            val frame = withTimeout(8000) { result.await() }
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

    private fun applyAf(b: CaptureRequest.Builder) {
        val modes = openedChars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return
        if (modes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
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
    }

    @SuppressLint("MissingPermission")
    private suspend fun open(id: String): CameraDevice {
        if (openedChars == null) openedChars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
        val dev = suspendCancellableCoroutine { cont ->
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera $id disconnected"))
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera $id error $error"))
                }
            }, handler)
        }
        device = dev
        return dev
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
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        syncReaders.forEach { runCatching { it.second.close() } }
        syncReaders = emptyList()
        runCatching { sweepReader?.close() }
        sweepReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        openedChars = null
    }

    companion object {
        /** Long-side caps tried in turn until the HAL accepts the multi-stream combination. */
        val SYNC_TIERS = intArrayOf(3264, 2560, 1920, 1280)
        const val WARMUP_FRAMES = 12
        const val MAX_SWEEP_FRAMES = 48
        private val NOOP_SESSION_CALLBACK = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {}
            override fun onConfigureFailed(session: CameraCaptureSession) {}
        }
    }
}
