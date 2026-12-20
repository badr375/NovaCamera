package dev.novacamera.camera

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.provider.MediaStore
import android.util.Rational
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.novacamera.probe.CameraAliases
import dev.novacamera.probe.CaptureEvidence
import dev.novacamera.probe.LensSample
import java.util.concurrent.TimeUnit

/**
 * Owns the CameraX session for the main camera screen.
 *
 * Design rules:
 * - Every bind gets a new generation number; callbacks from an older bind are ignored.
 * - The session is bound to the Activity lifecycle, so CameraX closes the camera on stop and
 *   reopens it on start without a rebind (faster resume than the M0 probe's unbind/rebind).
 * - Preview and still share a 4:3 aspect and the PreviewView's viewport, so the saved frame
 *   matches what the user framed.
 * - Unsupported requested features (ZSL, Ultra HDR) fall back to a safe JPEG configuration and
 *   say so, instead of failing to open.
 */
@OptIn(markerClass = [ExperimentalCamera2Interop::class, ExperimentalZeroShutterLag::class])
class CameraEngine(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val viewFinder: PreviewView,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onStatus(status: Status)
        fun onZoom(ratio: Float, min: Float, max: Float)
        fun onLens(sample: LensSample)
    }

    sealed interface Status {
        data object Opening : Status
        data class Ready(val info: SessionInfo) : Status
        data class Waiting(val code: Int) : Status
        data class Failed(val message: String, val code: String) : Status
    }

    data class Config(
        val front: Boolean = false,
        val mode: CaptureMode = CaptureMode.FAST,
        val ultraHdr: Boolean = false,
        val flash: FlashSetting = FlashSetting.OFF
    )

    data class SessionInfo(
        val config: Config,
        val cameraId: String,
        val modes: List<CaptureMode>,
        val ultraHdrSupported: Boolean,
        val hasFlash: Boolean,
        val evRange: IntRange,
        val evStep: Rational,
        val canFlip: Boolean,
        val notice: String?,
        val instant: InstantStrategy = InstantStrategy.NONE
    )

    data class CaptureOutcome(
        val uri: Uri?,
        val error: String?,
        val mode: CaptureMode,
        val ultraHdr: Boolean,
        val pressToStartedMs: Long?,
        val pressToSavedMs: Long?,
        val zoom: Float?,
        val thermal: Int?,
        val still: LensSample?,
        val record: CaptureRecord
    )

    private val main = ContextCompat.getMainExecutor(context)
    private val aliases = CameraAliases()
    private var generation = 0L
    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var extensionsChecked = false
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var evidence: CaptureEvidence? = null
    private var info: SessionInfo? = null
    private var lenses: Map<String, LensModel> = emptyMap()
    private var reference: LensModel? = null
    private var realtimeTimestamps = false
    private var streaming = false
    private var open = false
    private var announced = false
    var inFlight = 0
        private set

    val current: SessionInfo? get() = info

    fun open(config: Config) {
        val gen = ++generation
        info = null
        announced = false
        callbacks.onStatus(Status.Opening)
        val future = try {
            ProcessCameraProvider.getInstance(context)
        } catch (e: Exception) {
            callbacks.onStatus(Status.Failed("Couldn't initialise the camera.", "PROVIDER_${e.javaClass.simpleName}"))
            return
        }
        future.addListener({
            if (gen != generation) return@addListener
            val p = try {
                future.get()
            } catch (e: Exception) {
                callbacks.onStatus(Status.Failed("Camera unavailable. Close other camera apps and retry.", "PROVIDER_FAILED"))
                return@addListener
            }
            provider = p
            withExtensions(p, gen) { bind(p, config, gen) }
        }, main)
    }

    /** Loads the vendor extensions manager once; a failure just means no vendor modes. */
    private fun withExtensions(p: ProcessCameraProvider, gen: Long, then: () -> Unit) {
        if (extensionsChecked) return then()
        val future = try {
            ExtensionsManager.getInstanceAsync(context, p)
        } catch (e: Exception) {
            extensionsChecked = true
            return then()
        }
        future.addListener({
            extensionsChecked = true
            extensions = runCatching { future.get() }.getOrNull()
            if (gen == generation) then()
        }, main)
    }

    private fun vendorModes(base: CameraSelector): Set<Int> {
        val manager = extensions ?: return emptySet()
        return CaptureMode.entries.mapNotNull { it.vendorExtension }
            .filter { runCatching { manager.isExtensionAvailable(base, it) }.getOrDefault(false) }
            .toSet()
    }

    private fun bind(p: ProcessCameraProvider, requested: Config, gen: Long) {
        val hasBack = runCatching { p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
        val hasFront = runCatching { p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
        if (!hasBack && !hasFront) {
            callbacks.onStatus(Status.Failed("No camera is available right now.", "NO_CAMERA"))
            return
        }
        val front = if (requested.front) hasFront else !hasBack
        val base = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val baseInfo = runCatching { p.getCameraInfo(base) }.getOrNull()
        val instant = instantStrategy(baseInfo?.isZslSupported == true, baseInfo?.let { halZslKey(it) } == true)
        val modes = availableModes(instant != InstantStrategy.NONE, vendorModes(base), baseInfo?.let { rawJpegSupported(it) } == true)
        val (mode, modeNotice) = resolveMode(requested.mode, modes)
        val selector = mode.vendorExtension?.let { ext ->
            runCatching { extensions?.getExtensionEnabledCameraSelector(base, ext) }.getOrNull()
        } ?: base
        val cameraInfo = if (selector === base) baseInfo else runCatching { p.getCameraInfo(selector) }.getOrNull()
        val hdrSupported = cameraInfo?.let { ultraHdrSupported(it) } == true
        val hdr = requested.ultraHdr && hdrSupported && mode != CaptureMode.RAW
        val hdrNotice = if (requested.ultraHdr && !hdrSupported) "Ultra HDR isn't available on this camera" else null
        val config = requested.copy(front = front, mode = mode, ultraHdr = hdr)
        val notice = listOfNotNull(modeNotice, hdrNotice).joinToString(". ").ifEmpty { null }

        val attempts = listOf(config to selector, config.copy(mode = CaptureMode.FAST, ultraHdr = false) to base).distinct()
        for ((index, pair) in attempts.withIndex()) {
            val (attempt, attemptSelector) = pair
            if (gen != generation) return
            val fallbackNotice = if (index > 0) "Couldn't start ${describe(config)}. Using Fast JPEG." else null
            if (tryBind(p, attemptSelector, attempt, instant, gen, hasBack && hasFront, modes, hdrSupported && attempt.mode == mode,
                    listOfNotNull(notice, fallbackNotice).joinToString(". ").ifEmpty { null })) return
        }
        callbacks.onStatus(Status.Failed("The camera couldn't start. Close other camera apps and retry.", "BIND_FAILED"))
    }

    private fun describe(config: Config) =
        config.mode.label + if (config.ultraHdr) " + Ultra HDR" else ""

    private fun rawJpegSupported(info: CameraInfo) = runCatching {
        ImageCapture.OUTPUT_FORMAT_RAW_JPEG in ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
    }.getOrDefault(false)

    private fun ultraHdrSupported(info: CameraInfo) = runCatching {
        ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
    }.getOrDefault(false)

    /** Whether the HAL lists CONTROL_ENABLE_ZSL as a settable request key for this camera. */
    private fun halZslKey(info: CameraInfo): Boolean = runCatching {
        val id = Camera2CameraInfo.from(info).cameraId
        val manager = context.getSystemService(CameraManager::class.java)
        CaptureRequest.CONTROL_ENABLE_ZSL in manager.getCameraCharacteristics(id).availableCaptureRequestKeys
    }.getOrDefault(false)

    private fun tryBind(
        p: ProcessCameraProvider, selector: CameraSelector, config: Config, instant: InstantStrategy, gen: Long,
        canFlip: Boolean, modes: List<CaptureMode>, hdrSupported: Boolean, notice: String?
    ): Boolean {
        val aspect = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        val stillSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .build()
        val probe = CaptureEvidence(aliases) { sample, _ -> main.execute { if (gen == generation) callbacks.onLens(sample) } }
        val previewBuilder = Preview.Builder().setResolutionSelector(aspect)
        val halZsl = config.mode == CaptureMode.INSTANT && instant == InstantStrategy.HAL_ZSL_HINT
        val stillBuilder = ImageCapture.Builder()
            .setCaptureMode(if (halZsl) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else config.mode.cameraXMode)
            .setFlashMode(config.flash.cameraXMode)
            .setResolutionSelector(stillSelector)
        if (config.mode == CaptureMode.RAW) stillBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
        else if (config.ultraHdr) stillBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
        Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(probe)
        Camera2Interop.Extender(stillBuilder).setSessionCaptureCallback(probe).also {
            if (halZsl) it.setCaptureRequestOption(CaptureRequest.CONTROL_ENABLE_ZSL, true)
        }
        val preview = previewBuilder.build().also { it.setSurfaceProvider(viewFinder.surfaceProvider) }
        val still = stillBuilder.build()
        val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(still)
        viewFinder.viewPort?.let { group.setViewPort(it) }
        val bound = try {
            p.unbindAll()
            p.bindToLifecycle(owner, selector, group.build())
        } catch (e: Exception) {
            runCatching { p.unbindAll() }
            return false
        }
        if (gen != generation) return true
        camera = bound
        imageCapture = still
        evidence = probe
        streaming = false
        open = false
        val exposure = bound.cameraInfo.exposureState
        val id = runCatching { aliases.alias(Camera2CameraInfo.from(bound.cameraInfo).cameraId) }.getOrDefault("?")
        info = SessionInfo(
            config, id, modes, hdrSupported, bound.cameraInfo.hasFlashUnit(),
            if (exposure.isExposureCompensationSupported) exposure.exposureCompensationRange.let { it.lower..it.upper } else 0..0,
            exposure.exposureCompensationStep, canFlip, notice, instant
        )
        loadOptics(bound.cameraInfo)
        observe(bound, gen)
        return true
    }

    /** Reads module geometry for the bound camera and its physical members. */
    private fun loadOptics(cameraInfo: CameraInfo) {
        val manager = context.getSystemService(CameraManager::class.java) ?: return
        val id = runCatching { Camera2CameraInfo.from(cameraInfo).cameraId }.getOrNull() ?: return
        fun model(cameraId: String): LensModel? = runCatching {
            val c = manager.getCameraCharacteristics(cameraId)
            val size = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE] ?: return@runCatching null
            LensModel(
                aliases.alias(cameraId),
                c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return@runCatching null,
                size.width, size.height,
                c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
                c[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
                    ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            )
        }.getOrNull()
        val logical = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
        reference = model(id)
        realtimeTimestamps = logical?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val members = runCatching { logical?.physicalCameraIds.orEmpty() }.getOrDefault(emptySet())
        lenses = (members.mapNotNull { model(it) } + listOfNotNull(reference)).associateBy { it.id }
    }

    /** The module that produced [sample] (falls back to the logical camera's own geometry). */
    fun lensFor(sample: LensSample?): LensModel? =
        sample?.physicalId?.let { lenses[it] } ?: reference

    fun cropFor(sample: LensSample?): Float? {
        val lens = lensFor(sample) ?: return null
        val ref = reference ?: return null
        return cropFactor(sample?.zoom, lens.nativeRatio(ref))
    }

    /** Live physics-based advice for a preview sample. */
    fun adviceFor(sample: LensSample): List<Advice> =
        adviceFor(lensFor(sample), cropFor(sample), sample.afState, sample.focusDiopters, sample.exposureNs)

    private fun observe(bound: Camera, gen: Long) {
        bound.cameraInfo.cameraState.observe(owner) { state ->
            if (gen != generation) return@observe
            val error = state.error
            if (error != null) {
                open = false
                if (error.type == CameraState.ErrorType.RECOVERABLE) callbacks.onStatus(Status.Waiting(error.code))
                else callbacks.onStatus(Status.Failed("Camera interrupted. Check camera access and retry.", "CAMERA_${error.code}"))
                announced = false
                return@observe
            }
            open = state.type == CameraState.Type.OPEN
            announce()
        }
        viewFinder.previewStreamState.observe(owner) { stream ->
            if (gen != generation) return@observe
            streaming = stream == PreviewView.StreamState.STREAMING
            announce()
        }
        bound.cameraInfo.zoomState.observe(owner) { z ->
            if (gen == generation) callbacks.onZoom(z.zoomRatio, z.minZoomRatio, z.maxZoomRatio)
        }
    }

    private fun announce() {
        val session = info ?: return
        if (open && streaming && !announced) {
            announced = true
            callbacks.onStatus(Status.Ready(session))
        } else if (!(open && streaming)) {
            announced = false
        }
    }

    val ready get() = announced

    /** Starts a capture. Returns false when the engine can't accept another one right now. */
    fun capture(
        rotation: Int,
        onStarted: () -> Unit,
        onProgress: (Int) -> Unit = {},
        onDone: (CaptureOutcome) -> Unit
    ): Boolean {
        val shot = imageCapture ?: return false
        val session = info ?: return false
        if (!announced || inFlight >= session.config.mode.maxInFlight) return false
        val gen = generation
        val press = SystemClock.elapsedRealtime()
        val pressNanos = SystemClock.elapsedRealtimeNanos()
        val window = evidence?.still?.takeIf { inFlight == 0 }
        window?.begin()
        inFlight++
        var started: Long? = null
        val zoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio
        val thermal = runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }.getOrNull()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, photoName(System.currentTimeMillis()) + ".jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/NovaCamera")
        }
        var done = false
        fun finish(uri: Uri?, error: String?) {
            if (done) return
            done = true
            if (gen == generation) inFlight = (inFlight - 1).coerceAtLeast(0)
            val still = window?.finish()
            val saved = if (uri != null) SystemClock.elapsedRealtime() - press else null
            val lag = still?.sensorTimestampNs?.takeIf { realtimeTimestamps }?.let { (it - pressNanos) / 1e6 }
            val record = CaptureRecord(
                session.config.mode.label, session.config.ultraHdr, still?.zoom ?: zoom, still?.physicalId,
                cropFor(still ?: LensSample(null, zoom, null)), still?.focalMm, still?.iso, still?.exposureNs,
                still?.afState, still?.focusDiopters, lag, started, saved, thermal, error
            )
            onDone(CaptureOutcome(uri, error, session.config.mode, session.config.ultraHdr, started,
                saved, zoom, thermal, still, record))
        }
        val name = photoName(System.currentTimeMillis())
        val raw = session.config.mode == CaptureMode.RAW
        var pending = if (raw) 2 else 1
        var savedJpeg: Uri? = null
        return try {
            shot.targetRotation = rotation
            values.put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            val jpegOptions = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ).build()
            val callback = object : ImageCapture.OnImageSavedCallback {
                override fun onCaptureStarted() {
                    started = SystemClock.elapsedRealtime() - press
                    onStarted()
                }
                override fun onCaptureProcessProgressed(progress: Int) = onProgress(progress)
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    if (result.imageFormat != android.graphics.ImageFormat.RAW_SENSOR) savedJpeg = result.savedUri ?: savedJpeg
                    pending--
                    val uri = savedJpeg ?: result.savedUri
                    if (pending <= 0) finish(uri, if (uri == null) "NO_MEDIA_URI" else null)
                    // Safety net: never leave the shutter blocked if a second callback is not delivered.
                    else android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                        { finish(uri, if (uri == null) "NO_MEDIA_URI" else "RAW_PAIR_INCOMPLETE") }, 8000)
                }
                override fun onError(exception: ImageCaptureException) =
                    finish(savedJpeg, "CAPTURE_${exception.imageCaptureError}")
            }
            if (raw) {
                val dng = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "$name.dng")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/NovaCamera")
                }
                val rawOptions = ImageCapture.OutputFileOptions.Builder(
                    context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, dng
                ).build()
                shot.takePicture(rawOptions, jpegOptions, main, callback)
            } else {
                shot.takePicture(jpegOptions, main, callback)
            }
            true
        } catch (e: Exception) {
            finish(null, "CAPTURE_${e.javaClass.simpleName}")
            true
        }
    }

    /** Tap to focus and meter. [lock] keeps AF/AE until the next tap instead of auto-cancelling. */
    fun focus(x: Float, y: Float, lock: Boolean, onResult: (Boolean?) -> Unit) {
        val bound = camera ?: return onResult(null)
        val point = viewFinder.meteringPointFactory.createPoint(x, y)
        val builder = FocusMeteringAction.Builder(
            point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        )
        if (lock) builder.disableAutoCancel() else builder.setAutoCancelDuration(4, TimeUnit.SECONDS)
        val action = builder.build()
        if (!bound.cameraInfo.isFocusMeteringSupported(action)) return onResult(null)
        val future = bound.cameraControl.startFocusAndMetering(action)
        val gen = generation
        future.addListener({
            if (gen == generation) onResult(runCatching { future.get().isFocusSuccessful }.getOrNull())
        }, main)
    }

    fun resetFocus() {
        camera?.cameraControl?.cancelFocusAndMetering()
    }

    fun setExposureIndex(index: Int) {
        val range = info?.evRange ?: return
        camera?.cameraControl?.setExposureCompensationIndex(index.coerceIn(range))
    }

    val exposureIndex: Int get() = camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0

    fun setZoom(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    fun setFlash(flash: FlashSetting) {
        imageCapture?.flashMode = flash.cameraXMode
        info = info?.let { it.copy(config = it.config.copy(flash = flash)) }
    }

    fun close() {
        generation++
        announced = false
        inFlight = 0
        camera = null
        imageCapture = null
        evidence = null
        info = null
        runCatching { provider?.unbindAll() }
    }

    /** Whether another capture can be queued with the current mode. */
    val canQueue: Boolean get() = announced && inFlight < (info?.config?.mode?.maxInFlight ?: 1)
}
