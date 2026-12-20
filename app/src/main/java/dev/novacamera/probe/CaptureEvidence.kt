package dev.novacamera.probe

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import kotlin.math.abs

// A new instance belongs to each binding. Never reuse samples across a rebind.
internal class ZoomEvidence {
    private var since = 0L
    private var desired = 1f
    private var last: LensSample? = null
    private var time = 0L

    fun reset(ratio: Float, now: Long) {
        desired = ratio
        since = now
        last = null
    }

    fun observe(sample: LensSample, now: Long): Boolean {
        val zoom = sample.zoom ?: return false
        if (now < since || now < time || abs(zoom - desired) > 0.015f) return false
        val changed = last?.physicalId != sample.physicalId || last?.focalMm != sample.focalMm || last == null
        last = sample
        time = now
        return changed
    }

    fun recent(now: Long) = last?.takeIf { now - time in 0..400 }
}

// Camera2 and the main executor have different dispatch queues. Correlate a single
// outstanding shot with its own STILL_CAPTURE frame. An ambiguous burst stays unknown.
internal class StillWindow {
    private var open = false
    private var frame: Long? = null
    private var ambiguous = false
    private var result: LensSample? = null

    @Synchronized fun begin() {
        open = true
        frame = null
        ambiguous = false
        result = null
    }

    @Synchronized fun started(number: Long) {
        if (!open) return
        if (frame != null && frame != number) ambiguous = true
        frame = number
    }

    @Synchronized fun completed(number: Long, sample: LensSample) {
        if (open && frame == number) result = sample
    }

    @Synchronized fun finish(): LensSample? {
        open = false
        return if (ambiguous) null else result
    }
}

internal class CaptureEvidence(
    private val aliases: CameraAliases,
    /** Optional: HAL face rectangles (sensor active-array coordinates) and the crop region. */
    private val faces: ((List<android.graphics.Rect>, android.graphics.Rect?) -> Unit)? = null,
    private val preview: (LensSample, Long) -> Unit
) : CameraCaptureSession.CaptureCallback() {
    val still = StillWindow()
    private var nextPreview = 0L

    override fun onCaptureStarted(
        session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long
    ) {
        if (attempt { request[CaptureRequest.CONTROL_CAPTURE_INTENT] } == CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
            still.started(frameNumber)
    }

    override fun onCaptureCompleted(
        session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
    ) {
        val now = SystemClock.elapsedRealtime()
        val intent = attempt { request[CaptureRequest.CONTROL_CAPTURE_INTENT] }
        val isStill = intent == CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
        if (!isStill) {
            if (intent != CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW || now < nextPreview) return
            nextPreview = now + 120
        }
        val sample = LensSample(
            attempt { result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID]?.let(aliases::alias) },
            attempt { result[CaptureResult.CONTROL_ZOOM_RATIO]?.takeIf { it.isFinite() } },
            attempt { result[CaptureResult.LENS_FOCAL_LENGTH]?.takeIf { it.isFinite() } },
            attempt { result[CaptureResult.SENSOR_SENSITIVITY] },
            attempt { result[CaptureResult.SENSOR_EXPOSURE_TIME] },
            attempt { result[CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION] },
            attempt { result[CaptureResult.CONTROL_AF_STATE] },
            attempt { result[CaptureResult.LENS_FOCUS_DISTANCE]?.takeIf { it.isFinite() } },
            attempt { result[CaptureResult.SENSOR_TIMESTAMP] }
        )
        if (isStill) still.completed(result.frameNumber, sample) else {
            preview(sample, now)
            if (faces != null) {
                val list = attempt { result[CaptureResult.STATISTICS_FACES]?.filter { it.score >= 30 }?.map { it.bounds } }
                if (list != null) faces.invoke(list, attempt { result[CaptureResult.SCALER_CROP_REGION] })
            }
        }
    }
}

internal fun captureError(code: String?, interrupted: Boolean): String? =
    if (code != null && interrupted) "CAPTURE_ABORTED_BY_LIFECYCLE" else code
