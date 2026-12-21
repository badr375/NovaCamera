package dev.novacamera.camera

import android.graphics.RectF
import androidx.camera.extensions.ExtensionMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) // RectF needs the Android runtime
@Config(sdk = [35])
class DirectorTest {
    private fun SceneStats.Companion.fromGrid16(l: FloatArray, cb: FloatArray? = null, cr: FloatArray? = null) = fromGrid(l, 16, 12, cb, cr)
    private fun grid(f: (Int, Int) -> Float, cols: Int = 16, rows: Int = 12) = FloatArray(cols * rows) { f(it % cols, it / cols) }

    @Test fun ev100FollowsExposureEquation() {
        // Sunny-16: f/16, 1/100 s, ISO 100 -> EV ≈ 14.6
        assertEquals(14.64f, Director.ev100(10_000_000, 100, 16f)!!, 0.05f)
        // Same scene at f/1.8: the camera picks 1/8000 s; EV must not change.
        assertEquals(14.64f, Director.ev100(125_000, 100, 1.8f)!! + 0.0f, 0.4f)
        // Dim room: f/1.8, 1/30 s, ISO 1600 -> EV ≈ 2.6
        assertEquals(2.6f, Director.ev100(33_333_333, 1600, 1.8f)!!, 0.1f)
        assertNull(Director.ev100(null, 100, 1.8f))
    }

    @Test fun statsDetectRangeBacklightAndSky() {
        // Bright border (window), dark centre subject.
        val backlit = SceneStats.fromGrid16(grid({ c, r -> if (c in 4..11 && r in 3..8) 30f else 254f }))
        assertTrue(backlit.centreToBorder < 0.6f)
        assertTrue(backlit.clippedFraction > 0.3f)
        assertTrue(backlit.rangeStops > 2.5f)
        val sky = SceneStats.fromGrid16(grid({ _, r -> if (r < 4) 200f else 90f }),
            cb = FloatArray(192) { if (it / 16 < 4) 30f else 0f }, cr = FloatArray(192) { 0f })
        assertTrue(sky.topToBottom > 1.25f && sky.topBlueness > 0.04f)
    }

    @Test fun scenesAndHdrDecisions() {
        val flat = SceneStats.fromGrid16(grid({ _, _ -> 120f }))
        val night = Director.decide(DirectorInput(flat, 66_000_000, 3200))
        assertEquals(Scene.NIGHT, night.scene)
        assertEquals(Guidance.LOW_LIGHT, night.guidance)
        assertNull(Director.decide(DirectorInput(flat, 66_000_000, 3200, mode = "Night")).guidance)
        val backlit = SceneStats.fromGrid16(grid({ c, r -> if (c in 4..11 && r in 3..8) 30f else 254f }))
        val d = Director.decide(DirectorInput(backlit, 2_000_000, 50))
        assertEquals(Scene.BACKLIT, d.scene)
        assertTrue(d.hdrActive)
        assertTrue("strong HDR for backlight: ${d.hdrStrength}", d.hdrStrength > 0.8f)
        val calm = Director.decide(DirectorInput(flat, 10_000_000, 100))
        assertFalse(calm.hdrActive)
        assertEquals(Scene.STANDARD, calm.scene)
        val people = Director.decide(DirectorInput(flat, 10_000_000, 100, faces = listOf(RectF(0.4f, 0.3f, 0.6f, 0.5f))))
        assertEquals(Scene.PEOPLE, people.scene)
    }

    @Test fun guidanceIsPrioritisedAndSensible() {
        val flat = SceneStats.fromGrid16(grid({ _, _ -> 120f }))
        fun g(i: DirectorInput) = Director.decide(i).guidance
        assertEquals(Guidance.LEVEL, g(DirectorInput(flat, 10_000_000, 100, rollDegrees = 4f)))
        assertNull(g(DirectorInput(flat, 10_000_000, 100, rollDegrees = 0.5f)))   // already level
        assertNull(g(DirectorInput(flat, 10_000_000, 100, rollDegrees = 30f)))    // intentional tilt
        assertEquals(Guidance.HEADROOM, g(DirectorInput(flat, 10_000_000, 100, faces = listOf(RectF(0.4f, 0.0f, 0.6f, 0.2f)))))
        assertEquals(Guidance.TOO_CLOSE, g(DirectorInput(flat, 10_000_000, 100, rollDegrees = 4f, advice = listOf(Advice.TOO_CLOSE))))
        assertEquals(Guidance.MOVE_CLOSER, g(DirectorInput(flat, 10_000_000, 100, advice = listOf(Advice.DIGITAL_ZOOM))))
    }

    @Test fun faceMappingRotatesAndCrops() {
        val crop = RectF(0f, 0f, 4000f, 3000f)
        // Back camera (90°): a face at the sensor's left edge appears at the top of the upright view.
        val f = faceToView(RectF(0f, 1400f, 400f, 1600f), crop, 90, false, 3f / 4f)
        assertEquals(0f, f.top, 1e-3f)
        assertEquals(0.5f, f.centerX(), 0.01f)
        // 9:16 view shows only the centre of the 3:4 stream horizontally.
        val c = faceToView(RectF(1800f, 1400f, 2200f, 1600f), crop, 90, false, 9f / 16f)
        assertEquals(0.5f, c.centerX(), 0.01f)
        assertEquals(0.5f, c.centerY(), 0.01f)
        // Front camera is mirrored.
        val fr = faceToView(RectF(0f, 0f, 400f, 300f), crop, 270, true, 3f / 4f)
        assertTrue(fr.centerX() in 0f..1f && fr.centerY() in 0f..1f)
    }

    @Test fun dialZoomIsLogarithmicAndClamped() {
        assertEquals(2f, zoomForDial(1f, 100f, 100f, 0.6f, 10f), 1e-5f)
        assertEquals(0.6f, zoomForDial(1f, -1000f, 100f, 0.6f, 10f), 1e-5f)
        assertEquals(10f, zoomForDial(3f, 1000f, 100f, 0.6f, 10f), 1e-5f)
    }

    @Test fun modesAndSettingsCycle() {
        assertEquals(listOf(CameraMode.PHOTO, CameraMode.SOCIAL, CameraMode.VIDEO), availableCameraModes(emptySet(), false))
        assertEquals(CameraMode.entries.toList(), availableCameraModes(setOf(ExtensionMode.NIGHT, ExtensionMode.BOKEH), true))
        assertEquals(AspectRatio.NINE_SIXTEEN, AspectRatio.FOUR_THREE.next())
        assertEquals(TimerSetting.THREE, TimerSetting.OFF.next())
        assertEquals(HdrSetting.ON, HdrSetting.AUTO.next())
        val d = Debounce<Int>(3)
        assertNull(d.update(1)); assertNull(d.update(1)); assertEquals(1, d.update(1)); assertEquals(1, d.update(2))
    }

    @Test fun previewFaceUsesActualTransformExactlyOnce() {
        // A mirrored, horizontally cropped preview. Preserve the scene input.
        val m = android.graphics.Matrix().apply {
            setValues(floatArrayOf(-.2f, 0f, 700f, 0f, .2f, 0f, 0f, 0f, 1f))
        }
        val original = RectF(1000f, 600f, 1600f, 1200f)
        val f = previewFace(original, m, 600, 600)
        assertEquals(380f / 600, f.left, .001f)
        assertEquals(500f / 600, f.right, .001f)
        assertEquals(.2f, f.top, .001f)
        assertEquals(.4f, f.bottom, .001f)
        assertEquals(1000f, original.left, .001f)
    }

    @Test fun guideActuallyDrawsAndOnlyExpiresAfterTheLastRefresh() {
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val overlay = CompositionOverlay(controller.get())
        controller.get().setContentView(overlay)
        val clock = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val guide = Guide(Aim(.5f, .5f), 1.4f, 1.4f)
        try {
            overlay.layout(0, 0, 900, 1200)
            overlay.show(guide, "Zoome à 1.4×")
            overlay.draw(android.graphics.Canvas())
            assertEquals("dessiné", overlay.drawState)
            clock.idleFor(700, java.util.concurrent.TimeUnit.MILLISECONDS)
            overlay.show(guide, "Zoome à 1.4×")
            clock.idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("dessiné", overlay.drawState)
            clock.idleFor(899, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue(overlay.showing)
            clock.idleFor(1, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("expiré", overlay.drawState)
        } finally { controller.pause().stop().destroy() }
    }
}
