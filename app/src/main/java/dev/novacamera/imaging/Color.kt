package dev.novacamera.imaging

import kotlin.math.abs
import kotlin.math.pow

/** 3×3 matrix, row-major, double precision (colour transforms are ill-conditioned enough). */
class Mat3(val m: DoubleArray) {
    init { require(m.size == 9) }

    operator fun times(o: Mat3) = Mat3(DoubleArray(9) { i ->
        val r = i / 3; val c = i % 3
        m[r * 3] * o.m[c] + m[r * 3 + 1] * o.m[3 + c] + m[r * 3 + 2] * o.m[6 + c]
    })

    operator fun times(v: DoubleArray) = doubleArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2])

    fun det() = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    /** Inverse via the adjugate; refuses near-singular matrices instead of returning garbage. */
    fun inverse(): Mat3 {
        val d = det()
        require(abs(d) > 1e-12) { "singular colour matrix" }
        val a = m
        return Mat3(doubleArrayOf(
            (a[4] * a[8] - a[5] * a[7]) / d, (a[2] * a[7] - a[1] * a[8]) / d, (a[1] * a[5] - a[2] * a[4]) / d,
            (a[5] * a[6] - a[3] * a[8]) / d, (a[0] * a[8] - a[2] * a[6]) / d, (a[2] * a[3] - a[0] * a[5]) / d,
            (a[3] * a[7] - a[4] * a[6]) / d, (a[1] * a[6] - a[0] * a[7]) / d, (a[0] * a[4] - a[1] * a[3]) / d))
    }

    fun lerp(o: Mat3, t: Double) = Mat3(DoubleArray(9) { m[it] * (1 - t) + o.m[it] * t })

    companion object {
        val IDENTITY = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        fun diag(v: DoubleArray) = Mat3(doubleArrayOf(v[0], 0.0, 0.0, 0.0, v[1], 0.0, 0.0, 0.0, v[2]))

        /** XYZ (D50) → linear sRGB (D65), Bradford-adapted (Lindbloom). */
        val XYZ_D50_TO_SRGB = Mat3(doubleArrayOf(
            3.1338561, -1.6168667, -0.4906146,
            -0.9787684, 1.9161415, 0.0334540,
            0.0719453, -0.2289914, 1.4052427))

        /** Bradford chromatic adaptation D50 → D65. */
        val BRADFORD_D50_TO_D65 = Mat3(doubleArrayOf(
            0.9555766, -0.0230393, 0.0631636,
            -0.0282895, 1.0099416, 0.0210077,
            0.0122982, -0.0204830, 1.3299098))

        /** XYZ (D65) → linear Display P3. */
        val XYZ_D65_TO_P3 = Mat3(doubleArrayOf(
            2.4934969, -0.9313836, -0.4027108,
            -0.8294890, 1.7626641, 0.0236247,
            0.0358458, -0.0761724, 0.9568845))

        val XYZ_D50_TO_P3 = XYZ_D65_TO_P3 * BRADFORD_D50_TO_D65
    }
}

/** Correlated colour temperature of the standard EXIF/DNG light-source codes used by Camera2. */
fun illuminantCct(code: Int): Double? = when (code) {
    17, 3 -> 2856.0      // Standard A / tungsten
    18 -> 4874.0         // B
    19 -> 6774.0         // C
    20, 1, 4, 9 -> 5503.0 // D55, daylight, flash, fine weather
    21, 10 -> 6504.0     // D65, cloudy
    22, 11 -> 7504.0     // D75, shade
    23 -> 5003.0         // D50
    24 -> 3200.0         // ISO studio tungsten
    12 -> 6430.0         // daylight fluorescent
    13 -> 5003.0         // day white fluorescent
    14 -> 4230.0         // cool white fluorescent
    15 -> 3450.0         // white fluorescent
    else -> null
}

/** McCamy's cubic approximation of CCT from CIE 1931 xy (good to a few K from 2000–12500 K). */
fun cctFromXy(x: Double, y: Double): Double {
    val n = (x - 0.3320) / (0.1858 - y)
    return 449 * n.pow(3) + 3525 * n * n + 6823.3 * n + 5520.33
}

/**
 * Camera calibration in DNG terms (Camera2 equivalents in brackets):
 * colorMatrix = XYZ→reference camera [SENSOR_COLOR_TRANSFORMi], forwardMatrix = white-balanced
 * reference camera→XYZ D50 [SENSOR_FORWARD_MATRIXi], calibration = reference→this unit
 * [SENSOR_CALIBRATION_TRANSFORMi], for illuminants [SENSOR_REFERENCE_ILLUMINANTi].
 */
data class ColorCalibration(
    val colorMatrix1: Mat3, val colorMatrix2: Mat3,
    /** Optional (DNG 1.2+). Without them the ColorMatrix path with Bradford adaptation is used. */
    val forwardMatrix1: Mat3?, val forwardMatrix2: Mat3?,
    val calibration1: Mat3 = Mat3.IDENTITY, val calibration2: Mat3 = Mat3.IDENTITY,
    val cct1: Double, val cct2: Double
) {
    /**
     * Interpolation weight for illuminant 1, linear in inverse CCT (mired), per the DNG spec.
     * Clamped outside [cct1, cct2].
     */
    fun weight(cct: Double): Double {
        val lo = minOf(cct1, cct2); val hi = maxOf(cct1, cct2)
        val t = cct.coerceIn(lo, hi)
        if (hi - lo < 1.0) return 1.0
        val g = (1 / t - 1 / hi) / (1 / lo - 1 / hi) // 1 at the low-CCT illuminant
        return if (cct1 <= cct2) g else 1 - g
    }

    /**
     * Finds the CCT whose interpolated colour matrix maps to the as-shot neutral, by fixed-point
     * iteration (converges in a few steps because the weight varies slowly with CCT).
     */
    fun estimateCct(neutral: DoubleArray): Double {
        var cct = (cct1 + cct2) / 2
        repeat(8) {
            val w = weight(cct)
            val xyzToCamera = calibration1.lerp(calibration2, 1 - w) * colorMatrix1.lerp(colorMatrix2, 1 - w)
            val xyz = xyzToCamera.inverse() * neutral
            val s = xyz.sum()
            if (s <= 1e-9 || !s.isFinite()) return cct
            val next = cctFromXy(xyz[0] / s, xyz[1] / s)
            if (!next.isFinite()) return cct
            if (abs(next - cct) < 1.0) return next.coerceIn(1500.0, 20000.0)
            cct = next.coerceIn(1500.0, 20000.0)
        }
        return cct
    }

    /**
     * Matrix taking device camera RGB to XYZ D50, white-balanced for [neutral] (device-space
     * as-shot neutral, e.g. SENSOR_NEUTRAL_COLOR_POINT): FM · diag(CC⁻¹·n)⁻¹ · CC⁻¹.
     * By construction the neutral maps to the D50 white point.
     */
    fun cameraToXyzD50(neutral: DoubleArray): Mat3 {
        val w = weight(estimateCct(neutral))
        val cc = calibration1.lerp(calibration2, 1 - w)
        val ccInv = cc.inverse()
        val ref = ccInv * neutral
        require(ref.all { it > 1e-6 && it.isFinite() }) { "invalid neutral" }
        val f1 = forwardMatrix1; val f2 = forwardMatrix2
        if (f1 != null && f2 != null) {
            return f1.lerp(f2, 1 - w) * Mat3.diag(doubleArrayOf(1 / ref[0], 1 / ref[1], 1 / ref[2])) * ccInv
        }
        // ColorMatrix path (DNG spec): camera → XYZ under the scene illuminant, then Bradford-adapt
        // the illuminant white to D50, scaled so the neutral has Y = 1 like the ForwardMatrix path.
        val toXyz = (cc * colorMatrix1.lerp(colorMatrix2, 1 - w)).inverse()
        val white = toXyz * neutral
        require(white.all { it.isFinite() } && white[1] > 1e-9) { "invalid neutral" }
        val adapt = bradford(white, D50)
        return Mat3.diag(doubleArrayOf(1 / white[1], 1 / white[1], 1 / white[1])) * adapt * toXyz
    }

    companion object {
        val D50 = doubleArrayOf(0.9642, 1.0, 0.8251)
        private val BRADFORD = Mat3(doubleArrayOf(0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296))

        /** Bradford chromatic adaptation from white [src] to white [dst] (both XYZ). */
        fun bradford(src: DoubleArray, dst: DoubleArray): Mat3 {
            val s = BRADFORD * src; val d = BRADFORD * dst
            return BRADFORD.inverse() * Mat3.diag(doubleArrayOf(d[0] / s[0], d[1] / s[1], d[2] / s[2])) * BRADFORD
        }
    }
}

/** sRGB / Display P3 opto-electronic transfer function (IEC 61966-2-1). */
fun srgbEncode(linear: Float): Float {
    val v = linear.finiteOr(0f).coerceIn(0f, 1f)
    return if (v <= 0.0031308f) 12.92f * v else (1.055 * v.toDouble().pow(1 / 2.4) - 0.055).toFloat()
}

fun srgbDecode(encoded: Float): Float {
    val v = encoded.coerceIn(0f, 1f)
    return if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()
}

/** Rec. 709 luminance weights (same primaries as sRGB). */
fun luminance(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
