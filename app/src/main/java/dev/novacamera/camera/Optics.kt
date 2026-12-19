package dev.novacamera.camera

import kotlin.math.sqrt

/**
 * Geometric description of one physical camera module, from Camera2 characteristics.
 *
 * Field of view depends on focal length f and sensor diagonal d: tan(θ/2) = d / 2f. Two modules
 * therefore frame alike at zoom ratio (f₂/d₂)/(f₁/d₁) relative to each other. The 35 mm-equivalent
 * focal length uses the 43.27 mm full-frame diagonal.
 */
data class LensModel(
    val id: String,
    val focalMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    /** Closest focus in diopters (1/m); 0 means fixed focus. */
    val minFocusDiopters: Float,
    val hasOis: Boolean
) {
    val sensorDiagonalMm get() = sqrt(sensorWidthMm * sensorWidthMm + sensorHeightMm * sensorHeightMm)
    val equivalentFocalMm get() = if (sensorDiagonalMm > 0f) focalMm * FULL_FRAME_DIAGONAL / sensorDiagonalMm else Float.NaN
    val closestFocusCm get() = if (minFocusDiopters > 0f) 100f / minFocusDiopters else Float.POSITIVE_INFINITY

    /** Zoom ratio at which this module frames like [reference] at 1×. */
    fun nativeRatio(reference: LensModel): Float = equivalentFocalMm / reference.equivalentFocalMm

    companion object {
        const val FULL_FRAME_DIAGONAL = 43.27f
    }
}

/**
 * How much of the requested zoom is digital: requested ratio divided by the active module's
 * native ratio. 1.0 = pure optics; 3.3 at 10× on a 3× telephoto means the output is upsampled
 * from ~1/11 of the sensor area (3.3² ≈ 11), which cannot contain detail the optics didn't record.
 */
fun cropFactor(zoom: Float?, nativeRatio: Float?): Float? {
    if (zoom == null || nativeRatio == null || !zoom.isFinite() || !nativeRatio.isFinite() || nativeRatio <= 0f) return null
    return (zoom / nativeRatio).coerceAtLeast(1f)
}

/** Advice the viewfinder can show. Priority order = declaration order. */
enum class Advice(val text: String) {
    TOO_CLOSE("Too close to focus — move back a little"),
    HOLD_STILL("Hold steady — slow shutter"),
    DIGITAL_ZOOM("Digital zoom — move closer for more detail")
}

/** CaptureResult.CONTROL_AF_STATE values (stable public constants). */
object AfState {
    const val INACTIVE = 0
    const val PASSIVE_SCAN = 1
    const val PASSIVE_FOCUSED = 2
    const val ACTIVE_SCAN = 3
    const val FOCUSED_LOCKED = 4
    const val NOT_FOCUSED_LOCKED = 5
    const val PASSIVE_UNFOCUSED = 6
}

/**
 * Physics-based capture warnings.
 * - TOO_CLOSE: the lens sits at (≥97 % of) its closest focus and AF reports it cannot focus.
 * - HOLD_STILL: handheld reciprocal rule t > k / f_eq, with k = 1 without OIS and k = 4 with OIS
 *   (~2 stops of stabilisation), f_eq including the digital crop.
 * - DIGITAL_ZOOM: crop factor ≥ 2.5, i.e. less than 1/6 of the module's pixels form the image.
 */
fun adviceFor(
    lens: LensModel?, crop: Float?, afState: Int?, focusDiopters: Float?, exposureNs: Long?
): List<Advice> {
    val out = mutableListOf<Advice>()
    if (lens != null && lens.minFocusDiopters > 0f && focusDiopters != null &&
        focusDiopters >= 0.97f * lens.minFocusDiopters &&
        (afState == AfState.NOT_FOCUSED_LOCKED || afState == AfState.PASSIVE_UNFOCUSED)) {
        out += Advice.TOO_CLOSE
    }
    if (lens != null && exposureNs != null && lens.equivalentFocalMm.isFinite()) {
        val feq = lens.equivalentFocalMm * (crop ?: 1f)
        val k = if (lens.hasOis) 4.0 else 1.0
        if (exposureNs / 1e9 > k / feq) out += Advice.HOLD_STILL
    }
    if (crop != null && crop >= 2.5f) out += Advice.DIGITAL_ZOOM
    return out
}

/**
 * Hysteresis so advice doesn't flicker: show after [showAfter] consecutive observations,
 * hide after [hideAfter] consecutive observations without it.
 */
class AdviceFilter(private val showAfter: Int = 3, private val hideAfter: Int = 5) {
    private val seen = mutableMapOf<Advice, Int>()
    private val missing = mutableMapOf<Advice, Int>()
    private val active = linkedSetOf<Advice>()

    fun update(observed: List<Advice>): Advice? {
        for (a in Advice.entries) {
            if (a in observed) {
                seen[a] = (seen[a] ?: 0) + 1
                missing[a] = 0
                if ((seen[a] ?: 0) >= showAfter) active += a
            } else {
                missing[a] = (missing[a] ?: 0) + 1
                seen[a] = 0
                if ((missing[a] ?: 0) >= hideAfter) active -= a
            }
        }
        return Advice.entries.firstOrNull { it in active }
    }

    fun reset() { seen.clear(); missing.clear(); active.clear() }
}
