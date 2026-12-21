package dev.novacamera.camera

import android.graphics.Bitmap
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class PreviewGridTest {
    @Test fun fallbackOnlyWhenAnalysisDroppedAndIdle() {
        for (mode in CameraMode.entries) {
            assertEquals(mode in listOf(CameraMode.PHOTO, CameraMode.SOCIAL),
                usePreviewGrid(mode, false, true, true, false))
            assertFalse(usePreviewGrid(mode, true, true, true, false))
            assertFalse(usePreviewGrid(mode, false, true, true, true))
            assertFalse(usePreviewGrid(mode, false, false, true, false))
            assertFalse(usePreviewGrid(mode, false, true, false, false))
        }
        assertFalse(usePreviewGrid(null, null, true, true, false))
    }

    private fun objectPixels(left: Int, width: Int = PreviewGrid.width, height: Int = PreviewGrid.height) =
        IntArray(width * height) { i ->
            val x = i % width * 12 / width
            val y = i / width * 16 / height
            if (x in left until left + 3 && y in 5..10) 0xffe42218.toInt() else 0xffeeeeee.toInt()
        }

    @Test fun displayedCoordinatesAreNotMirroredAgain() {
        val left = PreviewGrid.analyse(objectPixels(1))!!.subject!!
        val right = PreviewGrid.analyse(objectPixels(8))!!.subject!!
        assertEquals(2.5f / 12, left.p.x, .001f)
        assertEquals(1 - left.p.x, right.p.x, .001f)
        assertEquals(.5f, right.p.y, .001f)
    }

    @Test fun fourByFivePreviewProvidesStableGuideWithoutAnalysisStream() {
        val image = Bitmap.createBitmap(objectPixels(5, 480, 600), 480, 600, Bitmap.Config.ARGB_8888)
        val pixels = PreviewGrid.reduce(image)!!
        image.recycle()
        val lock = FrameLock()
        repeat(3) { i ->
            val s = PreviewGrid.analyse(pixels)!!.subject!!
            val move = actionFor(s, false, 1f, 10f, false)!!
            assertEquals(Move.ZOOM, move)
            val guide = lock.update(s.p, 1f, 10f, i * 400L, move, s.factor())
            assertEquals(i == 2, guide != null)
        }
    }

    @Test fun noFalseAdviceForMissingFlatOrCompetingTargets() {
        assertNull(PreviewGrid.analyse(IntArray(48*64)))
        assertNull(PreviewGrid.analyse(IntArray(48*64) { 0xffdddddd.toInt() })!!.subject)
        val pair = objectPixels(1)
        val right = objectPixels(8)
        for (i in pair.indices) if (i % 48 >= 24) pair[i] = right[i]
        assertNull(PreviewGrid.analyse(pair)!!.subject)
    }
}
