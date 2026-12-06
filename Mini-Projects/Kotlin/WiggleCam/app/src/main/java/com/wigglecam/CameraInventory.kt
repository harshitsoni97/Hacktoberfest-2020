package com.wigglecam

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.tan

/**
 * One physical lens on the back of the phone.
 *
 * [id] is the camera id of the physical sensor. When the lens belongs to one or more
 * logical multi-cameras, [parents] lists them (largest group first): opening a parent and
 * routing a stream to this physical id is what makes truly simultaneous capture possible.
 */
class Lens(
    val id: String,
    val parents: List<String>,
    val focalMm: Float,
    val sensorWmm: Float,
    val sensorHmm: Float,
    val sensorOrientation: Int,
    val pose: FloatArray?,
    val yuvSizes: List<Size>,
    val hidden: Boolean,
) {
    val logicalParent: String? get() = parents.firstOrNull()
    val openId: String get() = logicalParent ?: id
    val hfovRad: Double = 2.0 * atan(sensorWmm / (2.0 * focalMm))
    val hfovDeg: Double get() = Math.toDegrees(hfovRad)
    val eq35mm: Double = focalMm * 43.27 / hypot(sensorWmm, sensorHmm)
    var zoom: Double = 1.0

    val zoomLabel: String
        get() {
            val z = if (zoom >= 0.95) String.format(Locale.US, "%.0f", zoom) else String.format(Locale.US, "%.1f", zoom)
            return "${z}x"
        }

    /** Pixels per unit of tan(angle) for a frame of [nativeWidth] (sensor orientation). */
    fun pxPerTan(nativeWidth: Int): Float = (nativeWidth / tan(hfovRad / 2.0)).toFloat()
}

class CameraInventory(context: Context) {
    val manager: CameraManager = context.getSystemService(CameraManager::class.java)
    val lenses: List<Lens>
    val defaultBackId: String?
    /** logical camera id -> physical ids */
    val logicalGroups: Map<String, List<String>>
    private val hiddenIds: List<String>

    init {
        val listed = manager.cameraIdList.toList()
        // Some OEMs (Samsung included) keep extra lenses out of cameraIdList but still answer for them.
        hiddenIds = (0..63).map { it.toString() }.filter { id ->
            id !in listed && runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        }

        val groups = LinkedHashMap<String, List<String>>()
        val standalone = mutableListOf<String>()
        var firstBack: String? = null
        for (id in listed + hiddenIds) {
            val c = chars(id) ?: continue
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            if (firstBack == null && id in listed) firstBack = id
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val logical = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val phys = if (logical) c.physicalCameraIds.toList() else emptyList()
            if (phys.isNotEmpty()) groups[id] = phys else standalone += id
        }
        defaultBackId = firstBack ?: standalone.firstOrNull() ?: groups.keys.firstOrNull()
        logicalGroups = groups

        val parentsOf = LinkedHashMap<String, MutableList<String>>()
        groups.forEach { (lid, phys) -> phys.forEach { parentsOf.getOrPut(it) { mutableListOf() } += lid } }
        val ids = LinkedHashSet<String>().apply { addAll(parentsOf.keys); addAll(standalone) }

        val found = ids.mapNotNull { id ->
            val c = chars(id) ?: return@mapNotNull null
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return@mapNotNull null
            val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return@mapNotNull null
            val yuv = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
            Lens(
                id = id,
                parents = (parentsOf[id] ?: emptyList()).sortedByDescending { groups[it]?.size ?: 0 },
                focalMm = focal,
                sensorWmm = size.width,
                sensorHmm = size.height,
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                pose = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION),
                yuvSizes = yuv,
                hidden = id in hiddenIds,
            )
        }
        // Main (1x) lens = the one whose field of view is closest to ~80 degrees.
        val main = found.minByOrNull { abs(it.hfovDeg - 80.0) }
        if (main != null) found.forEach { it.zoom = tan(main.hfovRad / 2) / tan(it.hfovRad / 2) }
        lenses = found.sortedBy { it.zoom }
    }

    private fun chars(id: String): CameraCharacteristics? =
        runCatching { manager.getCameraCharacteristics(id) }.getOrNull()

    fun lens(id: String): Lens? = lenses.firstOrNull { it.id == id }

    /** A logical camera that hosts every lens in [selection], or null if there is none. */
    fun commonParent(selection: List<Lens>): String? {
        if (selection.isEmpty()) return null
        var common: List<String> = selection.first().parents
        for (l in selection.drop(1)) common = common.filter { it in l.parents }
        return common.firstOrNull()
    }

    fun describe(): String = buildString {
        appendLine("Back cameras listed: ${manager.cameraIdList.joinToString()}")
        if (hiddenIds.isNotEmpty()) appendLine("Unlisted back ids that answer: ${hiddenIds.joinToString()}")
        appendLine("Default back camera: $defaultBackId")
        appendLine()
        if (logicalGroups.isEmpty()) {
            appendLine("No logical multi-camera exposes its physical lenses to apps.")
            appendLine("Lens sync is unavailable: use Lens sequence or Sweep.")
        }
        logicalGroups.forEach { (lid, phys) ->
            val sync = when (chars(lid)?.get(CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE)) {
                CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_CALIBRATED -> "hardware-synced"
                CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE -> "approx. synced"
                else -> "sync unknown"
            }
            appendLine("Logical $lid -> physical ${phys.joinToString()} ($sync)")
        }
        appendLine()
        for (l in lenses) {
            appendLine(
                String.format(
                    Locale.US, "%s  id=%s  f=%.2fmm (~%.0fmm eq)  HFOV %.0f°  sensor %.1fx%.1fmm",
                    l.zoomLabel, l.id, l.focalMm, l.eq35mm, l.hfovDeg, l.sensorWmm, l.sensorHmm,
                )
            )
            appendLine("    via: ${if (l.parents.isEmpty()) "standalone" else "logical " + l.parents.joinToString()}${if (l.hidden) " (hidden id)" else ""}")
            l.pose?.let { appendLine(String.format(Locale.US, "    pose t = (%.1f, %.1f, %.1f) mm", it[0] * 1000, it[1] * 1000, it[2] * 1000)) }
            appendLine("    max YUV: ${l.yuvSizes.maxByOrNull { it.width * it.height } ?: "none"}")
        }
    }
}

/** Largest YUV size whose long side is <= [maxSide], preferring 4:3. */
fun chooseYuvSize(sizes: List<Size>, maxSide: Int): Size? {
    val fit = sizes.filter { maxOf(it.width, it.height) <= maxSide }
    val fourThree = fit.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f }
    return (fourThree.ifEmpty { fit }).maxByOrNull { it.width.toLong() * it.height }
}
