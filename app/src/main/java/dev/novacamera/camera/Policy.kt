package dev.novacamera.camera

import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.extensions.ExtensionMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Still-capture strategies exposed to the user. FAST stays the default until the
 * owner's S24 measurements show another mode is consistently better.
 */
@OptIn(markerClass = [ExperimentalZeroShutterLag::class])
enum class CaptureMode(val label: String, val cameraXMode: Int, val vendorExtension: Int? = null) {
    FAST("Fast", ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY),
    QUALITY("Quality", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY),
    INSTANT("Instant", ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG),
    /** Sensor RAW (DNG) plus the ISP JPEG of the same frame: the baseline for our own rendering. */
    RAW("RAW", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY),
    // Device-maker multi-frame processing exposed through Android Camera Extensions.
    // The owner's S24 (Exynos, Android 17) reports NIGHT, BOKEH and FACE_RETOUCH; no AUTO/HDR.
    NIGHT("Night", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, ExtensionMode.NIGHT),
    PORTRAIT("Portrait", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, ExtensionMode.BOKEH),
    SMART("Smart", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, ExtensionMode.AUTO),
    HDR("HDR+", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, ExtensionMode.HDR);

    val isVendor get() = vendorExtension != null

    /** Multi-frame vendor modes and RAW (one RAW buffer on the S24) allow one outstanding capture. */
    val maxInFlight get() = if (isVendor || this == RAW) 1 else 2

    companion object {
        fun parse(name: String?) = entries.firstOrNull { it.name == name } ?: FAST
    }
}

/**
 * How "Instant" is achieved. CameraX ZSL needs PRIVATE reprocessing, which the S24's logical
 * back camera does not advertise; its HAL does accept CONTROL_ENABLE_ZSL, which lets the HAL
 * pick an already-captured frame for a STILL_CAPTURE request.
 */
enum class InstantStrategy { CAMERAX_ZSL, HAL_ZSL_HINT, NONE }

fun instantStrategy(cameraXZsl: Boolean, halZslKey: Boolean) = when {
    cameraXZsl -> InstantStrategy.CAMERAX_ZSL
    halZslKey -> InstantStrategy.HAL_ZSL_HINT
    else -> InstantStrategy.NONE
}

/**
 * Modes the bound camera can run. ZSL needs PRIVATE reprocessing, which CameraX reports per
 * camera; vendor modes appear only when the extension is available for this camera.
 */
fun availableModes(zslSupported: Boolean, vendor: Set<Int> = emptySet(), raw: Boolean = false): List<CaptureMode> =
    CaptureMode.entries.filter { mode ->
        when {
            mode == CaptureMode.INSTANT -> zslSupported
            mode == CaptureMode.RAW -> raw
            mode.vendorExtension != null -> mode.vendorExtension in vendor
            else -> true
        }
    }

fun nextMode(current: CaptureMode, modes: List<CaptureMode>): CaptureMode {
    if (modes.isEmpty()) return CaptureMode.FAST
    val i = modes.indexOf(current)
    return modes[(i + 1).mod(modes.size)]
}

/** Resolves the requested mode against the camera's modes, explaining any fallback. */
fun resolveMode(requested: CaptureMode, modes: List<CaptureMode>): Pair<CaptureMode, String?> =
    if (requested in modes) requested to null
    else CaptureMode.FAST to "${requested.label} isn't available on this camera"

enum class FlashSetting(val label: String, val cameraXMode: Int) {
    OFF("Flash off", ImageCapture.FLASH_MODE_OFF),
    AUTO("Flash auto", ImageCapture.FLASH_MODE_AUTO),
    ON("Flash on", ImageCapture.FLASH_MODE_ON);

    fun next() = entries[(ordinal + 1) % entries.size]

    companion object {
        fun parse(name: String?) = entries.firstOrNull { it.name == name } ?: OFF
    }
}

/**
 * Zoom stops shown above the shutter. Ratios are requests to the logical camera; the HAL
 * decides which physical module serves them (e.g. it may crop the main sensor at 3x when the
 * subject is closer than the telephoto's minimum focus distance).
 */
fun zoomPresets(min: Float, max: Float): List<Float> {
    if (!min.isFinite() || !max.isFinite() || max < min) return listOf(1f)
    val wide = if (min < 0.95f) (min * 10).roundToInt() / 10f else null
    val stops = listOfNotNull(wide?.coerceAtLeast(min), 1f, 2f, 3f, 10f)
    return stops.filter { it >= min - 1e-3f && it <= max + 1e-3f }.distinct()
}

fun zoomLabel(ratio: Float): String {
    val text = if (abs(ratio - ratio.roundToInt()) < 0.05f) ratio.roundToInt().toString()
    else String.format(Locale.US, "%.1f", ratio)
    return text + "×"
}

/** The preset that the current zoom ratio represents, if it is within 4 % of one. */
fun activePreset(ratio: Float, presets: List<Float>): Float? =
    presets.minByOrNull { abs(it - ratio) }?.takeIf { abs(it - ratio) <= it * 0.04f }

/** Exposure compensation index rendered in EV, e.g. "+0.7 EV". */
fun evLabel(index: Int, stepNumerator: Int, stepDenominator: Int): String {
    if (stepDenominator == 0) return "0 EV"
    val ev = index.toDouble() * stepNumerator / stepDenominator
    if (abs(ev) < 0.05) return "0 EV"
    return String.format(Locale.US, "%+.1f EV", ev)
}

/** Converts a vertical drag (pixels, up = positive) into an EV index change. */
fun evIndexForDrag(start: Int, dragUpPx: Float, pxPerStep: Float, range: IntRange): Int {
    if (pxPerStep <= 0f || range.isEmpty()) return start
    return (start + (dragUpPx / pxPerStep).roundToInt()).coerceIn(range)
}

/** Rotation for on-screen controls in a portrait-locked UI so they stay upright. */
fun iconRotation(surfaceRotation: Int): Float = when (surfaceRotation) {
    Surface.ROTATION_90 -> 90f
    Surface.ROTATION_180 -> 180f
    Surface.ROTATION_270 -> -90f
    else -> 0f
}

/** Shortest animation target from the current angle to the desired one. */
fun shortestRotation(current: Float, target: Float): Float {
    var delta = (target - current) % 360f
    if (delta > 180f) delta -= 360f
    if (delta < -180f) delta += 360f
    return current + delta
}

fun photoName(epochMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
    val format = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).apply { timeZone = zone }
    return "NOVA_" + format.format(Date(epochMs))
}

/** Shutter sound is mandatory in some regions; otherwise follow the ringer like a system camera. */
fun shouldPlayShutterSound(mandatory: Boolean, ringerNormal: Boolean) = mandatory || ringerNormal

/** Small ring buffer of latencies per key with nearest-rank percentiles. */
class LatencyStats(private val capacity: Int = 64) {
    data class Summary(val count: Int, val median: Long, val p95: Long, val min: Long, val max: Long)

    private val samples = linkedMapOf<String, ArrayDeque<Long>>()

    @Synchronized fun add(key: String, ms: Long) {
        if (ms < 0) return
        val queue = samples.getOrPut(key) { ArrayDeque() }
        queue.addLast(ms)
        while (queue.size > capacity) queue.removeFirst()
    }

    @Synchronized fun summary(key: String): Summary? {
        val sorted = samples[key]?.sorted()?.takeIf { it.isNotEmpty() } ?: return null
        return Summary(sorted.size, percentile(sorted, 50.0), percentile(sorted, 95.0), sorted.first(), sorted.last())
    }

    @Synchronized fun keys(): List<String> = samples.keys.toList()

    companion object {
        fun percentile(sorted: List<Long>, p: Double): Long {
            require(sorted.isNotEmpty())
            val rank = kotlin.math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}
