package dev.novacamera.imaging

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

class FinishingTest {
    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun ch(c: Int, s: Int) = (c shr s) and 255

    private fun gainMap(value: Float, max: Float) = GainMapData(4, 4, 1, FloatArray(16) { value },
        floatArrayOf(1f, 1f, 1f), floatArrayOf(max, max, max), floatArrayOf(1f, 1f, 1f),
        floatArrayOf(1 / 64f, 1 / 64f, 1 / 64f), floatArrayOf(1 / 64f, 1 / 64f, 1 / 64f))

    @Test fun gainMapFollowsUltraHdrFormula() {
        val gm = gainMap(1f, 8f)
        assertEquals(8f, gm.boost(0, 0.5f, 0.5f), 1e-4f)
        assertEquals((0.5f + 1 / 64f) * 8f - 1 / 64f, gm.reconstruct(1, 0.5f, 0.3f, 0.7f), 1e-4f)
        assertEquals(1f, gainMap(0f, 8f).boost(2, 0.1f, 0.9f), 1e-6f)
        assertEquals(Math.sqrt(8.0).toFloat(), gainMap(0.5f, 8f).boost(0, 0.5f, 0.5f), 1e-3f) // geometric midpoint
    }

    @Test fun rolloffIsMonotonicContinuousAndBounded() {
        var last = -1f
        for (i in 0..400) { val v = Finisher.rolloff(i / 50f, 0.82f); assertTrue(v >= last); assertTrue(v < 1f + 1e-6f); last = v }
        assertEquals(0.5f, Finisher.rolloff(0.5f, 0.82f), 0f)
        assertEquals(0.82f, Finisher.rolloff(0.8201f, 0.82f), 1e-3f)
    }

    @Test fun skinIsDetectedAndProtected() {
        assertTrue(Finisher.skinWeight(0.60f, 0.42f, 0.30f) > 0.8f)   // typical light skin, linear
        assertTrue(Finisher.skinWeight(0.25f, 0.15f, 0.10f) > 0.6f)   // darker skin
        assertEquals(0f, Finisher.skinWeight(0.2f, 0.5f, 0.2f), 0f)   // foliage
        assertEquals(0f, Finisher.skinWeight(0.2f, 0.3f, 0.6f), 0f)   // sky
        val vivid = FinishParams(style = Style.VIVID)
        val skin = Finisher.styleColor(0.60f, 0.42f, 0.30f, luminance(0.60f, 0.42f, 0.30f), vivid)
        val unprotected = Finisher.styleColor(0.60f, 0.42f, 0.30f, luminance(0.60f, 0.42f, 0.30f), vivid.copy(skinProtect = false))
        assertTrue("skin less saturated than without protection", skin[0] - skin[2] < unprotected[0] - unprotected[2])
    }

    @Test fun monoAndWarmthBehave() {
        val y = luminance(0.3f, 0.5f, 0.2f)
        val m = Finisher.styleColor(0.3f, 0.5f, 0.2f, y, FinishParams(style = Style.MONO))
        assertEquals(m[0], m[1], 1e-6f); assertEquals(m[1], m[2], 1e-6f)
        val warm = Finisher.styleColor(0.4f, 0.4f, 0.4f, 0.4f, FinishParams(style = Style.WARM))
        assertTrue(warm[0] > warm[2])
        assertEquals(0.4f, luminance(warm[0], warm[1], warm[2]), 1e-3f) // warmth keeps luminance
    }

    @Test fun sdrGreyPassesThroughNearlyUnchanged() {
        val img = ArgbImage(300, 200, IntArray(300 * 200) { argb(118, 118, 118) })
        val out = ArgbImage(300, 200)
        val res = Finisher.process(img, null, FinishParams(style = Style.NATURAL), out)
        val c = out.pixels[100 * 300 + 150]
        assertTrue("grey stays grey", abs(ch(c, 16) - ch(c, 8)) <= 1 && abs(ch(c, 8) - ch(c, 0)) <= 1)
        assertTrue("exposure preserved: ${ch(c, 8)}", abs(ch(c, 8) - 118) <= 6)
        assertNull(res.gainMap)
        assertFalse(res.hdrInput)
    }

    @Test fun ultraHdrHighlightsAreRecoveredIntoSdr() {
        // A clipped-white SDR sky whose gain map says it was 6x brighter in the scene, over a dark
        // foreground. Without HDR the sky is flat 255; with reconstruction + shoulder the sky must
        // keep gradation (its gain varies) and the foreground must lift.
        val w = 256; val h = 128
        val img = ArgbImage(w, h, IntArray(w * h) { i -> if (i / w < h / 2) argb(255, 255, 255) else argb(40, 40, 40) })
        val enc = FloatArray(16 * 8) { i -> if (i / 16 < 4) (i % 16) / 15f else 0f } // sky gain rises left→right
        val gm = GainMapData(16, 8, 1, enc, floatArrayOf(1f, 1f, 1f), floatArrayOf(6f, 6f, 6f), floatArrayOf(1f, 1f, 1f),
            floatArrayOf(1 / 64f, 1 / 64f, 1 / 64f), floatArrayOf(1 / 64f, 1 / 64f, 1 / 64f))
        val out = ArgbImage(w, h)
        val res = Finisher.process(img, gm, FinishParams(hdrStrength = 1f), out)
        assertTrue(res.hdrInput)
        assertTrue("wide range detected: ${res.dynamicRangeStops}", res.dynamicRangeStops > 4f)
        val left = ch(out.pixels[(h / 4) * w + 8], 8); val right = ch(out.pixels[(h / 4) * w + w - 8], 8)
        assertTrue("sky has gradation instead of clipping: $left vs $right", right - left >= 8)
        assertTrue("sky not clipped at right: $right", right < 255)
        val fg = ch(out.pixels[(3 * h / 4) * w + w / 2], 8)
        assertTrue("foreground lifted: $fg", fg > 40)
        // The new gain map re-encodes HDR / Nova-SDR and is valid.
        val ng = res.gainMap!!
        assertTrue(ng.data.all { it in 0f..1f })
        assertTrue(ng.ratioMax[0] >= ng.ratioMin[0])
        assertTrue("sky cells need boost on HDR displays", ng.boost(0, 0.95f, 0.2f) > 1.5f)
    }

    @Test fun finishingIsTileInvariant() {
        // Uses an image larger than one 512 px tile with a smooth gradient; seams would show as jumps.
        val w = 1100; val h = 60
        val img = ArgbImage(w, h, IntArray(w * h) { i -> val v = 30 + (i % w) * 200 / w; argb(v, v, v) })
        val out = ArgbImage(w, h)
        Finisher.process(img, null, FinishParams(), out)
        // Steps across the 512-px tile boundaries must look like steps elsewhere on the ramp.
        fun step(x: Int) = abs(ch(out.pixels[30 * w + x], 8) - ch(out.pixels[30 * w + x - 1], 8))
        val typical = (1 until w).map { step(it) }.sorted()[(w * 0.95).toInt()]
        for (seam in listOf(512, 1024)) assertTrue("seam at $seam: ${step(seam)} vs typical $typical", step(seam) <= typical + 1)
        assertEquals(0.0, ln(1.0), 0.0)
    }
}
