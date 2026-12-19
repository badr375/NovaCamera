package dev.novacamera.probe

import org.json.JSONArray
import org.json.JSONObject

internal enum class Availability { NATIVE, RESEARCH, UNSUPPORTED, UNVERIFIED }

internal fun classify(advertised: Boolean?, researchAlternative: Boolean = false) = when {
    advertised == null -> Availability.UNVERIFIED
    advertised -> Availability.NATIVE
    researchAlternative -> Availability.RESEARCH
    else -> Availability.UNSUPPORTED
}

internal fun rawSupport(capability: Boolean?, format: Boolean?): Boolean? =
    if (capability == format) capability else null

internal fun feature(advertised: Boolean?, research: Boolean = false, source: String = "characteristics") =
    JSONObject().put("source", source).put("status", classify(advertised, research).name)
        .put("value", advertised ?: JSONObject.NULL)

internal class CameraAliases {
    private val ids = mutableMapOf<String, String>()
    @Synchronized fun alias(id: String): String = ids.getOrPut(id) {
        if (id.matches(Regex("[0-9]{1,4}"))) id else "cam-${ids.size + 1}"
    }
}

data class LensSample(val physicalId: String?, val zoom: Float?, val focalMm: Float?,
    val iso: Int? = null, val exposureNs: Long? = null, val aeIndex: Int? = null,
    /** CaptureResult.CONTROL_AF_STATE, LENS_FOCUS_DISTANCE (diopters), SENSOR_TIMESTAMP (ns). */
    val afState: Int? = null, val focusDiopters: Float? = null, val sensorTimestampNs: Long? = null
) {
    fun json() = JSONObject().apply {
        put("activePhysicalId", physicalId ?: JSONObject.NULL)
        put("zoomRatio", zoom ?: JSONObject.NULL)
        put("focalLengthMm", focalMm ?: JSONObject.NULL)
        field("iso", iso)
        field("exposureNs", exposureNs)
        field("aeIndex", aeIndex)
        if (afState != null) put("afState", afState)
        if (focusDiopters != null) put("focusDiopters", focusDiopters.toDouble())
    }
}

internal data class Run(
    val camera: String,
    val previewMs: Long? = null,
    val captureStartedMs: Long? = null,
    val savedMs: Long? = null,
    val error: String? = null,
    val previewAtPress: LensSample? = null,
    val stillResult: LensSample? = null,
    val zoomSample: LensSample? = null,
    val context: RunContext? = null,
    val interrupted: Boolean = false
) {
    fun json() = JSONObject().apply {
        put("cameraId", camera)
        put("source", "measured-on-device")
        put("bindToStreamMs", previewMs ?: JSONObject.NULL)
        put("pressToCaptureStartedMs", captureStartedMs ?: JSONObject.NULL)
        put("pressToSavedMs", savedMs ?: JSONObject.NULL)
        put("previewObserved", previewMs != null)
        put("previewAtPress", previewAtPress?.json() ?: JSONObject.NULL)
        field("stillResult", stillResult?.json())
        field("previewOnZoom", zoomSample?.json())
        field("context", context?.json())
        put("lifecycleInterrupted", interrupted)
        put("jpegSaved", savedMs != null)
        put("errorCode", error ?: JSONObject.NULL)
    }
}

internal data class RunContext(
    val mode: String, val resolution: String?, val thermal: Int?, val scanning: Boolean,
    val requestedZoom: Float?, val viewfinder: String
) {
    fun json() = JSONObject().apply {
        field("captureMode", mode)
        field("configuredSize", resolution)
        field("thermalStatus", thermal)
        field("scanConcurrent", scanning)
        field("requestedZoom", requestedZoom)
        field("previewImplementation", viewfinder)
    }
}

internal data class Inventory(
    val api: Int, val model: String?, val soc: String?, val thermal: Int?,
    val cameras: List<JSONObject>, val scanError: String? = null
) {
    fun export(tests: List<Run>): String = JSONObject().apply {
        put("schemaVersion", 2)
        put("appVersion", BuildConfig.VERSION_NAME)
        put("platform", JSONObject().apply {
            put("api", api)
            put("model", model ?: JSONObject.NULL)
            put("soc", soc ?: JSONObject.NULL)
            put("thermalStatusAtScan", thermal ?: JSONObject.NULL)
        })
        put("cameras", JSONArray(cameras))
        put("scanError", scanError ?: JSONObject.NULL)
        put("observations", JSONArray(tests.map { it.json() }))
    }.toString(2)
}

// Callbacks from an older binding must never unlock a new session's shutter.
internal class SessionGate {
    private var generation = 0L
    private var streaming = false
    private var saving = false
    val canCapture get() = streaming && !saving
    val busy get() = saving
    fun reset(): Long {
        streaming = false
        saving = false
        return ++generation
    }
    fun current(token: Long) = token == generation
    fun stream(token: Long, on: Boolean) { if (current(token)) streaming = on }
    fun startCapture(token: Long): Boolean {
        if (!current(token) || !canCapture) return false
        saving = true
        return true
    }
    fun complete(token: Long) { if (current(token)) saving = false }
}
