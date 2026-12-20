package dev.novacamera.camera

import org.junit.Assert.*
import org.junit.Test

class FramingTest {
    @Test fun cropRotationAndFrontMirror() {
        val grid = FloatArray(16 * 12) { 90f }
        for (y in 4..6) for (x in 5..7) grid[y * 16 + x] = 180f
        grid[0] = 245f // outside the viewport
        fun find(rot: Int, mirror: Boolean) =
            Framing.isolated(grid, 16, 12, .125f, 0f, .875f, 1f, rot, mirror)!!
        val back = find(90, false)
        assertEquals(1 - 5.5f / 12, back.x, .001f)
        assertEquals(4.5f / 12, back.y, .001f)
        val front = find(270, true)
        assertEquals(1 - 5.5f / 12, front.x, .001f)
        assertEquals(1 - back.y, front.y, .001f)
        assertEquals(Aim(.75f, .5f), Framing.project(.25f, .5f, 180, false))
        assertNull(Framing.project(-.1f, .5f, 0, false))
    }

    @Test fun noUniformClippedScatteredOrCompetingSubject() {
        val g = FloatArray(192) { 95f }
        fun detect() = Framing.isolated(g, 16, 12, 0f, 0f, 1f, 1f, 0, false)
        assertNull(detect())
        for (y in 4..6) for (x in 3..5) g[y * 16 + x] = 255f
        assertNull(detect())
        for (y in 4..6) for (x in listOf(3, 4, 5, 10, 11, 12)) g[y * 16 + x] = 182f
        assertNull(detect())
        g.fill(95f)
        for (y in 4..6) for (x in listOf(5, 6, 8, 9)) g[y * 16 + x] = 170f
        assertNull(detect()) // two nearby regions, 80% bounding box fill
        assertNull(Framing.isolated(g, 16, 12, 0f, 0f, 0f, 1f, 0, true))
    }

    @Test fun stableFrameHasExactZoomAndPreviewBounds() {
        val lock = FrameLock()
        fun update(x: Float, time: Long) = lock.update(Aim(x, .5f), 1f, 3f, time)
        assertNull(update(.5f, 0))
        assertNull(update(.52f, 250))
        val g = update(.49f, 500)!!
        assertEquals(1.6f, g.zoom, .001f)
        assertArrayEquals(floatArrayOf(56.25f, 75f, 243.75f, 325f), g.bounds(300, 400), .01f)
        assertEquals(g, update(.51f, 750))
        assertNull(update(.7f, 1000))
        assertNull(update(.7f, 1250))
        for ((w, h) in listOf(300 to 400, 225 to 400, 320 to 400, 400 to 400)) {
            val (l, t, r, b) = update(.7f, 1500)!!.bounds(w, h)
            assertTrue(l > 0 && r < w && t > 0 && b < h)
            assertEquals(w.toFloat() / h, (r - l) / (b - t), .001f)
        }
    }

    @Test fun lossTimeoutAndUnsupportedZoomSuppressGuide() {
        val lock = FrameLock()
        val p = Aim(.5f, .5f)
        repeat(4) { assertNull(lock.update(p, 1f, 1.3f, it * 250L)) }
        repeat(4) { assertNull(lock.update(Aim(.95f, .5f), 1f, 3f, it * 250L)) }
        repeat(3) { lock.update(p, 1f, 3f, it * 250L) }
        assertNull(lock.update(p, 1f, 3f, 1500))
        assertNull(lock.update(null, 1f, 3f, 1750))
        assertNull(lock.update(p, 1f, 3f, 2000))
    }
}
