package dev.novacamera.camera

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TelemetryOpticsTest {
    // Module geometry reported by Camera2 on the owner's S24 (model-level values).
    private val main = LensModel("5", 5.4f, 8.16f, 6.12f, 10f, true)
    private val ultra = LensModel("2", 2.2f, 5.6f, 4.2f, 0f, false)
    private val tele = LensModel("6", 7.0f, 3.648f, 2.736f, 2f, true)

    @Test fun summaryMatchesHandComputedStatistics() {
        val s = Summary.of(listOf(2.0, 4.0, 4.0, 4.0, 5.0, 5.0, 7.0, 9.0))!!
        assertEquals(8, s.n)
        assertEquals(5.0, s.mean, 1e-9)
        assertEquals(2.138, s.sd, 1e-3)                 // sample SD (n-1)
        assertEquals(4.0, s.median, 1e-9)
        assertEquals(9.0, s.p95, 1e-9)
        val half = 2.365 * 2.138 / Math.sqrt(8.0)          // t(0.975, df = 7)
        assertEquals(5.0 - half, s.ciLow, 1e-2)
        assertEquals(5.0 + half, s.ciHigh, 1e-2)
        assertNull(Summary.of(listOf(Double.NaN)))
        assertEquals(0.0, Summary.of(listOf(3.0))!!.sd, 0.0)
        assertEquals(1.96, Summary.t95(500), 0.0)
    }

    @Test fun sessionReportsFailureRateAndExcludesFailuresFromLatency() {
        val session = CaptureSession(capacity = 10)
        fun rec(mode: String, lag: Double?, saved: Long?, error: String? = null) = CaptureRecord(
            mode, false, 1f, "5", 1f, 5.4f, 100, 10_000_000, 4, 1f, lag, 20, saved, 0, error)
        session.add(rec("Fast", 40.0, 900))
        session.add(rec("Fast", 60.0, 1100))
        session.add(rec("Fast", null, null, "CAPTURE_3"))
        session.add(rec("Night", 50.0, 2500))
        val fast = session.report().single { it.mode == "Fast" }
        assertEquals(3, fast.attempts)
        assertEquals(1, fast.failures)
        assertEquals(1.0 / 3, fast.failureRate, 1e-9)
        assertEquals(50.0, fast.shutterLag!!.mean, 1e-9)
        assertEquals(2, fast.saved!!.n)
        val doc = JSONObject(session.export("test", JSONObject()))
        assertEquals("nova-capture-session/1", doc.getString("schema"))
        assertEquals(4, doc.getJSONArray("captures").length())
        assertFalse(doc.toString().contains("content://"))
    }

    @Test fun nativeRatiosMatchMarketedLensSteps() {
        assertEquals(22.9f, main.equivalentFocalMm, 0.2f)
        assertEquals(0.59f, ultra.nativeRatio(main), 0.02f)
        assertEquals(2.90f, tele.nativeRatio(main), 0.05f)
        assertEquals(10f, main.closestFocusCm, 0.01f)
        assertEquals(50f, tele.closestFocusCm, 0.01f)
    }

    @Test fun cropFactorExplainsDigitalZoomLoss() {
        assertEquals(1f, cropFactor(1f, 1f)!!, 1e-6f)
        assertEquals(3.45f, cropFactor(10f, tele.nativeRatio(main))!!, 0.05f)  // 10x on telephoto
        // Close subject at 10x: telephoto can't focus under 50 cm, so the main module is cropped 10x
        // => only 1 % of its pixels form the photo.
        assertEquals(10f, cropFactor(10f, 1f)!!, 1e-6f)
        assertNull(cropFactor(null, 1f))
        assertNull(cropFactor(2f, 0f))
        assertEquals(1f, cropFactor(0.6f, ultra.nativeRatio(main))!!, 0.02f) // ~pure optics
    }

    @Test fun adviceFollowsPhysics() {
        // Lens parked at closest focus and AF failed -> too close.
        assertTrue(Advice.TOO_CLOSE in adviceFor(main, 1f, AfState.NOT_FOCUSED_LOCKED, 10f, 10_000_000))
        assertFalse(Advice.TOO_CLOSE in adviceFor(main, 1f, AfState.FOCUSED_LOCKED, 10f, 10_000_000))
        assertFalse(Advice.TOO_CLOSE in adviceFor(ultra, 1f, AfState.NOT_FOCUSED_LOCKED, 0f, 10_000_000)) // fixed focus
        // Main (OIS, 23 mm eq): limit 4/23 s ≈ 0.17 s.
        assertFalse(Advice.HOLD_STILL in adviceFor(main, 1f, AfState.FOCUSED_LOCKED, 1f, 100_000_000))
        assertTrue(Advice.HOLD_STILL in adviceFor(main, 1f, AfState.FOCUSED_LOCKED, 1f, 250_000_000))
        // At 10x crop the equivalent focal length is ~230 mm: limit ~17 ms.
        assertTrue(Advice.HOLD_STILL in adviceFor(main, 10f, AfState.FOCUSED_LOCKED, 1f, 30_000_000))
        assertTrue(Advice.DIGITAL_ZOOM in adviceFor(main, 2.5f, null, null, null))
        assertFalse(Advice.DIGITAL_ZOOM in adviceFor(main, 2.0f, null, null, null))
    }

    @Test fun adviceFilterHasHysteresis() {
        val f = AdviceFilter(showAfter = 3, hideAfter = 2)
        val zoom = listOf(Advice.DIGITAL_ZOOM)
        assertNull(f.update(zoom)); assertNull(f.update(zoom))
        assertEquals(Advice.DIGITAL_ZOOM, f.update(zoom))
        assertEquals(Advice.DIGITAL_ZOOM, f.update(emptyList()))   // one miss: still shown
        assertNull(f.update(emptyList()))
        repeat(3) { f.update(listOf(Advice.DIGITAL_ZOOM, Advice.TOO_CLOSE)) }
        assertEquals(Advice.TOO_CLOSE, f.update(listOf(Advice.DIGITAL_ZOOM, Advice.TOO_CLOSE))) // priority
    }
}
