package dev.novacamera.imaging

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

enum class OutputSpace(val fromXyzD50: Mat3, val lumaR: Float, val lumaG: Float, val lumaB: Float) {
    SRGB(Mat3.XYZ_D50_TO_SRGB, 0.2126f, 0.7152f, 0.0722f),
    DISPLAY_P3(Mat3.XYZ_D50_TO_P3, 0.2290f, 0.6917f, 0.0793f)
}

/** Everything the renderer needs besides pixels. All values come from Camera2 metadata. */
data class RawMetadata(
    val calibration: ColorCalibration,
    /** As-shot neutral in device camera space (SENSOR_NEUTRAL_COLOR_POINT), any scale. */
    val neutral: DoubleArray,
    /** Per-channel noise for the normalised signal (SENSOR_NOISE_PROFILE), green channel. */
    val noise: NoiseModel?,
    /** Lens-shading gains; null when the RAW is already corrected or no map is available. */
    val shading: ShadingMap? = null
)

/**
 * Rendering intent. Defaults come from a data fit (docs/adr/ADR-004): key 0.12, saturation 1.3
 * and detail 1.5 cut the mean CIEDE2000 against a reference rendering from 9.18 to 6.83 on held-out
 * scenes of the HDR+ dataset. A wider fit that overfitted (test 9.61) was rejected.
 */
data class RenderParams(
    /** Linear gain before tone mapping; null = automatic (log-average luminance → [targetKey]). */
    val exposureGain: Float? = null,
    val targetKey: Float = 0.12f,
    /** 0 = no local tone mapping, 1 = full compression of large-scale contrast to [baseRange]. */
    val localStrength: Float = 0.6f,
    /** Target large-scale log-luminance range (natural log units) after compression. */
    val baseRange: Float = 3.2f,
    /** Gain on mid-frequency detail in the log domain (local contrast). 1 = neutral. */
    val detail: Float = 1.5f,
    /** Fine-detail gain above the noise floor (noise-adaptive sharpening). 0 = off. */
    val sharpen: Float = 0.35f,
    /** Benchmarked in ADR-004: full-strength luma with k = 4 is best across low and high ISO. */
    val lumaDenoise: Float = 1.0f,
    /** Luma guided-filter regulariser in units of the noise variance (eps = k·σ²). */
    val denoiseK: Float = 4f,
    /** Chroma regulariser in units of the half-resolution chroma noise variance. */
    val chromaK: Float = 1f,
    val chromaDenoise: Float = 1.0f,
    val saturation: Float = 1.3f,
    /** Global contrast: slope of log-luminance around the key before the filmic curve. 1 = neutral. */
    val contrast: Float = 1.0f,
    val output: OutputSpace = OutputSpace.DISPLAY_P3
)

/** Rendering profiles (directive §45). Social is the fitted look; Photography is more restrained. */
object Looks {
    val SOCIAL = RenderParams()
    val PHOTOGRAPHY = RenderParams(saturation = 1.15f, detail = 1.3f, sharpen = 0.25f)
}

class Rendered(val width: Int, val height: Int, val argb: IntArray, val timingsMs: Map<String, Long>)

/**
 * NovaCamera RAW renderer (single frame). Stages and their order follow the physics:
 * noise is signal-dependent in the sensor domain, so denoising happens on linear camera data
 * with the calibrated noise model before any non-linear step; tone mapping happens on
 * scene-referred luminance in log space (closer to perceived lightness, and where a guided-filter
 * base/detail split avoids halos); the OETF is applied last.
 */
object RawPipeline {
    /** Tile edge and overlap. The chroma guided filter (r = 4 at ½ resolution, two box passes) reaches 16 px; demosaic adds 2. */
    private const val TAU2 = 0.25f * 0.25f
    const val TILE = 512
    const val OVERLAP = 40

    /**
     * Scene-wide decisions computed once at low resolution: exposure gain, the large-scale
     * log-luminance base layer and its compression, and the mean signal for the noise model.
     */
    internal class Global(
        val gain: Float, val baseSmall: Plane, val scale: Float, val compress: Float, val meanY: Float
    ) {
        /** Bilinear lookup of the base layer at full-resolution pixel (x, y). */
        fun base(x: Int, y: Int): Float {
            val fx = ((x + 0.5f) / scale - 0.5f).coerceIn(0f, (baseSmall.width - 1).toFloat())
            val fy = ((y + 0.5f) / scale - 0.5f).coerceIn(0f, (baseSmall.height - 1).toFloat())
            val x0 = fx.toInt(); val y0 = fy.toInt()
            val x1 = minOf(x0 + 1, baseSmall.width - 1); val y1 = minOf(y0 + 1, baseSmall.height - 1)
            val tx = fx - x0; val ty = fy - y0
            return (baseSmall[x0, y0] * (1 - tx) + baseSmall[x1, y0] * tx) * (1 - ty) +
                (baseSmall[x0, y1] * (1 - tx) + baseSmall[x1, y1] * tx) * ty
        }
    }

    /**
     * Renders a RAW frame tile by tile, so peak memory is the output buffer plus one tile's
     * working set (~25 MB) instead of ~20 full-resolution planes (> 500 MB at 12.5 MP).
     * Tiles overlap by [OVERLAP] pixels and only their interiors are written, so results are
     * independent of the tiling (verified by test against a single-tile render).
     */
    fun render(raw: RawFrame, meta: RawMetadata, p: RenderParams = RenderParams(), tile: Int = TILE): Rendered {
        val t = linkedMapOf<String, Long>()
        var mark = System.nanoTime()
        fun lap(name: String) { val now = System.nanoTime(); t[name] = (t[name] ?: 0) + (now - mark) / 1_000_000; mark = now }

        val n = meta.neutral
        val gains = floatArrayOf((n[1] / n[0]).toFloat(), 1f, (n[1] / n[2]).toFloat())
        // White balance is applied as Bayer gains, so the colour matrix is for the balanced data.
        val camToOut = p.output.fromXyzD50 * meta.calibration.cameraToXyzD50(n) *
            Mat3.diag(doubleArrayOf(n[0] / n[1], 1.0, n[2] / n[1]))
        val global = analyse(raw, gains, camToOut, p, meta.shading)
        lap("global")

        val out = IntArray(raw.width * raw.height)
        for (ty in 0 until raw.height step tile) for (tx in 0 until raw.width step tile) {
            // Even offsets keep the CFA phase identical inside the crop.
            val x0 = maxOf(0, tx - OVERLAP) and 1.inv(); val y0 = maxOf(0, ty - OVERLAP) and 1.inv()
            val x1 = minOf(raw.width, tx + tile + OVERLAP); val y1 = minOf(raw.height, ty + tile + OVERLAP)
            val crop = cropBayer(raw, x0, y0, x1 - x0, y1 - y0)
            // 1. Normalise, 2. white balance in the Bayer domain.
            val balanced = applyGains(normalize(crop, meta.shading, x0, y0, raw.width, raw.height), crop.cfa, gains)
            lap("normalize")
            // 3. Demosaic.
            val rgb = demosaicMhc(balanced, crop.cfa)
            lap("demosaic")
            // 4. Noise reduction on linear camera data with the calibrated noise model.
            denoise(rgb, meta.noise, p, global.meanY)
            lap("denoise")
            // 5. Camera → output primaries.
            applyMatrix(rgb, camToOut)
            lap("color")
            // 6–7. Tone mapping, gamut handling and encoding of the tile interior.
            tone(rgb, meta.noise, p, global, x0, y0, tx, ty, minOf(raw.width, tx + tile), minOf(raw.height, ty + tile), raw.width, out)
            lap("tone+encode")
        }
        return Rendered(raw.width, raw.height, out, t)
    }

    private fun cropBayer(raw: RawFrame, x0: Int, y0: Int, w: Int, h: Int): RawFrame {
        val data = ShortArray(w * h)
        for (y in 0 until h) System.arraycopy(raw.data, (y0 + y) * raw.width + x0, data, y * w, w)
        return RawFrame(w, h, raw.cfa, data, raw.blackLevels, raw.whiteLevel)
    }

    /** Low-resolution scene analysis from 2×2 Bayer superpixels (no demosaic needed). */
    internal fun analyse(raw: RawFrame, gains: FloatArray, camToOut: Mat3, p: RenderParams, shading: ShadingMap?): Global {
        val qw = raw.width / 2; val qh = raw.height / 2
        val o = p.output
        val m = camToOut.m.map { it.toFloat() }
        val lum = Plane(qw, qh)
        var sumY = 0.0
        val black = raw.blackLevels; val range = FloatArray(4) { raw.whiteLevel - black[it] }
        for (y in 0 until qh) for (x in 0 until qw) {
            val c = FloatArray(3); val k = IntArray(3)
            for (dy in 0..1) for (dx in 0..1) {
                val xx = 2 * x + dx; val yy = 2 * y + dy
                val idx = dy * 2 + dx
                var v = (((raw.data[yy * raw.width + xx].toInt() and 0xFFFF) - black[idx]) / range[idx]).coerceIn(0f, 1f)
                if (shading != null) v *= shading.gain(shading.channelAt(raw.cfa, xx, yy), xx, yy, raw.width, raw.height)
                val col = raw.cfa.colorAt(xx, yy)
                c[col] += v * gains[col]; k[col]++
            }
            val r = c[0] / k[0]; val g = c[1] / k[1]; val b = c[2] / k[2]
            sumY += (r + 2 * g + b) / 4
            val ro = m[0] * r + m[1] * g + m[2] * b
            val go = m[3] * r + m[4] * g + m[5] * b
            val bo = m[6] * r + m[7] * g + m[8] * b
            lum[x, y] = (o.lumaR * ro + o.lumaG * go + o.lumaB * bo).coerceAtLeast(1e-5f)
        }
        val gain = p.exposureGain ?: autoGain(lum.data, p.targetKey)
        for (i in lum.data.indices) lum.data[i] = ln(lum.data[i] * gain)
        val f = maxOf(1, minOf(qw, qh) / 256)
        val small = downsample(lum, f)
        val baseSmall = guidedFilter(small, small, 8, 0.12f)
        val sorted = small.data.copyOf().also { it.sort() }
        val spread = sorted[(sorted.size * 0.995).toInt().coerceAtMost(sorted.size - 1)] - sorted[(sorted.size * 0.005).toInt()]
        val compress = if (spread > p.baseRange) 1f - p.localStrength * (1f - p.baseRange / spread) else 1f
        return Global(gain, baseSmall, (2 * f).toFloat(), compress, (sumY / (qw.toLong() * qh)).toFloat().coerceAtLeast(1e-4f))
    }

    internal fun applyMatrix(img: RgbImage, m: Mat3) {
        val a = m.m.map { it.toFloat() }
        val r = img.r.data; val g = img.g.data; val b = img.b.data
        rows(img.height) { y ->
            for (i in y * img.width until (y + 1) * img.width) {
                val rr = r[i]; val gg = g[i]; val bb = b[i]
                r[i] = a[0] * rr + a[1] * gg + a[2] * bb
                g[i] = a[3] * rr + a[4] * gg + a[5] * bb
                b[i] = a[6] * rr + a[7] * gg + a[8] * bb
            }
        }
    }

    /**
     * Luma/chroma split: Y = (R+2G+B)/4, C1 = R−G, C2 = B−G. Chroma noise is low-frequency and
     * perceptually ugly, so it is smoothed strongly (guided by Y so colour edges follow luminance
     * edges). Luma is smoothed only where local variance is comparable to the noise variance
     * (guided-filter eps = k·σ²), which keeps texture whose contrast exceeds the noise.
     */
    internal fun denoise(img: RgbImage, noise: NoiseModel?, p: RenderParams, meanY: Float) {
        if (noise == null || (p.lumaDenoise <= 0f && p.chromaDenoise <= 0f)) return
        val w = img.width; val h = img.height; val count = w * h
        val y = Plane(w, h); val c1 = Plane(w, h); val c2 = Plane(w, h)
        for (i in 0 until count) {
            val r = img.r.data[i]; val g = img.g.data[i]; val b = img.b.data[i]
            y.data[i] = (r + 2 * g + b) / 4; c1.data[i] = r - g; c2.data[i] = b - g
        }
        val mean = meanY
        val varY = noise.variance(mean) * 0.375f // Var of (R+2G+B)/4 for i.i.d. channels = 6/16 σ²
        val yOut = if (p.lumaDenoise > 0f) {
            val f = wienerRestore(y, guidedFilter(y, y, 2, varY * p.denoiseK), varY)
            Plane(w, h, FloatArray(count) { y.data[it] + p.lumaDenoise * (f.data[it] - y.data[it]) })
        } else y
        var cc1 = c1; var cc2 = c2
        if (p.chromaDenoise > 0f) {
            // Var(R−G) = 2σ² for i.i.d. channels; 2×2 averaging at half resolution divides by 4.
            val varC = noise.variance(mean) * 2f / 4f * p.chromaK
            // Work at half resolution: chroma noise energy is concentrated at low frequencies.
            val yd = downsample(y, 2)
            // Guided smoothing at half resolution, then Wiener restoration at full resolution
            // (full-res chroma noise variance 2σ²) so real colour texture survives.
            val nC = noise.variance(mean) * 2f * p.chromaK
            val f1 = wienerRestore(c1, upsample(guidedFilter(yd, downsample(c1, 2), 4, varC), w, h), nC)
            val f2 = wienerRestore(c2, upsample(guidedFilter(yd, downsample(c2, 2), 4, varC), w, h), nC)
            cc1 = Plane(w, h, FloatArray(count) { c1.data[it] + p.chromaDenoise * (f1.data[it] - c1.data[it]) })
            cc2 = Plane(w, h, FloatArray(count) { c2.data[it] + p.chromaDenoise * (f2.data[it] - c2.data[it]) })
        }
        for (i in 0 until count) {
            val yy = yOut.data[i]; val a = cc1.data[i]; val bb = cc2.data[i]
            val g = yy - (a + bb) / 4
            img.g.data[i] = g; img.r.data[i] = a + g; img.b.data[i] = bb + g
        }
    }

    /** Filmic curve (Narkowicz' ACES fit): soft toe, gradual shoulder, asymptote just above 1. */
    fun filmic(x: Float): Float {
        val v = x.coerceAtLeast(0f)
        return ((v * (2.51f * v + 0.03f)) / (v * (2.43f * v + 0.59f) + 0.14f)).coerceIn(0f, 1f)
    }

    internal fun autoGain(lum: FloatArray, key: Float): Float {
        // Log-average ("geometric mean") luminance, robust to small bright areas (Reinhard 2002).
        var s = 0.0; var k = 0
        val step = max(1, lum.size / 200_000)
        for (i in lum.indices step step) { s += ln(lum[i].coerceAtLeast(1e-4f).toDouble()); k++ }
        val geo = exp(s / k).toFloat()
        // Partial correction: trust the camera's AE, nudge toward the key.
        return (key / geo).coerceIn(0.5f, 6f).let { Math.pow(it.toDouble(), 0.75).toFloat() }
    }

    /**
     * Tone mapping of one tile into [out]. (ox, oy) is the tile crop origin in the frame; only the
     * interior [ix0, ix1) × [iy0, iy1) (frame coordinates) is written.
     */
    internal fun tone(
        img: RgbImage, noise: NoiseModel?, p: RenderParams, global: Global,
        ox: Int, oy: Int, ix0: Int, iy0: Int, ix1: Int, iy1: Int, frameWidth: Int, out: IntArray
    ) {
        val w = img.width; val h = img.height; val count = w * h
        val o = p.output
        val gain = global.gain
        val lum = FloatArray(count) { i ->
            (o.lumaR * img.r.data[i] + o.lumaG * img.g.data[i] + o.lumaB * img.b.data[i]).coerceAtLeast(1e-5f)
        }
        val logL = Plane(w, h, FloatArray(count) { ln(lum[it] * gain) })
        val fine = boxMean(logL, 1)
        val anchor = ln(p.targetKey)
        // Fine detail above the noise floor gets the sharpening gain (coring prevents noise boost).
        val core = 2f * (noise?.let { it.sigma(p.targetKey) / p.targetKey } ?: 0.02f)
        rows(iy1 - iy0) { r ->
            val fy = iy0 + r; val ly = fy - oy
            for (fx in ix0 until ix1) {
                val i = ly * w + (fx - ox)
                val b0 = global.base(fx, fy)
                val hiRaw = logL.data[i] - fine.data[i]
                val mid = fine.data[i] - b0
                val hi = if (hiRaw > core) hiRaw - core else if (hiRaw < -core) hiRaw + core else 0f
                // Edge-aware local contrast: texture (|mid| ≪ τ) gets the full gain, large steps
                // (|mid| ≫ τ, i.e. object boundaries) keep gain ≈ 1, so boosting can't overshoot
                // into halos. τ = 0.25 log units ≈ 28 % luminance contrast.
                val dGain = 1f + (p.detail - 1f) * TAU2 / (TAU2 + mid * mid)
                val mapped = anchor + ((b0 - anchor) * global.compress + mid * dGain) * p.contrast + hiRaw + hi * p.sharpen
                val display = filmic(exp(mapped))
                val ratio = (display / lum[i]).finiteOr(0f)
                var rr = img.r.data[i] * ratio; var gg = img.g.data[i] * ratio; var bb = img.b.data[i] * ratio
                // Saturation around luminance, then hue-preserving gamut compression toward grey
                // instead of per-channel clipping (which shifts hue, e.g. skin → yellow).
                val yv = display
                if (p.saturation != 1f) {
                    rr = yv + (rr - yv) * p.saturation; gg = yv + (gg - yv) * p.saturation; bb = yv + (bb - yv) * p.saturation
                }
                val maxC = maxOf(rr, gg, bb); val minC = minOf(rr, gg, bb)
                if (maxC > 1f || minC < 0f) {
                    val sHi = if (maxC > 1f) (1f - yv) / (maxC - yv) else 1f
                    val sLo = if (minC < 0f) yv / (yv - minC) else 1f
                    val s = minOf(sHi, sLo).coerceIn(0f, 1f).finiteOr(0f)
                    rr = yv + (rr - yv) * s; gg = yv + (gg - yv) * s; bb = yv + (bb - yv) * s
                }
                out[fy * frameWidth + fx] = (0xFF shl 24) or (q(rr) shl 16) or (q(gg) shl 8) or q(bb)
            }
        }
    }

    private fun q(v: Float) = (srgbEncode(v) * 255f).roundToInt().coerceIn(0, 255)
}
