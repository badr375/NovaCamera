package dev.novacamera.camera

import android.Manifest
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CameraActivityTest {
    private fun View.flatten(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).flatten() } else emptyList()

    @Test fun deniedPermissionShowsPromptAndDisablesShutter() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA)
        val controller = Robolectric.buildActivity(CameraActivity::class.java).setup()
        try {
            repeat(2) {
                val views = controller.get().window.decorView.flatten()
                assertTrue(views.filterIsInstance<TextView>().any { it.text == "Allow camera" && it.isShown })
                assertFalse(views.single { it.contentDescription == "Take photo" }.isEnabled)
                controller.pause().stop().restart().start().resume().visible()
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun launcherOpensCameraScreenWithPrivacyCopy() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA)
        val controller = Robolectric.buildActivity(CameraActivity::class.java).setup()
        try {
            val texts = controller.get().window.decorView.flatten().filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(texts.any { it.contains("Photos stay on your phone") })
        } finally { controller.pause().stop().destroy() }
    }
}
