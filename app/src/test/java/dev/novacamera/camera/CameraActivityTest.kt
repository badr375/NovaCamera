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

    @Test fun gridAbsenceIsIndependentOfMenuDelay() {
        assertEquals("session indisponible", gridStatus(null, true, 0, 2000))
        assertEquals("grille non demandée", gridStatus(false, false, 0, 2000))
        assertTrue(gridStatus(false, true, 0, 20).contains("repli"))
        assertEquals(gridStatus(false, true, 0, 20), gridStatus(false, true, 0, 2000))
        assertTrue(gridStatus(true, true, 0, 2000).contains("aucun résultat"))
        assertTrue(gridStatus(true, true, 5, 950).contains("active"))
        assertTrue(gridStatus(true, true, 5, 951).contains("dernier résultat"))
    }

    @Test fun settingsPreserveThePreMenuDecisionWhenLabOpensLater() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA)
        val controller = Robolectric.buildActivity(CameraActivity::class.java).setup()
        try {
            val activity = controller.get()
            val button = activity.window.decorView.flatten().first { it.contentDescription == "Settings" }
            val clock = shadowOf(android.os.Looper.getMainLooper())
            activity.onAnalysis(Observation(reason = "aucun sujet"))
            button.performClick()
            clock.idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
            fun dialog() = shadowOf(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
            val menu = dialog()
            menu.clickOnItem(menu.items.indexOfFirst { it.startsWith("Camera lab") })
            clock.idle()
            val text = dialog().message.toString()
            val before = text.substringBefore("Director · ouverture Lab")
            assertTrue(before.contains("aucun sujet"))
            assertFalse(before.contains("expirée"))
            assertTrue(text.substringAfter("Director · ouverture Lab").contains("décision expirée (aucun sujet)"))
        } finally { controller.pause().stop().destroy() }
    }
}
