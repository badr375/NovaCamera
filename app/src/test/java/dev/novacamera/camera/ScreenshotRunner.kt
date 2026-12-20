package dev.novacamera.camera

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Layout screenshot for design review (skipped unless NOVA_SHOT is set). Not a camera test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotRunner {
    private fun View.all(): List<View> = listOf(this) + if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).all() } else emptyList()

    @Test fun shot() {
        val out = System.getenv("NOVA_SHOT")
        assumeTrue(out != null)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        val c = Robolectric.buildActivity(CameraActivity::class.java).setup()
        val root = c.get().window.decorView
        // No camera in Robolectric: hide the error blocker, fake a few live states for review.
        root.all().filter { it is android.widget.LinearLayout && (it.background as? android.graphics.drawable.ColorDrawable)?.color == 0xF20C1012.toInt() }.forEach { it.visibility = View.GONE }
        c.get().onZoom(1f, 0.6f, 10f)
        val w = 1080; val h = 2400
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File(out!!).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        c.pause().stop().destroy()
    }
}
