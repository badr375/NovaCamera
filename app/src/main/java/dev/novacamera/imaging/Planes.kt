package dev.novacamera.imaging

import java.util.stream.IntStream

/** Single-channel float image, row-major. Values are linear light unless stated otherwise. */
class Plane(val width: Int, val height: Int, val data: FloatArray = FloatArray(width * height)) {
    init { require(data.size == width * height) { "plane size mismatch" } }
    operator fun get(x: Int, y: Int) = data[y * width + x]
    operator fun set(x: Int, y: Int, v: Float) { data[y * width + x] = v }
    /** Clamped (edge-replicated) access, for filters near borders. */
    fun at(x: Int, y: Int) = data[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]
    fun copy() = Plane(width, height, data.copyOf())
}

/** Planar linear RGB image. */
class RgbImage(val width: Int, val height: Int) {
    val r = Plane(width, height)
    val g = Plane(width, height)
    val b = Plane(width, height)
    val planes get() = listOf(r, g, b)
}

/** Runs [body] for every row, in parallel when the image is large enough to amortise threads. */
internal inline fun rows(height: Int, crossinline body: (Int) -> Unit) {
    if (height < 64) for (y in 0 until height) body(y)
    else IntStream.range(0, height).parallel().forEach { body(it) }
}

/** Replaces NaN/±Inf with [fallback]; the pipeline never lets non-finite values propagate. */
internal fun Float.finiteOr(fallback: Float) = if (this.isFinite()) this else fallback

/**
 * O(1)-per-pixel box mean, separable: a running-sum pass along rows, then along columns.
 * Accumulators are double precision (no drift over 4000-pixel runs); storage stays float, so the
 * extra memory is one plane. Radius r gives a (2r+1)² window, clipped at the borders.
 */
fun boxMean(src: Plane, r: Int): Plane {
    val w = src.width; val h = src.height
    val tmp = Plane(w, h)
    rows(h) { y ->
        val row = y * w
        var sum = 0.0
        for (x in 0..minOf(r, w - 1)) sum += src.data[row + x]
        for (x in 0 until w) {
            val x0 = x - r; val x1 = x + r
            tmp.data[row + x] = (sum / (minOf(x1, w - 1) - maxOf(x0, 0) + 1)).toFloat()
            if (x1 + 1 < w) sum += src.data[row + x1 + 1]
            if (x0 >= 0) sum -= src.data[row + x0]
        }
    }
    val out = Plane(w, h)
    // Column pass in vertical strips so each thread walks memory with a small stride footprint.
    val strips = (w + 63) / 64
    rows(strips) { s ->
        val xs = s * 64; val xe = minOf(w, xs + 64)
        val sums = DoubleArray(xe - xs)
        for (y in 0..minOf(r, h - 1)) for (x in xs until xe) sums[x - xs] += tmp.data[y * w + x]
        for (y in 0 until h) {
            val y0 = y - r; val y1 = y + r
            val n = minOf(y1, h - 1) - maxOf(y0, 0) + 1
            for (x in xs until xe) {
                out.data[y * w + x] = (sums[x - xs] / n).toFloat()
                if (y1 + 1 < h) sums[x - xs] += tmp.data[(y1 + 1) * w + x]
                if (y0 >= 0) sums[x - xs] -= tmp.data[y0 * w + x]
            }
        }
    }
    return out
}

/**
 * Guided filter (He, Sun & Tang, ECCV 2010 / TPAMI 2013). The output is locally an affine
 * function of the guide, q = a·I + b. It is edge-preserving without the gradient-reversal halos of
 * bilateral filtering, and O(N) in the radius. [eps] is the variance regulariser: structure with
 * local variance ≫ eps is kept, ≪ eps is smoothed. Tying eps to the noise variance makes the
 * filter noise-adaptive.
 */
fun guidedFilter(guide: Plane, src: Plane, r: Int, eps: Float): Plane {
    val w = guide.width; val h = guide.height
    val n = w * h
    val ii = Plane(w, h); val ip = Plane(w, h)
    for (i in 0 until n) { ii.data[i] = guide.data[i] * guide.data[i]; ip.data[i] = guide.data[i] * src.data[i] }
    val mI = boxMean(guide, r); val mP = boxMean(src, r)
    val mII = boxMean(ii, r); val mIP = boxMean(ip, r)
    val a = Plane(w, h); val b = Plane(w, h)
    for (i in 0 until n) {
        val varI = (mII.data[i] - mI.data[i] * mI.data[i]).coerceAtLeast(0f)
        val cov = mIP.data[i] - mI.data[i] * mP.data[i]
        val ai = cov / (varI + eps)
        a.data[i] = ai
        b.data[i] = mP.data[i] - ai * mI.data[i]
    }
    val mA = boxMean(a, r); val mB = boxMean(b, r)
    val out = Plane(w, h)
    for (i in 0 until n) out.data[i] = (mA.data[i] * guide.data[i] + mB.data[i]).finiteOr(src.data[i])
    return out
}

/** Area-average downsample by an integer factor (anti-aliased for box-limited content). */
fun downsample(src: Plane, f: Int): Plane {
    if (f <= 1) return src.copy()
    val w = maxOf(1, src.width / f); val h = maxOf(1, src.height / f)
    val out = Plane(w, h)
    rows(h) { y ->
        for (x in 0 until w) {
            var s = 0f
            for (dy in 0 until f) for (dx in 0 until f) s += src.at(x * f + dx, y * f + dy)
            out.data[y * w + x] = s / (f * f)
        }
    }
    return out
}

/** Bilinear upsample to an exact size (pixel-centre aligned). */
fun upsample(src: Plane, w: Int, h: Int): Plane {
    val out = Plane(w, h)
    val sx = src.width.toFloat() / w; val sy = src.height.toFloat() / h
    rows(h) { y ->
        val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (src.height - 1).toFloat())
        val y0 = fy.toInt(); val y1 = minOf(y0 + 1, src.height - 1); val ty = fy - y0
        for (x in 0 until w) {
            val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (src.width - 1).toFloat())
            val x0 = fx.toInt(); val x1 = minOf(x0 + 1, src.width - 1); val tx = fx - x0
            val top = src[x0, y0] * (1 - tx) + src[x1, y0] * tx
            val bot = src[x0, y1] * (1 - tx) + src[x1, y1] * tx
            out.data[y * w + x] = top * (1 - ty) + bot * ty
        }
    }
    return out
}

/**
 * Local Wiener (Lee) shrinkage of the detail that a smoother removed. With r = src − smooth and
 * local residual variance v (box window), the MMSE gain for signal-plus-white-noise is
 * g = max(0, v − n)/v: where the residual is explained by noise (v ≈ n) it is discarded, where it
 * carries real structure (v ≫ n) it is restored. n is the noise variance of src at this scale.
 */
fun wienerRestore(src: Plane, smooth: Plane, noiseVar: Float, radius: Int = 2): Plane {
    val n = src.data.size
    val r = Plane(src.width, src.height, FloatArray(n) { src.data[it] - smooth.data[it] })
    val v = boxMean(Plane(src.width, src.height, FloatArray(n) { r.data[it] * r.data[it] }), radius)
    return Plane(src.width, src.height, FloatArray(n) {
        val vi = v.data[it]
        val g = if (vi > 1e-12f) ((vi - noiseVar) / vi).coerceIn(0f, 1f) else 0f
        smooth.data[it] + g * r.data[it]
    })
}
