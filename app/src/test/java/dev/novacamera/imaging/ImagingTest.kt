package dev.novacamera.imaging

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic validation of the imaging core. These tests prove mathematical behaviour on known
 * inputs; they say nothing about how the S24's real RAW data renders.
 */
class ImagingTest {
    private fun scene(w: Int, h: Int): RgbImage {
        // Smooth colour gradients plus a band-limited texture (no aliasing at Nyquist).
        val img = RgbImage(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val tex = 0.08f * sin(2 * PI * x / 9.0).toFloat() * sin(2 * PI * y / 11.0).toFloat()
            img.r.data[i] = 0.3f + 0.4f * x / w + tex
            img.g.data[i] = 0.4f + 0.3f * y / h + tex
            img.b.data[i] = 0.5f - 0.3f * x / w + tex
        }
        return img
    }

    private fun mosaic(img: RgbImage, cfa: Cfa): Plane {
        val p = Plane(img.width, img.height)
        for (y in 0 until img.height) for (x in 0 until img.width) p[x, y] = img.planes[cfa.colorAt(x, y)][x, y]
        return p
    }

    private fun psnr(a: RgbImage, b: RgbImage, border: Int = 4): Double {
        var se = 0.0; var n = 0
        for (c in 0..2) for (y in border until a.height - border) for (x in border until a.width - border) {
            val d = a.planes[c][x, y] - b.planes[c][x, y]; se += d * d; n++
        }
        return 10 * log10(1.0 / (se / n))
    }

    @Test fun mhcBeatsBilinearOnBandLimitedTexture() {
        for (cfa in Cfa.entries) {
            val truth = scene(96, 80)
            val bayer = mosaic(truth, cfa)
            val mhc = psnr(truth, demosaicMhc(bayer, cfa))
            val bil = psnr(truth, demosaicBilinear(bayer, cfa))
            assertTrue("$cfa MHC PSNR $mhc", mhc > 33)
            assertTrue("$cfa MHC $mhc should beat bilinear $bil", mhc > bil + 2)
        }
    }

    @Test fun demosaicIsExactOnFlatColour() {
        val img = RgbImage(16, 16)
        img.r.data.fill(0.2f); img.g.data.fill(0.5f); img.b.data.fill(0.7f)
        val out = demosaicMhc(mosaic(img, Cfa.GBRG), Cfa.GBRG)
        for (c in 0..2) for (v in out.planes[c].data) assertEquals(img.planes[c].data[0], v, 1e-5f)
    }

    @Test fun cfaCodesMatchCamera2() {
        assertEquals(Cfa.RGGB, Cfa.fromCamera2(0))
        assertEquals(Cfa.GBRG, Cfa.fromCamera2(2))     // S24 main module
        assertEquals(0, Cfa.GBRG.colorAt(0, 1))        // R below the first G
        assertEquals(2, Cfa.BGGR.colorAt(0, 0))
    }

    @Test fun poissonGaussianModelPredictsMeasuredNoise() {
        val model = NoiseModel(scale = 2e-4f, offset = 1e-6f)
        val rnd = Random(7)
        for (x in listOf(0.02f, 0.1f, 0.5f)) {
            // Simulate photon counts: Poisson with mean x/S, scaled back, plus Gaussian read noise.
            val lambda = x / model.scale
            val samples = DoubleArray(20000) {
                val photons = if (lambda > 50) lambda + sqrt(lambda) * rnd.nextGaussian() else poisson(rnd, lambda.toDouble())
                photons * model.scale + sqrt(model.offset.toDouble()) * rnd.nextGaussian()
            }
            val mean = samples.average()
            val variance = samples.sumOf { (it - mean) * (it - mean) } / (samples.size - 1)
            assertEquals("variance at $x", model.variance(x).toDouble(), variance, model.variance(x) * 0.05)
        }
        assertEquals(model.variance(0.1f) / 4, model.afterAveraging(4).variance(0.1f), 1e-12f)
        assertTrue(model.snr(0.4f) > model.snr(0.1f))
    }

    private fun poisson(rnd: Random, lambda: Double): Double {
        val l = Math.exp(-lambda); var k = 0; var p = 1.0
        do { k++; p *= rnd.nextDouble() } while (p > l)
        return (k - 1).toDouble()
    }

    @Test fun boxMeanMatchesBruteForce() {
        val rnd = Random(3)
        val p = Plane(37, 23, FloatArray(37 * 23) { rnd.nextFloat() })
        val fast = boxMean(p, 3)
        for (y in 0 until 23) for (x in 0 until 37) {
            var s = 0.0; var n = 0
            for (yy in maxOf(0, y - 3)..minOf(22, y + 3)) for (xx in maxOf(0, x - 3)..minOf(36, x + 3)) { s += p[xx, yy]; n++ }
            assertEquals((s / n).toFloat(), fast[x, y], 1e-5f)
        }
    }

    @Test fun guidedFilterRemovesNoiseButKeepsEdges() {
        val w = 64; val h = 32
        val rnd = Random(11)
        val clean = Plane(w, h, FloatArray(w * h) { if (it % w < w / 2) 0.2f else 0.8f })
        val sigma = 0.03f
        val noisy = Plane(w, h, FloatArray(w * h) { clean.data[it] + sigma * rnd.nextGaussian().toFloat() })
        val out = guidedFilter(noisy, noisy, 3, 4 * sigma * sigma)
        fun rmse(a: Plane, cols: IntRange) = sqrt((0 until h).flatMap { y -> cols.map { x -> (a[x, y] - clean[x, y]).let { it * it } } }.average())
        val flat = 4..24
        assertTrue("noise should drop", rmse(out, flat) < 0.5 * rmse(noisy, flat))
        // Edge preserved: the step stays steep (values 2 px each side remain near their plateaus).
        val left = (0 until h).map { out[w / 2 - 3, it] }.average(); val right = (0 until h).map { out[w / 2 + 2, it] }.average()
        assertTrue("edge contrast kept: ${right - left}", right - left > 0.5)
    }

    @Test fun matrixInverseAndSingularity() {
        val m = Mat3(doubleArrayOf(2.0, 0.5, 0.1, 0.3, 1.5, 0.2, 0.1, 0.4, 1.2))
        val id = m * m.inverse()
        for (i in 0..8) assertEquals(if (i % 4 == 0) 1.0 else 0.0, id.m[i], 1e-12)
        assertThrows(IllegalArgumentException::class.java) { Mat3(DoubleArray(9) { 1.0 }).inverse() }
    }

    @Test fun xyzToSrgbMapsD50WhiteToEqualRgb() {
        val d50 = doubleArrayOf(0.9642, 1.0, 0.8251)
        val rgb = Mat3.XYZ_D50_TO_SRGB * d50
        rgb.forEach { assertEquals(1.0, it, 2e-3) }
        val p3 = Mat3.XYZ_D50_TO_P3 * d50
        p3.forEach { assertEquals(1.0, it, 3e-3) }
    }

    @Test fun mcCamyCctIsAccurateForStandardIlluminants() {
        assertEquals(6504.0, cctFromXy(0.31271, 0.32902), 15.0)  // D65
        assertEquals(2856.0, cctFromXy(0.44757, 0.40745), 15.0)  // A
    }

    /** Synthetic camera: XYZ→camera = CM for both illuminants; forward matrix consistent with it. */
    private fun syntheticCalibration(): Pair<ColorCalibration, Mat3> {
        val cm = Mat3(doubleArrayOf(0.9, 0.1, -0.05, -0.3, 1.2, 0.08, 0.05, -0.2, 0.9))
        // White-balanced camera → XYZ D50 must send (1,1,1) to D50 white.
        val d50 = doubleArrayOf(0.9642, 1.0, 0.8251)
        val camWhite = cm * d50
        val fm = cm.inverse() * Mat3.diag(camWhite)
        return ColorCalibration(cm, cm, fm, fm, cct1 = 6504.0, cct2 = 2856.0) to cm
    }

    @Test fun neutralSurfaceRendersNeutral() {
        val (cal, cm) = syntheticCalibration()
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val neutral = cm * d65 // camera response to a grey card under D65
        val xyz = cal.cameraToXyzD50(neutral) * neutral
        // Exact claim: the as-shot neutral maps to the D50 white point (relative to Y).
        val d50 = doubleArrayOf(0.9642, 1.0, 0.8251)
        for (i in 0..2) assertEquals(d50[i], xyz[i] / xyz[1], 1e-9)
        // Display side: equal RGB within the 7-digit precision of the published sRGB matrix.
        val rgb = Mat3.XYZ_D50_TO_SRGB * xyz
        assertEquals(rgb[0], rgb[1], 2e-3); assertEquals(rgb[1], rgb[2], 2e-3)
    }

    @Test fun illuminantWeightIsLinearInMired() {
        val (cal, _) = syntheticCalibration()
        assertEquals(1.0, cal.weight(6504.0), 1e-9)
        assertEquals(0.0, cal.weight(2856.0), 1e-9)
        assertEquals(1.0, cal.weight(9000.0), 1e-9)     // clamped
        val mid = 1 / ((1 / 6504.0 + 1 / 2856.0) / 2)    // halfway in mired
        assertEquals(0.5, cal.weight(mid), 1e-9)
        assertEquals(1.0, illuminantCct(21)!! / 6504.0, 1e-9)
        assertNull(illuminantCct(99))
    }

    @Test fun transferFunctionRoundTripsAndIsMonotonic() {
        for (i in 0..100) {
            val v = i / 100f
            assertEquals(v, srgbDecode(srgbEncode(v)), 1e-4f)
        }
        assertEquals(0f, srgbEncode(Float.NaN), 0f)
        var last = -1f
        for (i in 0..200) { val f = RawPipeline.filmic(i / 20f); assertTrue(f >= last); last = f }
        assertTrue(RawPipeline.filmic(100f) <= 1f)
        assertEquals(0f, RawPipeline.filmic(-1f), 0f)
    }

    private fun syntheticRaw(w: Int, h: Int, level: (Int, Int, Int) -> Float, cfa: Cfa = Cfa.GBRG): RawFrame {
        val black = 64f; val white = 1023f
        val data = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            (black + level(x, y, cfa.colorAt(x, y)).coerceIn(0f, 1f) * (white - black)).toInt().toShort()
        }
        return RawFrame(w, h, cfa, data, floatArrayOf(black, black, black, black), white)
    }

    @Test fun pipelineRendersGreyCardNeutralAndFinite() {
        val (cal, cm) = syntheticCalibration()
        val neutral = cm * doubleArrayOf(0.95047, 1.0, 1.08883)
        val scale = 0.25 / neutral.max()
        val raw = syntheticRaw(64, 48, { _, _, c -> (neutral[c] * scale).toFloat() })
        val out = RawPipeline.render(raw, RawMetadata(cal, neutral, NoiseModel(1e-4f, 1e-6f)), RenderParams(output = OutputSpace.SRGB))
        val px = out.argb[24 * 64 + 32]
        val r = (px shr 16) and 255; val g = (px shr 8) and 255; val b = px and 255
        assertTrue("grey stays grey: $r,$g,$b", abs(r - g) <= 2 && abs(g - b) <= 2)
        assertTrue("mid-grey lands mid-scale: $g", g in 90..200)
        assertEquals(setOf("global", "normalize", "demosaic", "denoise", "color", "tone+encode"), out.timingsMs.keys)
    }

    @Test fun pipelineSurvivesExtremes() {
        val (cal, cm) = syntheticCalibration()
        val neutral = cm * doubleArrayOf(0.95047, 1.0, 1.08883)
        for (level in listOf(0f, 1f)) {
            val raw = syntheticRaw(32, 32, { _, _, _ -> level })
            val out = RawPipeline.render(raw, RawMetadata(cal, neutral, NoiseModel(1e-4f, 1e-6f)))
            val g = (out.argb[16 * 32 + 16] shr 8) and 255
            if (level == 0f) assertTrue("black stays dark: $g", g < 40) else assertTrue("clipped stays bright: $g", g > 200)
        }
    }

    @Test fun shadingMapInterpolatesAndSplitsGreens() {
        // 2x2 map: gain 1 at the left column, 3 at the right column, channel-specific.
        val g = FloatArray(2 * 2 * 4) { i -> val col = (i / 4) % 2; (if (col == 0) 1f else 3f) + (i % 4) * 0.1f }
        val map = ShadingMap(2, 2, g)
        assertEquals(1f, map.gain(0, 0, 0, 101, 51), 1e-6f)
        assertEquals(3f, map.gain(0, 100, 50, 101, 51), 1e-6f)
        assertEquals(2f, map.gain(0, 50, 20, 101, 51), 1e-6f)          // midway, linear
        assertEquals(2.3f, map.gain(3, 50, 20, 101, 51), 1e-5f)        // B channel offset
        // BGGR: (1,0) is green on a blue row -> G_odd (2); (0,1) green on a red row -> G_even (1).
        assertEquals(2, map.channelAt(Cfa.BGGR, 1, 0))
        assertEquals(1, map.channelAt(Cfa.BGGR, 0, 1))
        assertEquals(0, map.channelAt(Cfa.BGGR, 1, 1))
        assertEquals(3, map.channelAt(Cfa.BGGR, 0, 0))
    }

    @Test fun shadingCorrectionFlattensVignetting() {
        val w = 64; val h = 48
        // Radial falloff baked into the raw; the matching gain map must undo it.
        fun falloff(x: Int, y: Int): Float { val dx = (x - (w - 1) / 2f) / w; val dy = (y - (h - 1) / 2f) / h; return 1f / (1f + 3f * (dx * dx + dy * dy)) }
        val raw = syntheticRaw(w, h, { x, y, _ -> 0.4f * falloff(x, y) }, Cfa.RGGB)
        val cols = 9; val rws = 7
        val gains = FloatArray(cols * rws * 4) { i ->
            val c = (i / 4) % cols; val r = (i / 4) / cols
            1f / falloff(Math.round(c * (w - 1f) / (cols - 1)), Math.round(r * (h - 1f) / (rws - 1)))
        }
        val flat = normalize(raw, ShadingMap(cols, rws, gains))
        val center = flat[w / 2, h / 2]; val corner = flat[1, 1]
        val raw0 = normalize(raw)
        assertTrue("uncorrected corner is darker", raw0[1, 1] < 0.8f * raw0[w / 2, h / 2])
        assertEquals("corrected corner matches centre", center, corner, 0.02f)
    }

    @Test fun colorMatrixPathMapsNeutralToD50() {
        val (cal, cm) = syntheticCalibration()
        val noFm = cal.copy(forwardMatrix1 = null, forwardMatrix2 = null)
        val neutral = cm * doubleArrayOf(0.95047, 1.0, 1.08883)
        val xyz = noFm.cameraToXyzD50(neutral) * neutral
        val d50 = doubleArrayOf(0.9642, 1.0, 0.8251)
        for (i in 0..2) assertEquals(d50[i], xyz[i], 1e-6)
        // Bradford of a white onto itself is the identity.
        val id = ColorCalibration.bradford(d50, d50)
        for (i in 0..8) assertEquals(if (i % 4 == 0) 1.0 else 0.0, id.m[i], 1e-9)
    }

    @Test fun wienerRestoreKeepsDetailAndRemovesNoise() {
        val w = 96; val h = 64; val rnd = Random(9)
        val sigma = 0.05f
        // Left: flat + noise (residual should be discarded). Right: strong texture (kept).
        val clean = Plane(w, h, FloatArray(w * h) { i -> val x = i % w; if (x < w / 2) 0.5f else 0.5f + 0.3f * sin(x * 1.3).toFloat() })
        val noisy = Plane(w, h, FloatArray(w * h) { clean.data[it] + sigma * rnd.nextGaussian().toFloat() })
        val smooth = boxMean(noisy, 3)
        val out = wienerRestore(noisy, smooth, sigma * sigma)
        fun err(p: Plane, xs: IntRange) = sqrt((4 until h - 4).flatMap { y -> xs.map { x -> (p[x, y] - clean[x, y]).let { it * it } } }.average())
        val flat = 6 until w / 2 - 6; val tex = w / 2 + 6 until w - 6
        assertTrue("flat area denoised", err(out, flat) < 0.6 * err(noisy, flat))
        assertTrue("texture restored vs plain smoothing: ${err(out, tex)} vs ${err(smooth, tex)}", err(out, tex) < 0.5 * err(smooth, tex))
    }

    @Test fun tilingDoesNotChangeTheResult() {
        // Same frame rendered as one tile and as 32-px tiles: interiors must match closely.
        // (Chroma denoise works at half resolution, so tiny differences near seams are allowed.)
        val (cal, cm) = syntheticCalibration()
        val neutral = cm * doubleArrayOf(0.95047, 1.0, 1.08883)
        val rnd = Random(5)
        val raw = syntheticRaw(150, 110, { x, y, c ->
            ((0.15 + 0.5 * x / 150.0 + 0.05 * sin(x / 3.0) * sin(y / 4.0)) * neutral[c] / neutral.max() + 0.01 * rnd.nextGaussian()).toFloat()
        })
        val meta = RawMetadata(cal, neutral, NoiseModel(1e-4f, 1e-6f))
        val whole = RawPipeline.render(raw, meta, tile = 4096)
        val tiled = RawPipeline.render(raw, meta, tile = 32)
        var worst = 0
        for (i in whole.argb.indices) for (sh in intArrayOf(16, 8, 0)) {
            worst = maxOf(worst, abs(((whole.argb[i] shr sh) and 255) - ((tiled.argb[i] shr sh) and 255)))
        }
        assertTrue("max 8-bit difference $worst", worst <= 2)
    }

    @Test fun localToneMappingCompressesRangeWithoutHalos() {
        // A bright window (16x) next to a dark interior: local TM should keep both readable and
        // must not create a dark ring (halo) next to the edge.
        val (cal, cm) = syntheticCalibration()
        val neutral = cm * doubleArrayOf(0.95047, 1.0, 1.08883)
        val s = 0.9 / neutral.max()
        val w = 128; val h = 64
        val raw = syntheticRaw(w, h, { x, _, c -> ((if (x >= w / 2) 1.0 else 1.0 / 16) * neutral[c] * s).toFloat() })
        val meta = RawMetadata(cal, neutral, NoiseModel(1e-5f, 1e-7f))
        fun g(img: Rendered, x: Int) = (img.argb[(h / 2) * w + x] shr 8) and 255
        val local = RawPipeline.render(raw, meta, RenderParams(localStrength = 1f, baseRange = 1.5f, exposureGain = 0.2f))
        val global = RawPipeline.render(raw, meta, RenderParams(localStrength = 0f, exposureGain = 0.2f))
        assertTrue("dark side lifted by local TM: ${g(local, 10)} vs ${g(global, 10)}", g(local, 10) > g(global, 10))
        // Halo check: the dark plateau near the edge is not darker than far from it (within 6 codes).
        assertTrue("no dark halo: ${g(local, w / 2 - 3)} vs ${g(local, 10)}", g(local, w / 2 - 3) >= g(local, 10) - 6)
        assertTrue("bright side not clipped to white: ${g(local, w - 10)}", g(local, w - 10) < 255)
    }
}
