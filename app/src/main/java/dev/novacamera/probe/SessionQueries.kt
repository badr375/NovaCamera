package dev.novacamera.probe

import android.graphics.ImageFormat as F
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Size
import androidx.annotation.RequiresApi
import org.json.JSONObject

// API 35 can ask the HAL about concrete stream combinations without opening a second camera.
@RequiresApi(35)
internal fun querySessions(manager: CameraManager, id: String, map: StreamConfigurationMap): List<JSONObject>? {
    if (!manager.isCameraDeviceSetupSupported(id)) return null
    val setup = manager.getCameraDeviceSetup(id)
    fun pick(format: Int, maxWidth: Int, maxHeight: Int): Size? =
        attempt { map.getOutputSizes(format) }?.filter { it.width <= maxWidth && it.height <= maxHeight }
            ?.maxByOrNull { it.width.toLong() * it.height }
    val preview = pick(F.PRIVATE, 1920, 1080) ?: return null
    return listOf(listOf(F.JPEG), listOf(F.YUV_420_888, F.JPEG), listOf(F.RAW_SENSOR), listOf(F.JPEG_R))
        .map { formats ->
            val streamSizes = listOf(F.PRIVATE to preview) + formats.map { fmt ->
                fmt to if (fmt == F.YUV_420_888) pick(fmt, 1280, 720) else pick(fmt, Int.MAX_VALUE, Int.MAX_VALUE)
            }
            val supported = attempt {
                val outputs = streamSizes.map { (fmt, size) -> OutputConfiguration(fmt, requireNotNull(size)) }
                setup.isSessionConfigurationSupported(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs))
            }
            feature(supported, source = "session-query").apply {
                field("streams", streamSizes.map { (fmt, size) -> formatName(fmt) + "@" + (size ?: "unavailable") })
            }
        }
}
