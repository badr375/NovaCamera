package dev.novacamera.imaging

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Photographic styles. Each is a small, physically-motivated set of rendering parameters applied
 * after HDR reconstruction, not a filter on top of a finished picture.
 */
enum class Style(
    val label: String, val saturation: Float, val warmth: Float, val contrast: Float,
    val keyStops: Float, val detail: Float, val mono: Boolean = false
) {
    // Natural sits near the look fitted on the HDR+ dataset (ADR-004: saturation 1.3, detail 1.5),
    // slightly restrained; Vivid is the "Social" end of the range.
    NATURAL("Natural", 1.22f, 0f, 1.06f, 0f, 1.45f),
    VIVID("Vivid", 1.38f, 0.015f, 1.12f, 0.1f, 1.6f),
    WARM("Warm", 1.22f, 0.06f, 1.06f, 0.05f, 1.45f),
    COOL("Cool", 1.18f, -0.06f, 1.06f, 0f, 1.45f),
    DRAMATIC("Dramatic", 1.1f, 0f, 1.22f, -0.3f, 1.7f),
    MONO("Mono", 0f, 0f, 1.15f, 0f, 1.5f, mono = true);

    companion object { fun parse(name: String?) = entries.firstOrNull { it.name == name } ?: NATURAL }
}

/**
 * Ultra HDR gain map (Android Ultra HDR v1.1 / ISO 21496-1 semantics). Encoded values e ∈ [0,1];
 * g = e^(1/γ); log2 boost = log2(min)·(1−g) + log2(max)·g; HDR = (SDR + ε_sdr)·2^boost − ε_hdr,
 * all in linear light. Single-channel maps use channel 0 for R, G and B.
 */
class GainMapData(
    val width: Int, val height: Int, val channels: Int, val data: FloatArray,
    val ratioMin: FloatArray, val ratioMax: FloatArray, val gamma: FloatArray,
    val epsilonSdr: FloatArray, val epsilonHdr: FloatArray
) {
    init { require(channels == 1 || channels == 3); require(data.size == width * height * channels) }

    /** Gain multiplier for channel c at image position (fx, fy) in [0,1]², bilinear. */
    fun boost(c: Int, fx: Float, fy: Float): Float {
        val ch = if (channels == 1) 0 else c
        val x = (fx * width - 0.5f).coerceIn(0f, (width - 1).toFloat())
        val y = (fy * height - 0.5f).coerceIn(0f, (height - 1).toFloat())
        val x0 = x.toInt(); val y0 = y.toInt(); val x1 = min(x0 + 1, width - 1); val y1 = min(y0 + 1, height - 1)
        val tx = x - x0; val ty = y - y0
        fun e(xx: Int, yy: Int) = data[(yy * width + xx) * channels + ch]
        val enc = (e(x0, y0) * (1 - tx) + e(x1, y0) * tx) * (1 - ty) + (e(x0, y1) * (1 - tx) + e(x1, y1) * tx) * ty
        val g = enc.coerceIn(0f, 1f).toDouble().pow(1.0 / gamma[c.coerceAtMost(gamma.size - 1)]).toFloat()
        val lmin = ln(ratioMin[c.coerceAtMost(ratioMin.size - 1)]) ; val lmax = ln(ratioMax[c.coerceAtMost(ratioMax.size - 1)])
        return exp(lmin * (1 - g) + lmax * g)
    }

    fun reconstruct(c: Int, sdrLinear: Float, fx: Float, fy: Float): Float {
        val i = c.coerceAtMost(epsilonSdr.size - 1)
        return ((sdrLinear + epsilonSdr[i]) * boost(c, fx, fy) - epsilonHdr[i]).coerceAtLeast(0f)
    }
}

/** Pixel access in 0xAARRGGBB, so the engine runs on Android Bitmaps and on plain arrays in tests. */
interface PixelSource { val width: Int; val height: Int; fun read(x: Int, y: Int, w: Int, h: Int, dst: IntArray) }
interface PixelSink { fun write(x: Int, y: Int, w: Int, h: Int, src: IntArray) }

class ArgbImage(override val width: Int, override val height: Int, val pixels: IntArray = IntArray(width * height)) : PixelSource, PixelSink {
    override fun read(x: Int, y: Int, w: Int, h: Int, dst: IntArray) {
        for (r in 0 until h) System.arraycopy(pixels, (y + r) * width + x, dst, r * w, w)
    }
    override fun write(x: Int, y: Int, w: Int, h: Int, src: IntArray) {
        for (r in 0 until h) System.arraycopy(src, r * w, pixels, (y + r) * width + x, w)
    }
}

data class FinishParams(
    val style: Style = Style.NATURAL,
    /** 0 = no dynamic-range compression, 1 = compress the scene's range fully to [targetRangeStops]. */
    val hdrStrength: Float = 0.7f,
    val targetRangeStops: Float = 6.5f,
    /** User brightness in stops (exposure-slider-like, applied in the tone domain). */
    val brightnessStops: Float = 0f,
    val sharpen: Float = 0.25f,
    val skinProtect: Boolean = true,
    /** Highlight shoulder start (display-linear); values above roll off smoothly instead of clipping. */
    val shoulder: Float = 0.82f,
    /**
     * Flat-light correction: scenes whose range is below [lowRangeStops] get their large-scale
     * contrast expanded (up to [maxExpand]) and a haze-aware black point, instead of being left grey.
     */
    val autoContrast: Boolean = true,
    val lowRangeStops: Float = 5.0f,
    val maxExpand: Float = 1.35f,
    val hazeBlack: Float = 0.8f
)

class FinishResult(
    val dynamicRangeStops: Float, val compress: Float, val hdrInput: Boolean,
    /** Large-scale contrast factor actually applied (<1 = HDR compression, >1 = flat-light expansion). */
    val contrastScale: Float = compress, val blackPoint: Float = 0f,
    val gainMap: GainMapData?, val timingsMs: Map<String, Long>
)

/**
 * Nova finishing: turns an ISP SDR rendition (plus its Ultra HDR gain map, if present) into the
 * NovaCamera look. With a gain map the scene-referred HDR radiance is reconstructed first, so
 * highlights the ISP clipped in SDR (skies, windows) are recovered by a smooth shoulder instead of
 * being lost, and shadows are lifted by halo-free base compression. A new gain map is computed so
 * HDR displays still show the extra range.
 */
object Finisher {
    private const val TILE = 512
    private const val PAD = 2
    private const val TAU2 = 0.25f * 0.25f
    private val DECODE = FloatArray(256) { srgbDecode(it / 255f) }
    private val ENCODE = IntArray(4097) { (srgbEncode(it / 4096f) * 255f).roundToInt().coerceIn(0, 255) }

    private fun enc(v: Float): Int = ENCODE[(v.coerceIn(0f, 1f) * 4096f + 0.5f).toInt()]

    fun process(src: PixelSource, gain: GainMapData?, p: FinishParams, sink: PixelSink): FinishResult {
        val t = linkedMapOf<String, Long>()
        var mark = System.nanoTime()
        fun lap(n: String) { val now = System.nanoTime(); t[n] = (t[n] ?: 0) + (now - mark) / 1_000_000; mark = now }
        val w = src.width; val h = src.height

        // 1. Global pass: block-mean log luminance on a ~384 px grid.
        val step = max(1, min(w, h) / 384)
        val gw = max(1, w / step); val gh = max(1, h / step)
        val small = Plane(gw, gh)
        val row = IntArray(w * step)
        for (by in 0 until gh) {
            src.read(0, by * step, w, step, row)
            for (bx in 0 until gw) {
                var s = 0.0
                for (dy in 0 until step) for (dx in 0 until step) {
                    val x = bx * step + dx
                    s += hdrLum(row[dy * w + x], gain, (x + 0.5f) / w, (by * step + dy + 0.5f) / h)
                }
                small[bx, by] = ln((s / (step * step)).toFloat().coerceAtLeast(1e-4f))
            }
        }
        // Haze/flare lifts the darkest tones uniformly; subtract most of that veil (linear light),
        // but only when the scene has structure (a uniform field has no black reference).
        val pre = small.data.copyOf().also { it.sort() }
        val preSpread = pre[((pre.size - 1) * 0.995).toInt()] - pre[((pre.size - 1) * 0.005).toInt()]
        // Veil removal is for flat (hazy/overcast) SDR scenes only; HDR renditions keep their shadows.
        val blackPoint = if (p.autoContrast && gain == null && preSpread > ln(2f) && preSpread < p.lowRangeStops * ln(2f))
            (exp(pre[((pre.size - 1) * 0.002).toInt()]) * p.hazeBlack).coerceIn(0f, 0.04f) else 0f
        if (blackPoint > 0f) {
            // Block means are linear in luminance, so the subtraction commutes with the averaging.
            for (i in small.data.indices) small.data[i] = ln(((exp(small.data[i]) - blackPoint) / (1f - blackPoint)).coerceAtLeast(1e-4f))
        }
        val sorted = small.data.copyOf().also { it.sort() }
        fun q(f: Double) = sorted[((sorted.size - 1) * f).toInt()]
        val spread = q(0.995) - q(0.005)
        val drStops = spread / ln(2f)
        val target = p.targetRangeStops * ln(2f)
        val low = p.lowRangeStops * ln(2f)
        val compress = when {
            spread > target -> 1f - p.hdrStrength * (1f - target / spread)
            p.autoContrast && spread < low -> min(p.maxExpand, kotlin.math.sqrt(low / spread.coerceAtLeast(0.5f)))
            else -> 1f
        }
        val base = guidedFilter(small, small, max(2, min(gw, gh) / 48), 0.1f)
        // Anchor at the median keeps the ISP's overall exposure (it has already metered the scene);
        // compression then pulls highlights down and shadows up around it.
        val anchor = q(0.5)
        val shift = (p.brightnessStops + p.style.keyStops) * ln(2f)
        // Scene white: where the brightest 0.1 % of large-scale luminance lands after tone mapping.
        // The shoulder is stretched so that white maps just below 1, preserving highlight gradation.
        val white = exp(anchor + shift + (q(0.999) - anchor) * compress * p.style.contrast + 0.3f)
        val shoulderSoft = max(1f - p.shoulder, (white - p.shoulder) / 4.6f)
        lap("global")

        // 2. Tiles.
        val core = 0.02f
        val gmW = gain?.let { min(it.width, 512) } ?: 0
        val gmH = gain?.let { min(it.height, 512) } ?: 0
        val sumHdr = DoubleArray(gmW * gmH); val sumOut = DoubleArray(gmW * gmH)
        for (ty in 0 until h step TILE) for (tx in 0 until w step TILE) {
            val x0 = max(0, tx - PAD); val y0 = max(0, ty - PAD)
            val x1 = min(w, tx + TILE + PAD); val y1 = min(h, ty + TILE + PAD)
            val tw = x1 - x0; val th = y1 - y0
            val px = IntArray(tw * th); src.read(x0, y0, tw, th, px)
            val r = FloatArray(tw * th); val g = FloatArray(tw * th); val b = FloatArray(tw * th)
            val logL = Plane(tw, th)
            for (i in px.indices) {
                val c = px[i]; val x = x0 + i % tw; val y = y0 + i / tw
                var rr = DECODE[(c shr 16) and 255]; var gg = DECODE[(c shr 8) and 255]; var bb = DECODE[c and 255]
                if (gain != null) {
                    val fx = (x + 0.5f) / w; val fy = (y + 0.5f) / h
                    rr = gain.reconstruct(0, rr, fx, fy); gg = gain.reconstruct(1, gg, fx, fy); bb = gain.reconstruct(2, bb, fx, fy)
                }
                if (blackPoint > 0f) {
                    val k = 1f / (1f - blackPoint)
                    rr = ((rr - blackPoint) * k).coerceAtLeast(0f); gg = ((gg - blackPoint) * k).coerceAtLeast(0f); bb = ((bb - blackPoint) * k).coerceAtLeast(0f)
                }
                r[i] = rr; g[i] = gg; b[i] = bb
                logL.data[i] = ln(luminance(rr, gg, bb).coerceAtLeast(1e-5f))
            }
            val fine = boxMean(logL, 1)
            val out = IntArray((min(w, tx + TILE) - tx) * (min(h, ty + TILE) - ty))
            val ow = min(w, tx + TILE) - tx
            rows(min(h, ty + TILE) - ty) { ry ->
                val fy = ty + ry; val ly = fy - y0
                val rowHdr = if (gmW > 0) DoubleArray(gmW) else null
                val rowOut = if (gmW > 0) DoubleArray(gmW) else null
                for (fx in tx until min(w, tx + TILE)) {
                    val i = ly * tw + (fx - x0)
                    val b0 = baseAt(base, fx, fy, w, h)
                    val hiRaw = logL.data[i] - fine.data[i]
                    val mid = fine.data[i] - b0
                    val hi = if (hiRaw > core) hiRaw - core else if (hiRaw < -core) hiRaw + core else 0f
                    val dGain = 1f + (p.style.detail - 1f) * TAU2 / (TAU2 + mid * mid)
                    val mapped = anchor + shift + ((b0 - anchor) * compress + mid * dGain) * p.style.contrast + hiRaw + hi * p.sharpen
                    val lin = exp(mapped)
                    val display = rolloff(lin, p.shoulder, shoulderSoft)
                    val ratio = (display / exp(logL.data[i])).finiteOr(0f)
                    var rr = r[i] * ratio; var gg = g[i] * ratio; var bb = b[i] * ratio
                    val out3 = styleColor(rr, gg, bb, display, p)
                    rr = out3[0]; gg = out3[1]; bb = out3[2]
                    out[ry * ow + (fx - tx)] = (0xFF shl 24) or (enc(rr) shl 16) or (enc(gg) shl 8) or enc(bb)
                    if (rowHdr != null && rowOut != null) {
                        val cx = min(gmW - 1, fx * gmW / w)
                        rowHdr[cx] += exp(logL.data[i]).toDouble(); rowOut[cx] += luminance(rr, gg, bb).toDouble()
                    }
                }
                if (rowHdr != null && rowOut != null) {
                    val cy = min(gmH - 1, fy * gmH / h)
                    synchronized(sumHdr) { for (cx in 0 until gmW) { sumHdr[cy * gmW + cx] += rowHdr[cx]; sumOut[cy * gmW + cx] += rowOut[cx] } }
                }
            }
            sink.write(tx, ty, ow, min(h, ty + TILE) - ty, out)
        }
        lap("tiles")
        val newMap = if (gain != null) encodeGainMap(gmW, gmH, sumHdr, sumOut, w.toDouble() * h / (gmW.toDouble() * gmH)) else null
        lap("gainmap")
        return FinishResult(drStops, compress, gain != null, compress, blackPoint, newMap, t)
    }

    private fun hdrLum(c: Int, gain: GainMapData?, fx: Float, fy: Float): Float {
        var r = DECODE[(c shr 16) and 255]; var g = DECODE[(c shr 8) and 255]; var b = DECODE[c and 255]
        if (gain != null) { r = gain.reconstruct(0, r, fx, fy); g = gain.reconstruct(1, g, fx, fy); b = gain.reconstruct(2, b, fx, fy) }
        return luminance(r, g, b)
    }

    private fun baseAt(base: Plane, x: Int, y: Int, w: Int, h: Int): Float {
        val fx = ((x + 0.5f) * base.width / w - 0.5f).coerceIn(0f, (base.width - 1).toFloat())
        val fy = ((y + 0.5f) * base.height / h - 0.5f).coerceIn(0f, (base.height - 1).toFloat())
        val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(x0 + 1, base.width - 1); val y1 = min(y0 + 1, base.height - 1)
        val tx = fx - x0; val ty = fy - y0
        return (base[x0, y0] * (1 - tx) + base[x1, y0] * tx) * (1 - ty) + (base[x0, y1] * (1 - tx) + base[x1, y1] * tx) * ty
    }

    /**
     * Identity below the shoulder k, then an exponential approach to 1:
     * y = k + (1−k)·(1 − e^{−(x−k)/s}). With s = 1−k the curve is C¹ at k; larger s (set from
     * the scene white) trades a slightly softer knee for gradation across several stops of HDR.
     */
    fun rolloff(x: Float, k: Float, s: Float = 1f - k): Float {
        if (x <= k) return x.coerceAtLeast(0f)
        val span = 1f - k
        return k + span * (1f - exp(-(x - k) / s.coerceAtLeast(span)))
    }

    /**
     * Skin weight in [0,1] for linear RGB: skin reflectance is ordered R > G > B with the green
     * position t = (g−b)/(r−b) in a narrow band (≈0.3–0.45 in linear light) and moderate chroma.
     */
    fun skinWeight(r: Float, g: Float, b: Float): Float {
        if (!(r > g && g > b)) return 0f
        val t = (g - b) / (r - b)
        // Measured skin in linear RGB clusters near t ≈ 0.3–0.45 (gamma-encoded values sit higher).
        val hue = (1f - abs(t - 0.38f) / 0.35f).coerceIn(0f, 1f)
        val chroma = ((r - b) / (r + 1e-4f)).coerceIn(0f, 1f)
        val chromaW = if (chroma < 0.15f) chroma / 0.15f else if (chroma > 0.8f) ((1f - chroma) / 0.2f).coerceAtLeast(0f) else 1f
        return hue * chromaW
    }

    /** Warmth, saturation (skin-protected), mono and hue-preserving gamut compression. */
    fun styleColor(r0: Float, g0: Float, b0: Float, y: Float, p: FinishParams): FloatArray {
        var r = r0; var g = g0; var b = b0
        val s = p.style
        if (s.warmth != 0f) {
            r *= 1f + s.warmth; b *= 1f - s.warmth
            val ly = luminance(r, g, b)
            if (ly > 1e-6f) { val k = y / ly; r *= k; g *= k; b *= k }
        }
        if (s.mono) { r = y; g = y; b = y }
        else {
            var sat = s.saturation
            if (p.skinProtect && sat > 1f) sat = 1f + (sat - 1f) * (1f - 0.75f * skinWeight(r, g, b))
            r = y + (r - y) * sat; g = y + (g - y) * sat; b = y + (b - y) * sat
        }
        val maxC = maxOf(r, g, b); val minC = minOf(r, g, b)
        if (maxC > 1f || minC < 0f) {
            val sHi = if (maxC > 1f) (1f - y) / (maxC - y) else 1f
            val sLo = if (minC < 0f) y / (y - minC) else 1f
            val k = minOf(sHi, sLo).coerceIn(0f, 1f).finiteOr(0f)
            r = y + (r - y) * k; g = y + (g - y) * k; b = y + (b - y) * k
        }
        return floatArrayOf(r, g, b)
    }

    /** New single-channel gain map: per cell log2(HDR / Nova SDR), normalised to [min, max]. */
    private fun encodeGainMap(gw: Int, gh: Int, hdr: DoubleArray, out: DoubleArray, cellArea: Double): GainMapData? {
        if (gw <= 0 || gh <= 0) return null
        val eps = 1f / 64f
        val logs = FloatArray(gw * gh) { i ->
            // Cell means; ε matches the encoded ε_sdr/ε_hdr so decoders reproduce HDR ≈ (SDR+ε)·r − ε.
            val ratio = (hdr[i] / cellArea + eps) / (out[i] / cellArea + eps)
            (ln(ratio.coerceIn(0.5, 64.0)) / ln(2.0)).toFloat()
        }
        val lo = 0f.coerceAtMost(logs.min()); val hi = max(lo + 0.1f, logs.max())
        val data = FloatArray(logs.size) { ((logs[it] - lo) / (hi - lo)).coerceIn(0f, 1f) }
        return GainMapData(gw, gh, 1, data, FloatArray(3) { 2f.pow(lo) }, FloatArray(3) { 2f.pow(hi) },
            FloatArray(3) { 1f }, FloatArray(3) { eps }, FloatArray(3) { eps })
    }
}
