package dev.novacamera.imaging

import kotlin.math.sqrt

/** Bayer layout, numbered as Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT (0..3). */
enum class Cfa(private val layout: IntArray) {
    RGGB(intArrayOf(0, 1, 1, 2)), GRBG(intArrayOf(1, 0, 2, 1)), GBRG(intArrayOf(1, 2, 0, 1)), BGGR(intArrayOf(2, 1, 1, 0));

    /** Colour (0 = R, 1 = G, 2 = B) of the photosite at (x, y). */
    fun colorAt(x: Int, y: Int) = layout[(y and 1) * 2 + (x and 1)]

    companion object {
        fun fromCamera2(code: Int) = entries.getOrNull(code) ?: RGGB
    }
}

/**
 * Raw sensor frame as delivered by RAW_SENSOR (16-bit containers). Black levels follow the 2×2 CFA
 * position order of SENSOR_BLACK_LEVEL_PATTERN.
 */
class RawFrame(
    val width: Int, val height: Int, val cfa: Cfa, val data: ShortArray,
    val blackLevels: FloatArray, val whiteLevel: Float
) {
    init {
        require(data.size == width * height) { "raw size mismatch" }
        require(blackLevels.size == 4) { "need 4 black levels" }
        require(whiteLevel > blackLevels.max()) { "white level must exceed black level" }
    }
}

/**
 * Poisson–Gaussian sensor noise: Var[x] = S·x + O for normalised signal x ∈ [0,1]
 * (Camera2 SENSOR_NOISE_PROFILE). S is the shot-noise (photon) term — the signal-dependent
 * Poisson component scaled by gain — and O the signal-independent read/quantisation noise.
 * Shot-noise-limited SNR is x/√(S·x) = √(x/S), i.e. it grows with √(photons).
 */
data class NoiseModel(val scale: Float, val offset: Float) {
    fun variance(x: Float) = (scale * x.coerceAtLeast(0f) + offset).coerceAtLeast(1e-12f)
    fun sigma(x: Float) = sqrt(variance(x))
    /** SNR (linear) at signal x. */
    fun snr(x: Float) = x / sigma(x)
    /** Averaging N aligned independent frames divides the variance by N. */
    fun afterAveraging(n: Int) = NoiseModel(scale / n, offset / n)
}

/**
 * Low-resolution lens-shading gain map (vignetting + colour shading), as delivered by Camera2
 * STATISTICS_LENS_SHADING_CORRECTION_MAP or the HDR+ dataset sidecars. Channels are
 * [R, G_even, G_odd, B] where G_even is the green on red rows (Camera2 order). Sample points span
 * the full frame corner to corner; gains are interpolated bilinearly.
 */
class ShadingMap(val columns: Int, val rows: Int, val gains: FloatArray) {
    init { require(gains.size == columns * rows * 4 && columns >= 2 && rows >= 2) { "bad shading map" } }

    fun gain(channel: Int, x: Int, y: Int, frameW: Int, frameH: Int): Float {
        val fx = x.toFloat() * (columns - 1) / maxOf(1, frameW - 1)
        val fy = y.toFloat() * (rows - 1) / maxOf(1, frameH - 1)
        val x0 = fx.toInt().coerceIn(0, columns - 2); val y0 = fy.toInt().coerceIn(0, rows - 2)
        val tx = fx - x0; val ty = fy - y0
        fun g(cx: Int, cy: Int) = gains[(cy * columns + cx) * 4 + channel]
        return (g(x0, y0) * (1 - tx) + g(x0 + 1, y0) * tx) * (1 - ty) + (g(x0, y0 + 1) * (1 - tx) + g(x0 + 1, y0 + 1) * tx) * ty
    }

    /** Shading channel for the photosite at (x, y): splits green by whether its row holds red. */
    fun channelAt(cfa: Cfa, x: Int, y: Int): Int = when (cfa.colorAt(x, y)) {
        0 -> 0
        2 -> 3
        else -> if (cfa.colorAt(x + 1, y) == 0) 1 else 2
    }
}

/**
 * Black-level subtraction and white-level normalisation into a Bayer plane in [0,1]
 * (small negatives are kept down to -0.01: clipping them at 0 would bias the mean of dark noise
 * upward, which shows as lifted, colour-shifted shadows after averaging or denoising).
 */
fun normalize(
    raw: RawFrame, shading: ShadingMap? = null, originX: Int = 0, originY: Int = 0,
    frameW: Int = raw.width, frameH: Int = raw.height
): Plane {
    val out = Plane(raw.width, raw.height)
    rows(raw.height) { y ->
        for (x in 0 until raw.width) {
            val black = raw.blackLevels[(y and 1) * 2 + (x and 1)]
            var v = ((raw.data[y * raw.width + x].toInt() and 0xFFFF) - black) / (raw.whiteLevel - black)
            if (shading != null) {
                val ch = shading.channelAt(raw.cfa, x, y)
                v *= shading.gain(ch, originX + x, originY + y, frameW, frameH)
            }
            out.data[y * raw.width + x] = v.coerceIn(-0.01f, 4f)
        }
    }
    return out
}

/** Applies per-channel white-balance gains in the Bayer domain (before demosaicing). */
fun applyGains(bayer: Plane, cfa: Cfa, gains: FloatArray): Plane {
    val out = Plane(bayer.width, bayer.height)
    rows(bayer.height) { y ->
        for (x in 0 until bayer.width) out.data[y * bayer.width + x] = bayer[x, y] * gains[cfa.colorAt(x, y)]
    }
    return out
}

/**
 * Malvar–He–Cutler gradient-corrected linear demosaicing (ICASSP 2004). Bilinear estimates are
 * corrected by the Laplacian of the known channel, which exploits inter-channel correlation of
 * high frequencies: a 5×5 linear filter with much less zipper/false colour than bilinear at
 * almost the same cost. Borders use even reflection, which preserves the CFA phase.
 */
fun demosaicMhc(bayer: Plane, cfa: Cfa): RgbImage {
    val w = bayer.width; val h = bayer.height
    val out = RgbImage(w, h)
    fun p(x: Int, y: Int): Float {
        val xx = if (x < 0) -x else if (x >= w) 2 * (w - 1) - x else x
        val yy = if (y < 0) -y else if (y >= h) 2 * (h - 1) - y else y
        return bayer.data[yy.coerceIn(0, h - 1) * w + xx.coerceIn(0, w - 1)]
    }
    rows(h) { y ->
        for (x in 0 until w) {
            val c = cfa.colorAt(x, y)
            val v = p(x, y)
            val i = y * w + x
            if (c == 1) {
                // Green site: interpolate the colour on this row (horizontal) and the other (vertical).
                val horiz = (5 * v - p(x - 2, y) - p(x + 2, y) - p(x - 1, y - 1) - p(x + 1, y - 1) - p(x - 1, y + 1) - p(x + 1, y + 1) +
                    0.5f * (p(x, y - 2) + p(x, y + 2)) + 4 * (p(x - 1, y) + p(x + 1, y))) / 8f
                val vert = (5 * v - p(x, y - 2) - p(x, y + 2) - p(x - 1, y - 1) - p(x + 1, y - 1) - p(x - 1, y + 1) - p(x + 1, y + 1) +
                    0.5f * (p(x - 2, y) + p(x + 2, y)) + 4 * (p(x, y - 1) + p(x, y + 1))) / 8f
                out.g.data[i] = v
                if (cfa.colorAt(x + 1, y) == 0) { out.r.data[i] = horiz; out.b.data[i] = vert }
                else { out.b.data[i] = horiz; out.r.data[i] = vert }
            } else {
                val g = (4 * v - p(x - 2, y) - p(x + 2, y) - p(x, y - 2) - p(x, y + 2) +
                    2 * (p(x - 1, y) + p(x + 1, y) + p(x, y - 1) + p(x, y + 1))) / 8f
                val other = (6 * v - 1.5f * (p(x - 2, y) + p(x + 2, y) + p(x, y - 2) + p(x, y + 2)) +
                    2 * (p(x - 1, y - 1) + p(x + 1, y - 1) + p(x - 1, y + 1) + p(x + 1, y + 1))) / 8f
                out.g.data[i] = g
                if (c == 0) { out.r.data[i] = v; out.b.data[i] = other } else { out.b.data[i] = v; out.r.data[i] = other }
            }
        }
    }
    return out
}

/** Bilinear demosaic, kept as the reference baseline for tests and comparisons. */
fun demosaicBilinear(bayer: Plane, cfa: Cfa): RgbImage {
    val w = bayer.width; val h = bayer.height
    val out = RgbImage(w, h)
    val planes = out.planes
    rows(h) { y ->
        for (x in 0 until w) {
            val sums = FloatArray(3); val counts = IntArray(3)
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx !in 0 until w || yy !in 0 until h) continue
                val c = cfa.colorAt(xx, yy)
                // The pixel's own colour comes only from itself.
                if (c == cfa.colorAt(x, y) && (dx != 0 || dy != 0)) continue
                sums[c] += bayer[xx, yy]; counts[c]++
            }
            for (c in 0..2) planes[c].data[y * w + x] = if (counts[c] > 0) sums[c] / counts[c] else 0f
        }
    }
    return out
}
