package dev.novacamera.camera

import android.view.Surface
import androidx.camera.extensions.ExtensionMode
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class PolicyTest {
    @Test fun zslOnlyOfferedWhenSupported() {
        assertEquals(listOf(CaptureMode.FAST, CaptureMode.QUALITY), availableModes(false))
        assertEquals(listOf(CaptureMode.FAST, CaptureMode.QUALITY, CaptureMode.INSTANT), availableModes(true))
        val (mode, notice) = resolveMode(CaptureMode.INSTANT, availableModes(false))
        assertEquals(CaptureMode.FAST, mode)
        assertNotNull(notice)
        assertNull(resolveMode(CaptureMode.QUALITY, availableModes(false)).second)
    }

    @Test fun vendorModesOnlyWhenExtensionAvailable() {
        val modes = availableModes(false, setOf(ExtensionMode.NIGHT, ExtensionMode.BOKEH, ExtensionMode.FACE_RETOUCH))
        assertEquals(listOf(CaptureMode.FAST, CaptureMode.QUALITY, CaptureMode.NIGHT, CaptureMode.PORTRAIT), modes)
        assertEquals(CaptureMode.entries.toList(),
            availableModes(true, setOf(ExtensionMode.AUTO, ExtensionMode.HDR, ExtensionMode.NIGHT, ExtensionMode.BOKEH), raw = true))
        assertFalse(CaptureMode.RAW in availableModes(true, emptySet(), raw = false))
        assertEquals(1, CaptureMode.RAW.maxInFlight)
        assertTrue(CaptureMode.NIGHT.isVendor)
        assertEquals(1, CaptureMode.NIGHT.maxInFlight)
        assertEquals(2, CaptureMode.FAST.maxInFlight)
        assertFalse(CaptureMode.INSTANT.isVendor)
        assertEquals(CaptureMode.FAST, resolveMode(CaptureMode.NIGHT, availableModes(false)).first)
    }

    @Test fun instantPrefersCameraXThenHalHint() {
        assertEquals(InstantStrategy.CAMERAX_ZSL, instantStrategy(cameraXZsl = true, halZslKey = true))
        assertEquals(InstantStrategy.HAL_ZSL_HINT, instantStrategy(cameraXZsl = false, halZslKey = true))
        assertEquals(InstantStrategy.NONE, instantStrategy(cameraXZsl = false, halZslKey = false))
    }

    @Test fun modeCyclesThroughAvailableOnly() {
        val modes = availableModes(false)
        assertEquals(CaptureMode.QUALITY, nextMode(CaptureMode.FAST, modes))
        assertEquals(CaptureMode.FAST, nextMode(CaptureMode.QUALITY, modes))
        assertEquals(CaptureMode.FAST, nextMode(CaptureMode.INSTANT, modes))
        assertEquals(CaptureMode.FAST, CaptureMode.parse("bogus"))
        assertEquals(FlashSetting.AUTO, FlashSetting.OFF.next())
        assertEquals(FlashSetting.OFF, FlashSetting.ON.next())
    }

    @Test fun zoomPresetsRespectRange() {
        assertEquals(listOf(0.6f, 1f, 2f, 3f, 10f), zoomPresets(0.6f, 30f))
        assertEquals(listOf(1f, 2f, 3f), zoomPresets(1f, 8f))
        assertEquals(listOf(1f), zoomPresets(1f, 1f))
        assertEquals(listOf(1f), zoomPresets(Float.NaN, 4f))
        assertEquals(listOf(0.5f, 1f, 2f), zoomPresets(0.5f, 2f))
    }

    @Test fun zoomLabelsAndActivePreset() {
        assertEquals("1×", zoomLabel(1f))
        assertEquals("0.6×", zoomLabel(0.6f))
        assertEquals("2.4×", zoomLabel(2.37f))
        assertEquals("3×", zoomLabel(2.98f))
        val presets = listOf(0.6f, 1f, 3f)
        assertEquals(3f, activePreset(3.05f, presets))
        assertNull(activePreset(1.6f, presets))
        assertNull(activePreset(1f, emptyList()))
    }

    @Test fun exposureLabelsAndDrag() {
        assertEquals("0 EV", evLabel(0, 1, 6))
        assertEquals("+0.7 EV", evLabel(4, 1, 6))
        assertEquals("-2.0 EV", evLabel(-12, 1, 6))
        assertEquals("0 EV", evLabel(3, 1, 0))
        assertEquals(2, evIndexForDrag(0, 30f, 14f, -12..12))
        assertEquals(12, evIndexForDrag(10, 1000f, 14f, -12..12))
        assertEquals(-12, evIndexForDrag(0, -1000f, 14f, -12..12))
        assertEquals(5, evIndexForDrag(5, 100f, 0f, -12..12))
    }

    @Test fun iconsStayUpright() {
        assertEquals(0f, iconRotation(Surface.ROTATION_0))
        assertEquals(90f, iconRotation(Surface.ROTATION_90))
        assertEquals(-90f, iconRotation(Surface.ROTATION_270))
        assertEquals(180f, iconRotation(Surface.ROTATION_180))
        assertEquals(-90f, shortestRotation(0f, 270f))
        assertEquals(360f, shortestRotation(270f, 0f))
        assertEquals(180f, shortestRotation(90f, 180f))
    }

    @Test fun photoNamesAreSortableAndPrivate() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("NOVA_20261219_153012_007", photoName(1797694212007L, utc))
        assertTrue(photoName(0L, utc) < photoName(1000L, utc))
    }

    @Test fun shutterSoundPolicy() {
        assertTrue(shouldPlayShutterSound(mandatory = true, ringerNormal = false))
        assertTrue(shouldPlayShutterSound(mandatory = false, ringerNormal = true))
        assertFalse(shouldPlayShutterSound(mandatory = false, ringerNormal = false))
    }

    @Test fun latencyPercentiles() {
        val stats = LatencyStats(capacity = 5)
        assertNull(stats.summary("Fast"))
        listOf(100L, 300L, 200L, 500L, 400L, 900L).forEach { stats.add("Fast", it) }
        stats.add("Fast", -1)
        val s = stats.summary("Fast")!!
        assertEquals(5, s.count) // oldest (100) evicted
        assertEquals(400L, s.median)
        assertEquals(900L, s.p95)
        assertEquals(200L, s.min)
        assertEquals(listOf("Fast"), stats.keys())
        assertEquals(1L, LatencyStats.percentile(listOf(1L), 99.0))
    }
}
