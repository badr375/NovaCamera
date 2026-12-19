package dev.novacamera.probe

import android.graphics.ImageFormat as F
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Size
import androidx.annotation.RequiresApi
import org.json.JSONObject

internal fun sessionAnswer(listed: Boolean?, sized: Boolean, query: () -> Boolean?): Boolean? = when {
    listed == false -> false
    listed == null || !sized -> null
    else -> attempt(query)
}

@RequiresApi(35)
internal fun querySessions(manager: CameraManager, id: String, map: StreamConfigurationMap): List<JSONObject>? {
    val available = attempt { map.outputFormats.toSet() }
    val setup = attempt {
        if (manager.isCameraDeviceSetupSupported(id)) manager.getCameraDeviceSetup(id) else null
    }
    fun pick(format: Int, maxWidth: Int, maxHeight: Int): Size? =
        attempt { map.getOutputSizes(format) }?.filter { it.width <= maxWidth && it.height <= maxHeight }
            ?.maxByOrNull { it.width.toLong() * it.height }
    val preview = F.PRIVATE to pick(F.PRIVATE, 1920, 1080)
    fun largest(format: Int) = format to pick(format, Int.MAX_VALUE, Int.MAX_VALUE)
    val jpeg = largest(F.JPEG)
    return listOf(
        listOf(preview, jpeg),
        listOf(preview, F.YUV_420_888 to pick(F.YUV_420_888, 1280, 720), jpeg),
        listOf(preview, F.YUV_420_888 to pick(F.YUV_420_888, 640, 480), jpeg),
        listOf(preview, largest(F.RAW_SENSOR)),
        listOf(preview, largest(F.JPEG_R))
    ).map { streams ->
        val listed = available?.let { formats -> streams.all { it.first in formats } }
        val sizesKnown = streams.all { it.second != null }
        val supported = sessionAnswer(listed, sizesKnown) {
            if (setup == null) return@sessionAnswer null
            val out = streams.map { (fmt, size) -> OutputConfiguration(fmt, size ?: return@sessionAnswer null) }
            setup.isSessionConfigurationSupported(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, out))
        }
        feature(supported, source = if (listed == false) "stream-map" else "session-query").apply {
            field("streams", streams.map { (fmt, size) -> formatName(fmt) + "@" + (size ?: "unavailable") })
        }
    }
}
