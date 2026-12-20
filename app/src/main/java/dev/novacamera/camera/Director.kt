package dev.novacamera.camera

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max

/**
 * Live statistics of the preview luminance, from a coarse grid of the analysis stream (Y plane).
 * All fractions are of the frame area; log values are natural logs of normalised luma.
 */
data class SceneStats(
    val p01: Float, val p50: Float, val p99: Float,
    val clippedFraction: Float, val darkFraction: Float,
    /** Mean luma of the centre region / border region (> 1: bright subject, < 1: backlit). */
    val centreToBorder: Float,
    /** Mean luma of the top third / bottom two thirds (sky-like scenes are > 1). */
    val topToBottom: Float,
    /** Mean colourfulness of the top third: (B − R) normalised, > 0 suggests blue sky. */
    val topBlueness: Float
) {
    /** Usable dynamic range of the preview in stops (it is itself tone-mapped, so a lower bound). */
    val rangeStops get() = (p99 - p01) / ln(2f)

    companion object {
        /**
         * Builds stats from a grid of mean luma values (0..255) and optional mean chroma (Cb, Cr
         * centred at 0) per cell. Cells are row-major, [cols] × [rows].
         */
        fun fromGrid(luma: FloatArray, cols: Int, rows: Int, cb: FloatArray? = null, cr: FloatArray? = null): SceneStats {
            val logs = luma.map { ln((it / 255f).coerceAtLeast(1f / 512f)) }.sorted()
            fun q(f: Float) = logs[((logs.size - 1) * f).toInt()]
            var centre = 0f; var nc = 0; var border = 0f; var nb = 0; var top = 0f; var nt = 0; var bottom = 0f; var nbo = 0
            var blue = 0f
            for (r in 0 until rows) for (c in 0 until cols) {
                val v = luma[r * cols + c]
                val inCentre = c in cols / 4 until cols - cols / 4 && r in rows / 4 until rows - rows / 4
                if (inCentre) { centre += v; nc++ } else { border += v; nb++ }
                if (r < rows / 3) {
                    top += v; nt++
                    if (cb != null && cr != null) blue += (cb[r * cols + c] - cr[r * cols + c]) / 128f
                } else { bottom += v; nbo++ }
            }
            return SceneStats(
                q(0.01f), q(0.5f), q(0.99f),
                luma.count { it >= 250f }.toFloat() / luma.size, luma.count { it <= 12f }.toFloat() / luma.size,
                (centre / max(1, nc)) / max(1f, border / max(1, nb)), (top / max(1, nt)) / max(1f, bottom / max(1, nbo)),
                if (nt > 0) blue / nt else 0f
            )
        }
    }
}

enum class Scene(val label: String) {
    PEOPLE("People"), NIGHT("Night"), BACKLIT("Backlit"), HIGH_CONTRAST("High contrast"),
    CLOSE_UP("Close-up"), LANDSCAPE("Landscape"), STANDARD("")
}

enum class Guidance(val text: String) {
    TOO_CLOSE("Too close to focus — move back a little"),
    LOW_LIGHT("Low light — Night mode will be cleaner"),
    HOLD_STILL("Hold steady — slow shutter"),
    LEVEL("Level the horizon"),
    BACKLIT("Backlit subject — Nova HDR will lift it"),
    HEADROOM("Leave a little room above the head"),
    EDGE("Subject is cut by the frame edge"),
    MOVE_CLOSER("Digital zoom — move closer for more detail")
}

/** Everything the Director knows at one moment. Face rects are normalised view coordinates. */
data class DirectorInput(
    val stats: SceneStats?,
    val exposureNs: Long?, val iso: Int?, val aperture: Float = 1.8f,
    val faces: List<RectF> = emptyList(),
    /** Device roll in degrees relative to level (portrait-upright = 0), null if unknown. */
    val rollDegrees: Float? = null,
    val focusDiopters: Float? = null,
    val advice: List<Advice> = emptyList(),
    val mode: String = "Photo"
)

data class DirectorOutput(val scene: Scene, val guidance: Guidance?, val hdrStrength: Float, val hdrActive: Boolean, val ev100: Float?)

/**
 * Physically-grounded scene understanding and photographic guidance.
 * - Scene brightness EV100 = log2(N²/t) − log2(ISO/100): independent of how the camera exposed.
 * - Auto HDR strength grows with the measured range, clipped highlights and backlight.
 * - Guidance follows a fixed priority and is shown only when the evidence is strong.
 */
object Director {
    fun ev100(exposureNs: Long?, iso: Int?, aperture: Float): Float? {
        if (exposureNs == null || iso == null || exposureNs <= 0 || iso <= 0) return null
        val t = exposureNs / 1e9
        return (log2(aperture.toDouble() * aperture / t) - log2(iso / 100.0)).toFloat()
    }

    fun decide(i: DirectorInput): DirectorOutput {
        val ev = ev100(i.exposureNs, i.iso, i.aperture)
        val s = i.stats
        val face = i.faces.maxByOrNull { it.width() * it.height() }
        val backlit = s != null && s.clippedFraction > 0.03f && (s.centreToBorder < 0.6f || face != null && s.centreToBorder < 0.8f)
        val wide = s != null && (s.rangeStops > 6.5f || s.clippedFraction > 0.02f)
        val scene = when {
            ev != null && ev < 3f -> Scene.NIGHT
            face != null && face.width() * face.height() > 0.01f -> Scene.PEOPLE
            backlit -> Scene.BACKLIT
            i.focusDiopters != null && i.focusDiopters > 4f -> Scene.CLOSE_UP
            s != null && s.topToBottom > 1.25f && s.topBlueness > 0.04f && (ev ?: 0f) > 10f -> Scene.LANDSCAPE
            wide -> Scene.HIGH_CONTRAST
            else -> Scene.STANDARD
        }
        // HDR strength: baseline 0.5; up to 1 with range, clipping and backlight.
        var strength = 0.5f
        if (s != null) {
            strength += ((s.rangeStops - 5f) / 6f).coerceIn(0f, 0.3f)
            strength += (s.clippedFraction * 5f).coerceIn(0f, 0.2f)
        }
        if (backlit) strength += 0.15f
        strength = strength.coerceIn(0.3f, 1f)
        val hdrActive = backlit || wide

        val guidance = when {
            Advice.TOO_CLOSE in i.advice -> Guidance.TOO_CLOSE
            ev != null && ev < 2f && i.mode != "Night" -> Guidance.LOW_LIGHT
            Advice.HOLD_STILL in i.advice -> Guidance.HOLD_STILL
            i.rollDegrees != null && abs(i.rollDegrees) in 1.5f..12f && scene != Scene.CLOSE_UP && face == null -> Guidance.LEVEL
            backlit && face != null -> Guidance.BACKLIT
            face != null && face.top < 0.03f && face.height() < 0.5f -> Guidance.HEADROOM
            face != null && (face.left < 0.01f || face.right > 0.99f) -> Guidance.EDGE
            Advice.DIGITAL_ZOOM in i.advice -> Guidance.MOVE_CLOSER
            else -> null
        }
        return DirectorOutput(scene, guidance, strength, hdrActive, ev)
    }
}

/** Hysteresis for any value that should not flicker: change only after [stable] equal readings. */
class Debounce<T>(private val stable: Int = 4) {
    private var candidate: T? = null
    private var count = 0
    var value: T? = null
        private set

    fun update(v: T?): T? {
        if (v == candidate) count++ else { candidate = v; count = 1 }
        if (count >= stable) value = candidate
        return value
    }
}

/**
 * Maps a face rectangle from sensor coordinates (relative to the crop region) into normalised
 * coordinates of an upright portrait viewfinder that shows the centre [viewAspect] (w/h) of the
 * rotated stream. Back camera sensor orientation 90°, front 270° (+ mirror).
 */
fun faceToView(face: RectF, crop: RectF, sensorOrientation: Int, front: Boolean, viewAspect: Float): RectF {
    // Normalise to the crop region.
    var l = (face.left - crop.left) / crop.width(); var t = (face.top - crop.top) / crop.height()
    var r = (face.right - crop.left) / crop.width(); var b = (face.bottom - crop.top) / crop.height()
    // Rotate into the upright frame.
    val rot = if (front) (360 - sensorOrientation) % 360 else sensorOrientation
    when (rot) {
        90 -> { val nl = 1 - b; val nt = l; val nr = 1 - t; val nb = r; l = nl; t = nt; r = nr; b = nb }
        180 -> { val nl = 1 - r; val nt = 1 - b; val nr = 1 - l; val nb = 1 - t; l = nl; t = nt; r = nr; b = nb }
        270 -> { val nl = t; val nt = 1 - r; val nr = b; val nb = 1 - l; l = nl; t = nt; r = nr; b = nb }
    }
    if (front) { val nl = 1 - r; r = 1 - l; l = nl }
    // Upright stream aspect (w/h) after a 90/270 rotation of the sensor crop.
    val streamAspect = if (rot == 90 || rot == 270) crop.height() / crop.width() else crop.width() / crop.height()
    // FILL_CENTER: crop the stream to the view aspect.
    return if (viewAspect > streamAspect) {
        val visible = streamAspect / viewAspect; val off = (1 - visible) / 2
        RectF(l, (t - off) / visible, r, (b - off) / visible)
    } else {
        val visible = viewAspect / streamAspect; val off = (1 - visible) / 2
        RectF((l - off) / visible, t, (r - off) / visible, b)
    }
}

/** Smooth-zoom helper: perceptually even steps happen in log(zoom), not linear zoom. */
fun zoomForDial(start: Float, dragPx: Float, pxPerDoubling: Float, min: Float, max: Float): Float {
    if (pxPerDoubling <= 0f) return start
    return (start * Math.pow(2.0, (dragPx / pxPerDoubling).toDouble()).toFloat()).coerceIn(min, max)
}

/** Capture aspect ratios offered (width:height in portrait orientation). */
enum class AspectRatio(val label: String, val w: Int, val h: Int) {
    FOUR_THREE("3:4", 3, 4), NINE_SIXTEEN("9:16", 9, 16), SQUARE("1:1", 1, 1), FOUR_FIVE("4:5", 4, 5);
    fun next() = entries[(ordinal + 1) % entries.size]
    companion object { fun parse(n: String?) = entries.firstOrNull { it.name == n } ?: FOUR_THREE }
}

enum class TimerSetting(val seconds: Int, val label: String) {
    OFF(0, "Off"), THREE(3, "3s"), TEN(10, "10s");
    fun next() = entries[(ordinal + 1) % entries.size]
    companion object { fun parse(n: String?) = entries.firstOrNull { it.name == n } ?: OFF }
}

enum class HdrSetting(val label: String) {
    AUTO("HDR Auto"), ON("HDR On"), OFF("HDR Off");
    fun next() = entries[(ordinal + 1) % entries.size]
    companion object { fun parse(n: String?) = entries.firstOrNull { it.name == n } ?: AUTO }
}

/** The camera's main modes, in carousel order. Night/Portrait need the vendor extension. */
enum class CameraMode(val label: String, val vendorExtension: Int? = null) {
    NIGHT("Night", androidx.camera.extensions.ExtensionMode.NIGHT),
    PORTRAIT("Portrait", androidx.camera.extensions.ExtensionMode.BOKEH),
    PHOTO("Photo"), SOCIAL("Social"), VIDEO("Video"), RAW("RAW");

    val isStill get() = this != VIDEO
    companion object { fun parse(n: String?) = entries.firstOrNull { it.name == n } ?: PHOTO }
}

fun availableCameraModes(vendor: Set<Int>, raw: Boolean): List<CameraMode> = CameraMode.entries.filter { m ->
    when {
        m.vendorExtension != null -> m.vendorExtension in vendor
        m == CameraMode.RAW -> raw
        else -> true
    }
}

/** ln-domain helper kept for tests that compare stops. */
internal fun stops(ratio: Float) = ln(ratio) / ln(2f)
