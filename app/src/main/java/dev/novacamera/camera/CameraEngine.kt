package dev.novacamera.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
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
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.novacamera.probe.CameraAliases
import dev.novacamera.probe.CaptureEvidence
import dev.novacamera.probe.LensSample
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * NovaCamera capture engine (0.5). One CameraX session per [Config]; each bind gets a new
 * generation so callbacks from older binds are ignored. Still modes capture in memory and hand the
 * ISP output to [NovaProcessor]; RAW saves DNG + JPEG; Video records stabilised H.264/HEVC via
 * CameraX Recorder. A low-resolution analysis stream and HAL face detection feed the AI Director.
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
        fun onFaces(faces: List<RectF>) {}
        fun onPreviewFaces(faces: List<RectF>?) {}
        fun onScene(stats: SceneStats) {}
        fun onAnalysis(observation: Observation) {}
        fun onRecording(state: RecordingState) {}
    }

    sealed interface Status {
        data object Opening : Status
        data class Ready(val info: SessionInfo) : Status
        data class Waiting(val code: Int) : Status
        data class Failed(val message: String, val code: String) : Status
    }

    sealed interface RecordingState {
        data class Started(val audio: Boolean) : RecordingState
        data class Progress(val durationMs: Long, val bytes: Long) : RecordingState
        data class Finished(val uri: Uri?, val error: String?) : RecordingState
    }

    data class Config(
        val front: Boolean = false,
        val mode: CameraMode = CameraMode.PHOTO,
        val capture: CaptureMode = CaptureMode.FAST,
        val hdr: HdrSetting = HdrSetting.AUTO,
        val flash: FlashSetting = FlashSetting.OFF
    )

    data class SessionInfo(
        val config: Config,
        val cameraId: String,
        val modes: List<CameraMode>,
        val captureModes: List<CaptureMode>,
        val ultraHdr: Boolean,
        val hasFlash: Boolean,
        val evRange: IntRange,
        val evStep: Rational,
        val canFlip: Boolean,
        val notice: String?,
        val instant: InstantStrategy = InstantStrategy.NONE,
        val faceDetection: Boolean = false,
        val analysisBound: Boolean = false,
        val videoQuality: String? = null
    )

    /** Still result: either encoded bytes for Nova processing, or a saved RAW pair. */
    data class StillCapture(
        val bytes: ByteArray?, val rotationDegrees: Int, val savedUri: Uri?, val record: CaptureRecord
    )

    private val main = ContextCompat.getMainExecutor(context)
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val aliases = CameraAliases()
    private var generation = 0L
    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var extensionsChecked = false
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var evidence: CaptureEvidence? = null
    private var info: SessionInfo? = null
    private var lenses: Map<String, LensModel> = emptyMap()
    private var reference: LensModel? = null
    private var realtimeTimestamps = false
    private var sensorOrientation = 90
    private var streaming = false
    private var open = false
    private var announced = false
    var inFlight = 0
        private set

    val current: SessionInfo? get() = info
    val ready get() = announced
    val isRecording get() = recording != null

    fun open(config: Config) {
        if (recording != null) return
        val gen = ++generation
        info = null
        announced = false
        callbacks.onStatus(Status.Opening)
        val future = try { ProcessCameraProvider.getInstance(context) } catch (e: Exception) {
            callbacks.onStatus(Status.Failed("Couldn't initialise the camera.", "PROVIDER_${e.javaClass.simpleName}")); return
        }
        future.addListener({
            if (gen != generation) return@addListener
            val p = runCatching { future.get() }.getOrElse {
                callbacks.onStatus(Status.Failed("Camera unavailable. Close other camera apps and retry.", "PROVIDER_FAILED")); return@addListener
            }
            provider = p
            withExtensions(p, gen) { bind(p, config, gen) }
        }, main)
    }

    private fun withExtensions(p: ProcessCameraProvider, gen: Long, then: () -> Unit) {
        if (extensionsChecked) return then()
        val future = try { ExtensionsManager.getInstanceAsync(context, p) } catch (e: Exception) { extensionsChecked = true; return then() }
        future.addListener({
            extensionsChecked = true
            extensions = runCatching { future.get() }.getOrNull()
            if (gen == generation) then()
        }, main)
    }

    private fun vendorModes(base: CameraSelector): Set<Int> {
        val manager = extensions ?: return emptySet()
        return CameraMode.entries.mapNotNull { it.vendorExtension }
            .filter { runCatching { manager.isExtensionAvailable(base, it) }.getOrDefault(false) }.toSet()
    }

    private fun formatSupported(info: CameraInfo, format: Int) = runCatching {
        format in ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
    }.getOrDefault(false)

    private fun characteristics(info: CameraInfo) = runCatching {
        context.getSystemService(CameraManager::class.java).getCameraCharacteristics(Camera2CameraInfo.from(info).cameraId)
    }.getOrNull()

    private fun bind(p: ProcessCameraProvider, requested: Config, gen: Long) {
        val hasBack = runCatching { p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
        val hasFront = runCatching { p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
        if (!hasBack && !hasFront) { callbacks.onStatus(Status.Failed("No camera is available right now.", "NO_CAMERA")); return }
        val front = if (requested.front) hasFront else !hasBack
        val base = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val baseInfo = runCatching { p.getCameraInfo(base) }.getOrNull()
        val chars = baseInfo?.let { characteristics(it) }
        val halZsl = chars?.availableCaptureRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true
        val instant = instantStrategy(baseInfo?.isZslSupported == true, halZsl)
        val captureModes = listOf(CaptureMode.FAST, CaptureMode.QUALITY) + if (instant != InstantStrategy.NONE) listOf(CaptureMode.INSTANT) else emptyList()
        val rawOk = baseInfo?.let { formatSupported(it, ImageCapture.OUTPUT_FORMAT_RAW_JPEG) } == true
        val modes = availableCameraModes(vendorModes(base), rawOk)
        var notice: String? = null
        val mode = if (requested.mode in modes) requested.mode else { notice = "${requested.mode.label} isn't available on this camera"; CameraMode.PHOTO }
        val capture = if (requested.capture in captureModes) requested.capture else CaptureMode.FAST
        val selector = mode.vendorExtension?.let { runCatching { extensions?.getExtensionEnabledCameraSelector(base, it) }.getOrNull() } ?: base
        val camInfo = if (selector === base) baseInfo else runCatching { p.getCameraInfo(selector) }.getOrNull()
        val ultra = camInfo?.let { formatSupported(it, ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR) } == true
        val faceModes = chars?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        val faces = faceModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true && mode.vendorExtension == null
        sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (front) 270 else 90
        val config = requested.copy(front = front, mode = mode, capture = capture)

        val attempts = listOf(config to selector, config.copy(mode = CameraMode.PHOTO, capture = CaptureMode.FAST, hdr = HdrSetting.OFF) to base).distinct()
        for ((index, pair) in attempts.withIndex()) {
            if (gen != generation) return
            val (cfg, sel) = pair
            val fallback = if (index > 0) "Couldn't start ${config.mode.label}. Using Photo." else null
            if (tryBind(p, sel, cfg, gen, instant, ultra && cfg.mode in HDR_MODES, faces && cfg.mode.vendorExtension == null,
                    SessionInfo(cfg, "?", modes, captureModes, ultra, false, 0..0, Rational(1, 1), hasBack && hasFront,
                        listOfNotNull(notice, fallback).joinToString(". ").ifEmpty { null }, instant, faces))) return
        }
        callbacks.onStatus(Status.Failed("The camera couldn't start. Close other camera apps and retry.", "BIND_FAILED"))
    }

    private fun tryBind(
        p: ProcessCameraProvider, selector: CameraSelector, config: Config, gen: Long, instant: InstantStrategy,
        ultraHdr: Boolean, faces: Boolean, template: SessionInfo
    ): Boolean {
        val video = config.mode == CameraMode.VIDEO
        val aspect = ResolutionSelector.Builder().setAspectRatioStrategy(
            if (video) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        ).build()
        val probe = CaptureEvidence(aliases, if (faces) { list, crop -> deliverFaces(list, crop, config.front, gen) } else null) { sample, _ ->
            main.execute { if (gen == generation) callbacks.onLens(sample) }
        }
        val previewBuilder = Preview.Builder().setResolutionSelector(aspect)
        if (video) runCatching { previewBuilder.setPreviewStabilizationEnabled(true) }
        Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(probe).also {
            if (faces) it.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }
        val preview = previewBuilder.build().also { it.setSurfaceProvider(viewFinder.surfaceProvider) }
        val useCases = mutableListOf<UseCase>(preview)
        var still: ImageCapture? = null
        var vid: VideoCapture<Recorder>? = null
        var hdrFormat = false
        if (video) {
            val recorder = Recorder.Builder().setQualitySelector(
                QualitySelector.fromOrderedList(listOf(Quality.UHD, Quality.FHD, Quality.HD), FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))
            ).build()
            vid = VideoCapture.Builder(recorder).setVideoStabilizationEnabled(true).build()
            useCases += vid
        } else {
            val halZsl = config.capture == CaptureMode.INSTANT && instant == InstantStrategy.HAL_ZSL_HINT
            val builder = ImageCapture.Builder()
                .setCaptureMode(if (halZsl) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else config.capture.cameraXMode)
                .setFlashMode(config.flash.cameraXMode)
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).build())
            when {
                config.mode == CameraMode.RAW -> builder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
                ultraHdr && config.hdr != HdrSetting.OFF -> { builder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR); hdrFormat = true }
            }
            Camera2Interop.Extender(builder).setSessionCaptureCallback(probe).also {
                if (halZsl) it.setCaptureRequestOption(CaptureRequest.CONTROL_ENABLE_ZSL, true)
            }
            still = builder.build()
            useCases += still
            if (config.mode.vendorExtension == null) {
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(ResolutionStrategy(android.util.Size(320, 240), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                        .build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(analysisExecutor, SceneAnalyzer(gen, config.front, viewFinder.viewPort != null))
                useCases += analysis
            }
        }
        val group = UseCaseGroup.Builder()
        useCases.forEach { group.addUseCase(it) }
        viewFinder.viewPort?.let { group.setViewPort(it) }
        var analysisBound = useCases.any { it is ImageAnalysis }
        val bound = try {
            p.unbindAll()
            p.bindToLifecycle(owner, selector, group.build())
        } catch (e: Exception) {
            // Some combinations (e.g. analysis + Ultra HDR) may exceed the device's stream limits:
            // retry once without the analysis stream before giving up on this configuration.
            runCatching { p.unbindAll() }
            analysisBound = false
            val trimmed = useCases.filterNot { it is ImageAnalysis }
            if (trimmed.size == useCases.size) return false
            val g2 = UseCaseGroup.Builder().also { b -> trimmed.forEach { b.addUseCase(it) }; viewFinder.viewPort?.let { b.setViewPort(it) } }
            runCatching { p.bindToLifecycle(owner, selector, g2.build()) }.getOrElse { runCatching { p.unbindAll() }; return false }
        }
        if (gen != generation) return true
        camera = bound
        imageCapture = still
        videoCapture = vid
        evidence = probe
        streaming = false; open = false
        val exposure = bound.cameraInfo.exposureState
        val id = runCatching { aliases.alias(Camera2CameraInfo.from(bound.cameraInfo).cameraId) }.getOrDefault("?")
        info = template.copy(
            analysisBound = analysisBound,
            config = config.copy(hdr = if (hdrFormat || config.mode !in HDR_MODES) config.hdr else HdrSetting.OFF),
            cameraId = id, ultraHdr = hdrFormat, hasFlash = bound.cameraInfo.hasFlashUnit(),
            evRange = if (exposure.isExposureCompensationSupported) exposure.exposureCompensationRange.let { it.lower..it.upper } else 0..0,
            evStep = exposure.exposureCompensationStep,
            videoQuality = if (video) runCatching {
                val q = QualitySelector.getSupportedQualities(bound.cameraInfo)
                when { Quality.UHD in q -> "4K"; Quality.FHD in q -> "1080p"; else -> "HD" }
            }.getOrNull() else null
        )
        loadOptics(bound.cameraInfo)
        observe(bound, gen)
        return true
    }

    private fun deliverFaces(list: List<Rect>, crop: Rect?, front: Boolean, gen: Long) {
        val cropRect = crop ?: return
        val at = SystemClock.elapsedRealtime()
        main.execute {
            if (gen != generation) return@execute
            val w = viewFinder.width
            val h = viewFinder.height
            val aspect = w.toFloat() / h.coerceAtLeast(1)
            // Preserve the original scene/HDR inputs independently of display geometry.
            callbacks.onFaces(list.map {
                faceToView(RectF(it), RectF(cropRect), sensorOrientation, front, if (aspect > 0f) aspect else 0.75f)
            })
            val transform = viewFinder.sensorToViewTransform
            val visible = when {
                list.isEmpty() -> emptyList()
                transform == null || w <= 0 || h <= 0 || SystemClock.elapsedRealtime() - at > 350 -> null
                else -> list.map { previewFace(RectF(it), transform, w, h) }
            }
            callbacks.onPreviewFaces(visible)
        }
    }

    /** Coarse luma/chroma grid of the analysis stream, ~4 times per second. */
    private inner class SceneAnalyzer(private val gen: Long, private val mirror: Boolean, private val sharedViewport: Boolean) : ImageAnalysis.Analyzer {
        private var next = 0L
        override fun analyze(image: ImageProxy) {
            try {
                val now = SystemClock.elapsedRealtime()
                if (now < next || gen != generation) return
                next = now + 250
                val cols = 16; val rows = 12
                val y = image.planes[0]; val u = image.planes[1]; val v = image.planes[2]
                val w = image.width; val h = image.height
                val luma = FloatArray(cols * rows); val cb = FloatArray(cols * rows); val cr = FloatArray(cols * rows)
                val yb = y.buffer; val ub = u.buffer; val vb = v.buffer
                for (r in 0 until rows) for (c in 0 until cols) {
                    var sy = 0; var su = 0; var sv = 0; var n = 0
                    val x0 = c * w / cols; val x1 = (c + 1) * w / cols; val y0 = r * h / rows; val y1 = (r + 1) * h / rows
                    var yy = y0
                    while (yy < y1) {
                        var xx = x0
                        while (xx < x1) {
                            sy += yb.get(yy * y.rowStride + xx * y.pixelStride).toInt() and 255
                            val ci = (yy / 2) * u.rowStride + (xx / 2) * u.pixelStride
                            su += (ub.get(ci).toInt() and 255) - 128
                            sv += (vb.get((yy / 2) * v.rowStride + (xx / 2) * v.pixelStride).toInt() and 255) - 128
                            n++; xx += 4
                        }
                        yy += 4
                    }
                    val i = r * cols + c
                    luma[i] = sy.toFloat() / n.coerceAtLeast(1); cb[i] = su.toFloat() / n.coerceAtLeast(1); cr[i] = sv.toFloat() / n.coerceAtLeast(1)
                }
                // The analysis image is in sensor orientation; the statistics we use are rotation
                // tolerant except top/bottom, so rotate the grid to upright first.
                val upright = rotateGrid(luma, cols, rows, image.imageInfo.rotationDegrees)
                val cbU = rotateGrid(cb, cols, rows, image.imageInfo.rotationDegrees)
                val crU = rotateGrid(cr, cols, rows, image.imageInfo.rotationDegrees)
                val stats = SceneStats.fromGrid(upright.first, upright.second, upright.third, cbU.first, crU.first)
                val observation = if (!sharedViewport) Observation(reason = "projection absente") else runCatching {
                    val crop = image.cropRect
                    Framing.analyse(luma, cols, rows, crop.left.toFloat() / w, crop.top.toFloat() / h,
                        crop.right.toFloat() / w, crop.bottom.toFloat() / h, image.imageInfo.rotationDegrees, mirror, cb, cr)
                }.getOrElse { Observation(reason = "analyse en erreur") }
                main.execute {
                    if (gen == generation) {
                        callbacks.onScene(stats)
                        callbacks.onAnalysis(if (SystemClock.elapsedRealtime() - now < 450) observation else Observation(reason = "analyse tardive"))
                    }
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }
    }

    private fun loadOptics(cameraInfo: CameraInfo) {
        val manager = context.getSystemService(CameraManager::class.java) ?: return
        val id = runCatching { Camera2CameraInfo.from(cameraInfo).cameraId }.getOrNull() ?: return
        fun model(cameraId: String): LensModel? = runCatching {
            val c = manager.getCameraCharacteristics(cameraId)
            val size = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE] ?: return@runCatching null
            LensModel(aliases.alias(cameraId), c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return@runCatching null,
                size.width, size.height, c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
                c[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)
        }.getOrNull()
        val logical = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
        reference = model(id)
        realtimeTimestamps = logical?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val members = runCatching { logical?.physicalCameraIds.orEmpty() }.getOrDefault(emptySet())
        lenses = (members.mapNotNull { model(it) } + listOfNotNull(reference)).associateBy { it.id }
    }

    fun lensFor(sample: LensSample?): LensModel? = sample?.physicalId?.let { lenses[it] } ?: reference
    fun cropFor(sample: LensSample?): Float? {
        val lens = lensFor(sample) ?: return null; val ref = reference ?: return null
        return cropFactor(sample?.zoom, lens.nativeRatio(ref))
    }
    fun adviceFor(sample: LensSample): List<Advice> =
        adviceFor(lensFor(sample), cropFor(sample), sample.afState, sample.focusDiopters, sample.exposureNs)

    private fun observe(bound: Camera, gen: Long) {
        bound.cameraInfo.cameraState.observe(owner) { state ->
            if (gen != generation) return@observe
            val error = state.error
            if (error != null) {
                open = false; announced = false
                if (error.type == CameraState.ErrorType.RECOVERABLE) callbacks.onStatus(Status.Waiting(error.code))
                else callbacks.onStatus(Status.Failed("Camera interrupted. Check camera access and retry.", "CAMERA_${error.code}"))
                return@observe
            }
            open = state.type == CameraState.Type.OPEN
            announce()
        }
        viewFinder.previewStreamState.observe(owner) { s ->
            if (gen != generation) return@observe
            streaming = s == PreviewView.StreamState.STREAMING
            announce()
        }
        bound.cameraInfo.zoomState.observe(owner) { z -> if (gen == generation) callbacks.onZoom(z.zoomRatio, z.minZoomRatio, z.maxZoomRatio) }
    }

    private fun announce() {
        val session = info ?: return
        if (open && streaming && !announced) { announced = true; callbacks.onStatus(Status.Ready(session)) }
        else if (!(open && streaming)) announced = false
    }

    val canQueue: Boolean get() = announced && inFlight < maxInFlight()
    private fun maxInFlight() = when (info?.config?.mode) { CameraMode.NIGHT, CameraMode.PORTRAIT, CameraMode.RAW -> 1; else -> 2 }

    /** Captures a still. Non-RAW results arrive as encoded bytes for Nova finishing. */
    fun capture(rotation: Int, onStarted: () -> Unit, onProgress: (Int) -> Unit, onDone: (StillCapture?, String?) -> Unit): Boolean {
        val shot = imageCapture ?: return false
        val session = info ?: return false
        if (!canQueue) return false
        val gen = generation
        val press = SystemClock.elapsedRealtime(); val pressNanos = SystemClock.elapsedRealtimeNanos()
        val window = evidence?.still?.takeIf { inFlight == 0 }
        window?.begin()
        inFlight++
        val zoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio
        val thermal = runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }.getOrNull()
        var started: Long? = null
        var done = false
        fun record(error: String?, saved: Long?): CaptureRecord {
            val still = window?.finish()
            val lag = still?.sensorTimestampNs?.takeIf { realtimeTimestamps }?.let { (it - pressNanos) / 1e6 }
            return CaptureRecord(session.config.mode.label + " · " + session.config.capture.label, session.ultraHdr,
                still?.zoom ?: zoom, still?.physicalId, cropFor(still ?: LensSample(null, zoom, null)), still?.focalMm,
                still?.iso, still?.exposureNs, still?.afState, still?.focusDiopters, lag, started, saved, thermal, error)
        }
        fun finish(result: StillCapture?, error: String?) {
            if (done) return
            done = true
            if (gen == generation) inFlight = (inFlight - 1).coerceAtLeast(0)
            onDone(result, error)
        }
        return try {
            shot.targetRotation = rotation
            if (session.config.mode == CameraMode.RAW) {
                val name = photoName(System.currentTimeMillis())
                fun opts(ext: String, mime: String) = ImageCapture.OutputFileOptions.Builder(
                    context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "$name.$ext"); put(MediaStore.Images.Media.MIME_TYPE, mime)
                        put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/NovaCamera")
                    }).build()
                var pending = 2; var jpeg: Uri? = null
                shot.takePicture(opts("dng", "image/x-adobe-dng"), opts("jpg", "image/jpeg"), main, object : ImageCapture.OnImageSavedCallback {
                    override fun onCaptureStarted() { started = SystemClock.elapsedRealtime() - press; onStarted() }
                    override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                        if (result.imageFormat != android.graphics.ImageFormat.RAW_SENSOR) jpeg = result.savedUri ?: jpeg
                        pending--
                        val saved = SystemClock.elapsedRealtime() - press
                        val uri = jpeg ?: result.savedUri
                        if (pending <= 0) finish(StillCapture(null, 0, uri, record(null, saved)), null)
                        else android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                            { finish(StillCapture(null, 0, uri, record("RAW_PAIR_INCOMPLETE", saved)), null) }, 8000)
                    }
                    override fun onError(exception: ImageCaptureException) =
                        finish(null, "CAPTURE_${exception.imageCaptureError}").also { record("CAPTURE_${exception.imageCaptureError}", null) }
                })
            } else {
                shot.takePicture(main, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureStarted() { started = SystemClock.elapsedRealtime() - press; onStarted() }
                    override fun onCaptureProcessProgressed(progress: Int) = onProgress(progress)
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val bytes = try {
                            val buf = image.planes[0].buffer
                            ByteArray(buf.remaining()).also { buf.get(it) }
                        } catch (e: Exception) { null }
                        val rotationDegrees = image.imageInfo.rotationDegrees
                        image.close()
                        if (bytes == null) finish(null, "BUFFER_UNREADABLE")
                        else finish(StillCapture(bytes, rotationDegrees, null, record(null, SystemClock.elapsedRealtime() - press)), null)
                    }
                    override fun onError(exception: ImageCaptureException) = finish(null, "CAPTURE_${exception.imageCaptureError}")
                })
            }
            true
        } catch (e: Exception) {
            finish(null, "CAPTURE_${e.javaClass.simpleName}")
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(rotation: Int): Boolean {
        val vc = videoCapture ?: return false
        if (recording != null || !announced) return false
        vc.targetRotation = rotation
        val name = photoName(System.currentTimeMillis()).replace("NOVA_", "NOVA_VID_")
        val options = MediaStoreOutputOptions.Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4"); put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/NovaCamera")
            }).build()
        val audio = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val gen = generation
        recording = try {
            vc.output.prepareRecording(context, options).let { if (audio) it.withAudioEnabled() else it }
                .start(main) { event ->
                    if (gen != generation && event !is VideoRecordEvent.Finalize) return@start
                    when (event) {
                        is VideoRecordEvent.Start -> callbacks.onRecording(RecordingState.Started(audio))
                        is VideoRecordEvent.Status -> callbacks.onRecording(RecordingState.Progress(
                            TimeUnit.NANOSECONDS.toMillis(event.recordingStats.recordedDurationNanos), event.recordingStats.numBytesRecorded))
                        is VideoRecordEvent.Finalize -> {
                            recording = null
                            callbacks.onRecording(RecordingState.Finished(event.outputResults.outputUri.takeIf { it != Uri.EMPTY },
                                if (event.hasError()) "VIDEO_${event.error}" else null))
                        }
                    }
                }
        } catch (e: Exception) {
            callbacks.onRecording(RecordingState.Finished(null, "VIDEO_${e.javaClass.simpleName}")); null
        }
        return recording != null
    }

    fun stopRecording() { recording?.stop() }

    fun focus(x: Float, y: Float, lock: Boolean, onResult: (Boolean?) -> Unit) {
        val bound = camera ?: return onResult(null)
        val point = viewFinder.meteringPointFactory.createPoint(x, y)
        val builder = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB)
        if (lock) builder.disableAutoCancel() else builder.setAutoCancelDuration(4, TimeUnit.SECONDS)
        val action = builder.build()
        if (!bound.cameraInfo.isFocusMeteringSupported(action)) return onResult(null)
        val future = bound.cameraControl.startFocusAndMetering(action)
        val gen = generation
        future.addListener({ if (gen == generation) onResult(runCatching { future.get().isFocusSuccessful }.getOrNull()) }, main)
    }

    fun resetFocus() { camera?.cameraControl?.cancelFocusAndMetering() }
    fun setExposureIndex(index: Int) { val r = info?.evRange ?: return; camera?.cameraControl?.setExposureCompensationIndex(index.coerceIn(r)) }
    val exposureIndex: Int get() = camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0
    fun setZoom(ratio: Float) { camera?.cameraControl?.setZoomRatio(ratio) }
    val zoom: Float get() = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
    fun setFlash(flash: FlashSetting) {
        imageCapture?.flashMode = flash.cameraXMode
        info = info?.let { it.copy(config = it.config.copy(flash = flash)) }
    }
    fun enableTorch(on: Boolean) { camera?.cameraControl?.enableTorch(on) }

    fun close() {
        recording?.stop(); recording = null
        generation++; announced = false; inFlight = 0
        camera = null; imageCapture = null; videoCapture = null; evidence = null; info = null
        runCatching { provider?.unbindAll() }
    }

    fun shutdown() { close(); analysisExecutor.shutdown() }

    companion object {
        val HDR_MODES = setOf(CameraMode.PHOTO, CameraMode.SOCIAL)

        /** Rotates a row-major grid clockwise by [degrees]; returns (grid, cols, rows). */
        fun rotateGrid(g: FloatArray, cols: Int, rows: Int, degrees: Int): Triple<FloatArray, Int, Int> = when (((degrees % 360) + 360) % 360) {
            90 -> Triple(FloatArray(cols * rows) { i -> val nc = rows; val r = i / nc; val c = i % nc; g[(rows - 1 - c) * cols + r] }, rows, cols)
            180 -> Triple(FloatArray(cols * rows) { i -> g[cols * rows - 1 - i] }, cols, rows)
            270 -> Triple(FloatArray(cols * rows) { i -> val nc = rows; val r = i / nc; val c = i % nc; g[c * cols + (cols - 1 - r)] }, rows, cols)
            else -> Triple(g, cols, rows)
        }
    }
}

/** CameraX already includes the preview crop, display rotation and selfie reflection. */
internal fun previewFace(sensor: RectF, transform: android.graphics.Matrix, w: Int, h: Int): RectF {
    val box = RectF()
    transform.mapRect(box, sensor)
    return RectF(box.left / w, box.top / h, box.right / w, box.bottom / h)
}
