package dev.novacamera.probe

import android.content.Context
import android.graphics.ImageFormat as F
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraExtensionCharacteristics as E
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.os.PowerManager
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject

// Empty lists are real answers. Missing keys and OEM exceptions stay unknown.
internal inline fun <T> attempt(block: () -> T): T? = try { block() } catch (_: Exception) { null }
// CameraCharacteristics asserts when the HAL omits mandatory request/result key arrays.
private inline fun <T> metadata(block: () -> T): T? = try {
    attempt(block)
} catch (_: AssertionError) { null } catch (_: LinkageError) { null }

internal class KeyReads {
    val failures = linkedSetOf<String>()

    fun <T> read(name: String, getter: () -> T?): T? = try {
        getter()
    } catch (e: Throwable) {
        if (e !is Exception && e !is AssertionError && e !is LinkageError) throw e
        failures.add(name)
        null // Never export vendor error text.
    }
}

private class SafeCharacteristics(private val source: C, private val reads: KeyReads) {
    operator fun <T> get(key: C.Key<T>): T? = reads.read(key.name) { source[key] }
}

internal fun JSONObject.field(name: String, value: Any?) {
    put(name, when (value) {
        null -> JSONObject.NULL
        is Collection<*> -> JSONArray(value)
        else -> value
    })
}

internal fun formatName(format: Int) = when (format) {
    F.JPEG -> "JPEG"
    F.RAW_SENSOR -> "RAW_SENSOR"
    F.RAW10 -> "RAW10"
    F.RAW12 -> "RAW12"
    F.RAW_PRIVATE -> "RAW_PRIVATE"
    F.PRIVATE -> "PRIVATE"
    F.YUV_420_888 -> "YUV_420_888"
    F.YCBCR_P210 -> "YCBCR_P210"
    F.YCBCR_P010 -> "YCBCR_P010"
    F.HEIC -> "HEIC"
    F.JPEG_R -> "JPEG_R"
    F.HEIC_ULTRAHDR -> "HEIC_ULTRAHDR"
    F.DEPTH16 -> "DEPTH16"
    else -> "FORMAT_$format"
}

private fun streamReport(map: StreamConfigurationMap?): List<JSONObject>? {
    map ?: return null
    return attempt { map.outputFormats }?.sorted()?.map { fmt ->
        val sizes = attempt { map.getOutputSizes(fmt)?.toList() }
        val high = attempt { map.getHighResolutionOutputSizes(fmt)?.toList().orEmpty() }
        val max = (sizes.orEmpty() + high.orEmpty()).maxByOrNull { it.width.toLong() * it.height }
        JSONObject().apply {
            put("format", formatName(fmt))
            put("formatCode", fmt)
            field("sizes", sizes?.map(Size::toString))
            field("highResolutionSizes", high?.map(Size::toString))
            field("largest", max?.toString())
            if (max != null) {
                field("minFrameDurationNsAtLargest", attempt { map.getOutputMinFrameDuration(fmt, max) }?.takeIf { it > 0 })
                field("stallNsAtLargest", attempt { map.getOutputStallDuration(fmt, max) })
            }
        }
    }
}

private fun extensions(manager: CameraManager, id: String): List<JSONObject>? {
    val ext = attempt { manager.getCameraExtensionCharacteristics(id) } ?: return null
    return attempt { ext.supportedExtensions }?.sorted()?.map { mode ->
        JSONObject().apply {
            put("mode", when (mode) {
                E.EXTENSION_HDR -> "HDR"
                E.EXTENSION_BOKEH -> "BOKEH"
                E.EXTENSION_NIGHT -> "NIGHT"
                E.EXTENSION_FACE_RETOUCH -> "FACE_RETOUCH"
                E.EXTENSION_AUTOMATIC -> "AUTO"
                else -> "MODE_$mode"
            })
            val formats = mutableListOf(F.JPEG, F.YUV_420_888)
            if (Build.VERSION.SDK_INT >= 34) formats.add(F.JPEG_R)
            for (format in formats) {
                field(formatName(format), attempt { ext.getExtensionSupportedSizes(mode, format).map { it.toString() } })
            }
            if (Build.VERSION.SDK_INT >= 33) {
                field("requestKeyCount", attempt { ext.getAvailableCaptureRequestKeys(mode).size })
                field("resultKeyCount", attempt { ext.getAvailableCaptureResultKeys(mode).size })
            }
            if (Build.VERSION.SDK_INT >= 34) {
                field("postview", attempt { ext.isPostviewAvailable(mode) })
                field("progress", attempt { ext.isCaptureProcessProgressAvailable(mode) })
            }
        }
    }
}

internal class CameraProbe(private val context: Context, private val aliases: CameraAliases) {
    private val manager = context.getSystemService(CameraManager::class.java)!!
    private val api = Build.VERSION.SDK_INT

    fun scan(): Inventory {
        val thermal = attempt { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }
        val listed = attempt { manager.cameraIdList.toList() }
        val ids = linkedSetOf<String>()
        val cameras = mutableListOf<JSONObject>()
        val errors = when {
            listed == null -> "ENUMERATION_FAILED"
            listed.isEmpty() -> "NO_CAMERAS_LISTED"
            else -> null
        }
        for (id in listed.orEmpty()) {
            if (Thread.currentThread().isInterrupted) break
            val c = attempt { manager.getCameraCharacteristics(id) }
            val children = metadata { c?.physicalCameraIds?.sorted() }
            ids.addAll(children.orEmpty())
            cameras.add(readCamera(id, true, c, children))
        }
        for (id in ids - listed.orEmpty().toSet()) {
            if (Thread.currentThread().isInterrupted) break
            cameras.add(readCamera(id, false, attempt { manager.getCameraCharacteristics(id) }, null))
        }
        return Inventory(api, Build.MODEL.takeIf { it.matches(Regex("SM-S92[0-9][A-Z0-9/]{0,5}")) },
            Build.SOC_MODEL.takeIf { it.matches(Regex("[A-Za-z0-9 ._-]{1,40}")) && it != Build.UNKNOWN },
            thermal, cameras, errors)
    }

    private fun readCamera(id: String, listed: Boolean, source: C?, children: List<String>?): JSONObject {
        val record = JSONObject().put("cameraId", aliases.alias(id)).put("listed", listed)
        record.field("physicalIds", children?.map { aliases.alias(it) })
        if (source == null) return record.put("status", "UNVERIFIED")
        val reads = KeyReads()
        val c = SafeCharacteristics(source, reads)
        return metadata {
            val map = attempt { c[C.SCALER_STREAM_CONFIGURATION_MAP] }
            val formats = attempt { map?.outputFormats?.toSet() }
            val caps = attempt { c[C.REQUEST_AVAILABLE_CAPABILITIES]?.toSet() }
            val requests = reads.read("requestKeys") { source.availableCaptureRequestKeys }
            val results = reads.read("resultKeys") { source.availableCaptureResultKeys }
            val ext = if (listed) attempt { extensions(manager, id) } else null
            val modeNames = ext?.map { it.getString("mode") }
            record.apply {
                put("status", "READ")
                put("source", "characteristics")
                put("facing", when (c[C.LENS_FACING]) {
                    C.LENS_FACING_BACK -> "Back"
                    C.LENS_FACING_FRONT -> "Front"
                    C.LENS_FACING_EXTERNAL -> "External"
                    else -> "Unknown"
                })
                put("level", when (c[C.INFO_SUPPORTED_HARDWARE_LEVEL]) {
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "External"
                    else -> "Unknown"
                })
                field("capabilityCodes", caps?.sorted())
                field("sensorPixels", c[C.SENSOR_INFO_PIXEL_ARRAY_SIZE]?.toString())
                field("physicalSizeMm", c[C.SENSOR_INFO_PHYSICAL_SIZE]?.toString())
                field("activeArray", c[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.toShortString())
                field("sensorOrientation", c[C.SENSOR_ORIENTATION])
                field("focalLengthsMm", c[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.filter { it.isFinite() })
                field("apertures", c[C.LENS_INFO_AVAILABLE_APERTURES]?.filter { it.isFinite() })
                field("zoomRatio", c[C.CONTROL_ZOOM_RATIO_RANGE]?.let { listOf(it.lower, it.upper) })
                field("maxDigitalZoom", c[C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM]?.takeIf { it.isFinite() })
                field("cropType", c[C.SCALER_CROPPING_TYPE])
                field("iso", c[C.SENSOR_INFO_SENSITIVITY_RANGE]?.let { listOf(it.lower, it.upper) })
                field("exposureNs", c[C.SENSOR_INFO_EXPOSURE_TIME_RANGE]?.let { listOf(it.lower, it.upper) })
                field("aeCompensation", c[C.CONTROL_AE_COMPENSATION_RANGE]?.toString())
                field("aeStepEv", c[C.CONTROL_AE_COMPENSATION_STEP]?.toString())
                field("afModes", c[C.CONTROL_AF_AVAILABLE_MODES]?.toList())
                field("aeModes", c[C.CONTROL_AE_AVAILABLE_MODES]?.toList())
                field("oisModes", c[C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.toList())
                field("videoStabilizationModes", c[C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]?.toList())
                field("toneMapModes", c[C.TONEMAP_AVAILABLE_TONE_MAP_MODES]?.toList())
                field("maxCurvePoints", c[C.TONEMAP_MAX_CURVE_POINTS])
                field("denoiseModes", c[C.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.toList())
                field("edgeModes", c[C.EDGE_AVAILABLE_EDGE_MODES]?.toList())
                field("faceDetectModes", c[C.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES]?.toList())
                field("maxFaces", c[C.STATISTICS_INFO_MAX_FACE_COUNT])
                field("distortionModes", c[C.DISTORTION_CORRECTION_AVAILABLE_MODES]?.toList())
                field("minFocusDiopters", c[C.LENS_INFO_MINIMUM_FOCUS_DISTANCE]?.takeIf { it.isFinite() })
                field("multiResolutionMapPresent", c[C.SCALER_MULTI_RESOLUTION_STREAM_CONFIGURATION_MAP] != null)
                field("physicalSync", c[C.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE]?.toInt())
                field("timestampSource", c[C.SENSOR_INFO_TIMESTAMP_SOURCE])
                field("outputStreams", streamReport(map))
                field("maxResolutionStreams", attempt { streamReport(c[C.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION]) })
                field("maxPixelArray", c[C.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION]?.toString())
                field("extensions", ext)
                field("limits", JSONObject().apply {
                    field("maxRaw", c[C.REQUEST_MAX_NUM_OUTPUT_RAW])
                    field("maxProcessed", c[C.REQUEST_MAX_NUM_OUTPUT_PROC])
                    field("maxStalling", c[C.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING])
                    field("pipelineDepth", c[C.REQUEST_PIPELINE_MAX_DEPTH]?.toInt())
                    field("syncMaxLatency", c[C.SYNC_MAX_LATENCY])
                })
                field("calibration", JSONObject().apply {
                    field("colorTransform1", c[C.SENSOR_COLOR_TRANSFORM1] != null)
                    field("colorTransform2", c[C.SENSOR_COLOR_TRANSFORM2] != null)
                    field("forwardMatrix1", c[C.SENSOR_FORWARD_MATRIX1] != null)
                    field("forwardMatrix2", c[C.SENSOR_FORWARD_MATRIX2] != null)
                    field("calibrationTransform1", c[C.SENSOR_CALIBRATION_TRANSFORM1] != null)
                    field("calibrationTransform2", c[C.SENSOR_CALIBRATION_TRANSFORM2] != null)
                    field("illuminant1", c[C.SENSOR_REFERENCE_ILLUMINANT1])
                    field("illuminant2", c[C.SENSOR_REFERENCE_ILLUMINANT2]?.toInt())
                    field("whiteLevel", c[C.SENSOR_INFO_WHITE_LEVEL])
                    field("blackPatternPresent", c[C.SENSOR_BLACK_LEVEL_PATTERN] != null)
                    field("filterArray", c[C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT])
                    field("calibrationTransform1IsIdentity", reads.read("identityCheck") {
                        c[C.SENSOR_CALIBRATION_TRANSFORM1]?.let { transform ->
                            (0..8).all { i ->
                                val value = transform.getElement(i % 3, i / 3).toDouble()
                                kotlin.math.abs(value - (if (i % 4 == 0) 1.0 else 0.0)) <= 0.001
                            }
                        }
                    })
                    field("shadingMapModes", c[C.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES]?.toList())
                    field("shadingMapKey", results?.contains(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP))
                    field("noiseProfileKey", results?.contains(CaptureResult.SENSOR_NOISE_PROFILE))
                    field("dynamicBlackKey", results?.contains(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL))
                    field("dynamicWhiteKey", results?.contains(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL))
                })
                if (Build.VERSION.SDK_INT >= 33) {
                    field("streamUseCases", c[C.SCALER_AVAILABLE_STREAM_USE_CASES]?.toList())
                    field("dynamicRangeProfiles", attempt { c[C.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES]?.supportedProfiles?.sorted() })
                    field("recommendedTenBit", c[C.REQUEST_RECOMMENDED_TEN_BIT_DYNAMIC_RANGE_PROFILE])
                    field("flashMaxLevel", c[C.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL])
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    field("jpegColorSpaces", reads.read("jpegColorSpaces") {
                        c[C.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES]?.getSupportedColorSpaces(F.JPEG)?.map { it.name }?.sorted()
                    })
                    field("settingsOverrides", c[C.CONTROL_AVAILABLE_SETTINGS_OVERRIDES]?.toList())
                    field("autoframing", c[C.CONTROL_AUTOFRAMING_AVAILABLE])
                }
                if (Build.VERSION.SDK_INT >= 35) {
                    field("sessionQueryVersion", c[C.INFO_SESSION_CONFIGURATION_QUERY_VERSION])
                    if (listed && map != null) field("sessionQueries", attempt { querySessions(manager, id, map) })
                }
                if (Build.VERSION.SDK_INT >= 36) {
                    field("aePriorityModes", c[C.CONTROL_AE_AVAILABLE_PRIORITY_MODES]?.toList())
                    field("colorCorrectionModes", c[C.COLOR_CORRECTION_AVAILABLE_MODES]?.toList())
                    field("whiteBalanceKelvin", c[C.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE]?.toString())
                    field("zoomMethodKey", requests?.contains(CaptureRequest.CONTROL_ZOOM_METHOD))
                }
                put("features", JSONObject().apply {
                    put("raw", feature(rawSupport(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_RAW), formats?.contains(F.RAW_SENSOR))))
                    put("manualSensor", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)))
                    put("logical", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)))
                    put("activePhysicalKey", feature(results?.contains(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)))
                    put("ultraHighResolution", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)))
                    put("remosaic", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING)))
                    put("burst", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)))
                    put("zslKey", feature(requests?.contains(CaptureRequest.CONTROL_ENABLE_ZSL)))
                    put("privateReprocessing", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING)))
                    put("yuvReprocessing", feature(caps?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING)))
                    put("jpeg", feature(formats?.contains(F.JPEG)))
                    put("heic", feature(formats?.contains(F.HEIC)))
                    put("jpegR", feature(if (Build.VERSION.SDK_INT >= 34) formats?.contains(F.JPEG_R) else null))
                    put("heicUltraHdr", feature(if (Build.VERSION.SDK_INT >= 36) formats?.contains(F.HEIC_ULTRAHDR) else null))
                    put("nightExtension", feature(modeNames?.contains("NIGHT"), true, "extensions"))
                    put("hdrExtension", feature(modeNames?.contains("HDR"), true, "extensions"))
                    put("ois", feature(c[C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)))
                    put("videoStabilization", feature(c[C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)))
                    put("previewStabilization", feature(if (Build.VERSION.SDK_INT >= 33)
                        c[C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) else null))
                    put("lowLightBoost", feature(if (Build.VERSION.SDK_INT >= 35) c[C.CONTROL_AE_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY) else null))
                })
                field("failedKeys", reads.failures)
                if (reads.failures.isNotEmpty()) put("status", "PARTIAL")
            }
        } ?: record.put("status", "PARTIAL")
    }
}
