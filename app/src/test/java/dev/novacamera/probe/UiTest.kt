package dev.novacamera.probe

import android.Manifest
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics as C
import org.robolectric.shadows.ShadowCameraCharacteristics
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONObject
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
class UiTest {
    private fun View.flatten(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).flatten() } else emptyList()

    @Test fun deniedPermissionLeavesShutterDisabledAcrossResume() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            repeat(2) {
                val views = controller.get().window.decorView.flatten()
                assertTrue(views.filterIsInstance<TextView>().any { it.text == "Allow camera" && it.isShown })
                assertFalse(views.single { it.contentDescription == "Take photo" }.isEnabled)
                controller.pause().stop().restart().start().resume().visible()
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun simulatedCameraExportsPublicMetadataAndLeavesRawUnverified() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(CameraManager::class.java)!!
        val camera = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(camera).set(C.LENS_FACING, C.LENS_FACING_BACK)
        shadowOf(camera).set(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, floatArrayOf(4.5f))
        shadowOf(camera).set(C.REQUEST_AVAILABLE_CAPABILITIES, intArrayOf(C.REQUEST_AVAILABLE_CAPABILITIES_RAW))
        shadowOf(manager).addCamera("external-unique-serial", camera)
        val doc = CameraProbe(app, CameraAliases()).scan().export(emptyList())
        assertFalse(doc.contains("external-unique-serial"))
        val data = JSONObject(doc).getJSONArray("cameras").getJSONObject(0)
        assertEquals("Back", data.getString("facing"))
        assertEquals(4.5, data.getJSONArray("focalLengthsMm").getDouble(0), 0.01)
        assertEquals("UNVERIFIED", data.getJSONObject("features").getJSONObject("raw").getString("status"))
    }

    @Test fun partialRecordShowsReviewAndOnlySharesOnTap() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val inv = Inventory(35, null, null, null,
            listOf(JSONObject().put("cameraId", "0").put("status", "UNVERIFIED")))
        var shareClicks = 0
        val json = inv.export(emptyList())
        val screen = ctx.reportPage(inv, emptyList(), json, {}, {}, { shareClicks++ }, {})
        val labels = screen.flatten().filterIsInstance<TextView>()
        assertTrue(labels.any { it.text.contains("unavailable") })
        assertFalse(labels.any { it.text.toString() == json })
        labels.single { it.text == "Review JSON" }.performClick()
        assertTrue(labels.any { it.text.toString() == json && it.visibility == View.VISIBLE })
        assertEquals(0, shareClicks)
        labels.single { it.text == "Share JSON" }.performClick()
        assertEquals(1, shareClicks)
    }

    @Test fun rotatingReusesThePreviewAndShutter() {
        val screen = CameraScreen(RuntimeEnvironment.getApplication())
        listOf(true, false, true, false).forEach { landscape ->
            screen.arrange(landscape)
            val tree = screen.root.flatten()
            assertEquals(1, tree.count { it === screen.preview })
            assertEquals(1, tree.count { it === screen.shutter })
            assertEquals(1, tree.count { it === screen.cameras })
        }
    }
}
