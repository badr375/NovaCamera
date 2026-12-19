package dev.novacamera.probe

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReportTest {
    @Test fun sessionAbsenceDiffersFromMissingEvidence() {
        assertEquals(false, sessionAnswer(false, false) { error("must not query") })
        assertNull(sessionAnswer(true, false) { true })
        assertNull(sessionAnswer(null, true) { true })
        assertNull(sessionAnswer(true, true) { error("OEM failure") })
        assertEquals(true, sessionAnswer(true, true) { true })
    }

    @Test fun failedMetadataDoesNotEraseTheNextRead() {
        val keys = KeyReads()
        assertNull(keys.read<Int>("a") { throw AssertionError("private") })
        assertNull(keys.read<Int>("b") { throw NoSuchFieldError() })
        assertNull(keys.read<Int>("c") { error("private") })
        assertEquals(3, keys.read("good") { 3 })
        assertEquals(setOf("a","b","c"), keys.failures)
    }
    @Test fun unknownIsNeverAbsence() {
        assertEquals(Availability.UNVERIFIED, classify(null, true))
        assertEquals(Availability.NATIVE, classify(true))
        assertEquals(Availability.UNSUPPORTED, classify(false))
        assertEquals(Availability.RESEARCH, classify(false, true))
        assertTrue(feature(null).isNull("value"))
        assertEquals("session-query", feature(false, source = "session-query").getString("source"))
    }

    @Test fun rawRequiresMatchingFormatAndCapability() {
        assertNull(rawSupport(true, false))
        assertNull(rawSupport(null, false))
        assertNull(rawSupport(false, true))
        assertEquals(false, rawSupport(false, false))
        assertEquals(true, rawSupport(true, true))
    }

    @Test fun redactsUnusualIdsConsistently() {
        val aliases = CameraAliases()
        assertEquals("0", aliases.alias("0"))
        val external = aliases.alias("usb/private-serial-12345")
        assertEquals(external, aliases.alias("usb/private-serial-12345"))
        assertFalse(external.contains("private"))
        assertNotEquals(external, aliases.alias("888888888"))
    }

    @Test fun separatesMetadataFromRealObservations() {
        val camera = JSONObject().put("cameraId", "2").put("features", JSONObject().put("jpeg", feature(true)))
        val inv = Inventory(34, null, null, 1, listOf(camera))
        val initial = JSONObject(inv.export(emptyList()))
        assertEquals(2, initial.getInt("schemaVersion"))
        assertEquals(0, initial.getJSONArray("observations").length())
        val doc = JSONObject(inv.export(listOf(Run("2", 133, 80, 340))))
        assertEquals(setOf("schemaVersion", "appVersion", "platform", "cameras", "scanError", "observations"), doc.keys().asSequence().toSet())
        val event = doc.getJSONArray("observations").getJSONObject(0)
        assertEquals("measured-on-device", event.getString("source"))
        assertTrue(event.getBoolean("jpegSaved"))
        assertEquals(340L, event.getLong("pressToSavedMs"))
        assertEquals("characteristics", doc.getJSONArray("cameras").getJSONObject(0)
            .getJSONObject("features").getJSONObject("jpeg").getString("source"))
    }

    @Test fun unavailableCameraIsRepresentable() {
        val inv = Inventory(31, null, null, null, emptyList(), "ENUMERATION_FAILED")
        val doc = JSONObject(inv.export(listOf(Run("0", error = "CAPTURE_FAILED"))))
        assertEquals(0, doc.getJSONArray("cameras").length())
        assertTrue(doc.getJSONObject("platform").isNull("model"))
        val event = doc.getJSONArray("observations").getJSONObject(0)
        assertFalse(event.getBoolean("jpegSaved"))
        assertTrue(event.isNull("pressToSavedMs"))
        assertFalse(event.getBoolean("previewObserved"))
    }

    @Test fun shutterRequiresLiveStreamAndRejectsConcurrentShots() {
        val gate = SessionGate()
        val token = gate.reset()
        assertFalse(gate.startCapture(token))
        gate.stream(token, true)
        assertTrue(gate.startCapture(token))
        assertFalse(gate.startCapture(token))
        gate.stream(token, false)
        gate.complete(token)
        assertFalse(gate.canCapture)
        gate.stream(token, true)
        assertTrue(gate.canCapture)
    }

    @Test fun oldSessionCannotReactivateShutter() {
        val gate = SessionGate()
        val old = gate.reset()
        gate.stream(old, true)
        assertTrue(gate.startCapture(old))
        val next = gate.reset()
        gate.stream(old, true)
        assertFalse(gate.canCapture)
        gate.stream(next, true)
        assertTrue(gate.startCapture(next))
        gate.complete(old)
        assertTrue(gate.busy)
        gate.complete(next)
        assertTrue(gate.canCapture)
    }

    @Test fun zoomRejectsPreviousLensAndStaleResults() {
        val samples = ZoomEvidence()
        val tele = LensSample("6", 2.994f, 7f)
        samples.reset(3f, 200L)
        assertFalse(samples.observe(tele, 199L))
        assertFalse(samples.observe(LensSample("5", 1f, 5.4f), 201L))
        assertNull(samples.recent(205L))
        assertTrue(samples.observe(tele, 220L))
        assertFalse(samples.observe(tele, 260L))
        assertEquals(tele, samples.recent(500L))
        assertNull(samples.recent(700L))
        samples.reset(1f, 710L)
        assertNull(samples.recent(710L))
    }

    @Test fun requireSingleMatchingStillFrameAndNeverSubstitutePreview() {
        val result = LensSample("2", 1f, 4f, 125, 9000000)
        val shot = StillWindow()
        shot.begin()
        shot.started(10)
        shot.completed(9, result)
        assertNull(shot.finish())
        shot.begin()
        shot.completed(10, result)
        shot.started(11)
        shot.completed(11, result)
        assertEquals(result, shot.finish())
        shot.begin()
        shot.started(12)
        shot.started(13)
        shot.completed(13, result)
        assertNull(shot.finish())
        assertTrue(Run("0", previewAtPress = result).json().isNull("stillResult"))
        assertEquals(125, Run("0", stillResult = result).json().getJSONObject("stillResult").getInt("iso"))
    }

    @Test fun interruptedSaveIsNotAssumedLost() {
        assertNull(captureError(null, true))
        assertEquals("CAPTURE_ABORTED_BY_LIFECYCLE", captureError("CAPTURE_3", true))
        assertEquals("CAPTURE_3", captureError("CAPTURE_3", false))
    }
}
