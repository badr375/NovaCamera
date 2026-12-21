package dev.novacamera.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraInfo
import androidx.camera.core.UseCase
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import dev.novacamera.imaging.FinishParams
import dev.novacamera.imaging.Style
import dev.novacamera.probe.LensSample
import dev.novacamera.probe.MainActivity
import dev.novacamera.probe.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2

/**
 * NovaCamera main screen (0.5): mode carousel, lens chips with a logarithmic zoom dial, photographic
 * styles with live preview, Nova HDR, AI Director guidance, timer, aspect ratios, grid and level,
 * video recording, and an integrated Nova finishing pipeline for every still.
 */
class CameraActivity : ComponentActivity(), CameraEngine.Callbacks, SensorEventListener {
    private lateinit var prefs: SharedPreferences
    private lateinit var engine: CameraEngine
    private lateinit var processor: NovaProcessor
    private lateinit var viewFinder: PreviewView
    private lateinit var frame: AspectFrame
    private lateinit var ring: FocusRing
    private lateinit var grid: GridOverlay
    private lateinit var levelView: LevelView
    private lateinit var composition: CompositionOverlay
    private val frameLock = FrameLock()
    private var facesAt = 0L
    private var observedZoom = 0f
    private lateinit var faceOverlay: FaceOverlay
    private lateinit var shutter: ShutterButton
    private lateinit var thumb: ImageView
    private lateinit var thumbBusy: View
    private lateinit var flip: ImageButton
    private lateinit var flash: ImageButton
    private lateinit var hdrChip: TextView
    private lateinit var timerChip: TextView
    private lateinit var aspectChip: TextView
    private lateinit var styleChip: TextView
    private lateinit var sceneChip: TextView
    private lateinit var recChip: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var modeScroll: HorizontalScrollView
    private lateinit var styleRow: LinearLayout
    private lateinit var styleScroll: HorizontalScrollView
    private lateinit var guidance: TextView
    private lateinit var status: TextView
    private lateinit var countdown: TextView
    private lateinit var blocker: LinearLayout
    private lateinit var blockerText: TextView
    private lateinit var blockerAction: TextView
    private lateinit var dim: View

    private val session = CaptureSession()
    private val adviceFilter = AdviceFilter()
    private val sceneDebounce = Debounce<Scene>(6)
    private val guideDebounce = Debounce<Guidance>(6)
    private var lastOutcome: CaptureRecord? = null
    private var lastPhoto: Uri? = null
    private var lastLens: LensSample? = null
    private var lastStats: SceneStats? = null
    private var lastFaces: List<RectF> = emptyList()
    private var lastDecision: DirectorOutput? = null
    private var deviceRotation = Surface.ROTATION_0
    private var iconAngle = 0f
    private var presets: List<Float> = emptyList()
    private var zoomRatio = 1f
    private var zoomRange = 1f..1f
    private var zoomAnim: android.animation.ValueAnimator? = null
    private var evStart = 0
    private var dragAccum = 0f
    private var asked = false
    private var roll: Float? = null
    private var wasLevel = false
    private var countdownJob: Runnable? = null
    private var recordStart = 0L
    private val sound = MediaActionSound()
    private var sensors: SensorManager? = null

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openCamera() else showPermission()
    }
    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { toggleRecording() }

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val rotation = UseCase.snapToSurfaceRotation(degrees)
                if (rotation != deviceRotation) { deviceRotation = rotation; rotateIcons(iconRotation(rotation)) }
            }
        }
    }

    // ---- Lifecycle -----------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("camera", MODE_PRIVATE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        engine = CameraEngine(this, this, viewFinder, this)
        processor = NovaProcessor(applicationContext)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    delay(if (previewCost > 32) 560L else 360L)
                    if (canSamplePreview()) samplePreview()
                }
            }
        }
        sensors = getSystemService(SensorManager::class.java)
        runCatching { sound.load(MediaActionSound.SHUTTER_CLICK); sound.load(MediaActionSound.START_VIDEO_RECORDING); sound.load(MediaActionSound.STOP_VIDEO_RECORDING) }
        // Show the always-available modes immediately; the session adds Night/Portrait/RAW.
        buildModeRow(listOf(CameraMode.PHOTO, CameraMode.SOCIAL, CameraMode.VIDEO))
        applyPrefsToUi()
    }

    override fun onStart() {
        super.onStart()
        if (orientation.canDetectOrientation()) orientation.enable()
        sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sensors?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (permitted()) { if (engine.current == null) openCamera() } else showPermission()
    }

    override fun onStop() {
        trial = null
        clearFrame()
        orientation.disable()
        sensors?.unregisterListener(this)
        cancelCountdown()
        if (engine.isRecording) engine.stopRecording()
        super.onStop()
    }

    override fun onDestroy() {
        engine.shutdown()
        processor.shutdown()
        runCatching { sound.release() }
        super.onDestroy()
    }

    private fun permitted() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private val mode get() = CameraMode.parse(prefs.getString("mode", null))
    private val style get() = Style.parse(prefs.getString("style", null))
    private val aspect get() = if (mode == CameraMode.VIDEO) AspectRatio.NINE_SIXTEEN else AspectRatio.parse(prefs.getString("aspect", null))

    private fun config() = CameraEngine.Config(
        front = prefs.getBoolean("front", false),
        mode = mode,
        capture = CaptureMode.parse(prefs.getString("capture", null)).takeIf { it in listOf(CaptureMode.FAST, CaptureMode.QUALITY, CaptureMode.INSTANT) } ?: CaptureMode.FAST,
        hdr = HdrSetting.parse(prefs.getString("hdr", null)),
        flash = FlashSetting.parse(prefs.getString("flash", null))
    )

    private fun openCamera() {
        blocker.visibility = View.GONE
        frame.setRatio(aspect.w, aspect.h)
        // Bind after layout so the viewport (visible crop = saved crop) matches the new frame.
        frame.post { if (!isDestroyed) engine.open(config()) }
    }

    private fun reopen(change: SharedPreferences.Editor.() -> Unit) {
        if (engine.inFlight > 0 || engine.isRecording) return
        prefs.edit().apply(change).apply()
        ring.dismiss()
        dim.animate().alpha(0.55f).setDuration(120).withEndAction { openCamera() }.start()
        applyPrefsToUi()
    }

    // ---- Engine callbacks ------------------------------------------------------------------

    override fun onStatus(status: CameraEngine.Status) {
        previewEpoch++
        trial = null
        trialFace = null
        lastExit = null
        previewCost = 0
        previewError = null
        clearFrame()
        trackingFace = false
        observation = null
        analysisAt = 0L
        analysisCount = 0
        faceOverlay.show(emptyList())
        when (status) {
            CameraEngine.Status.Opening -> shutter.isEnabled = false
            is CameraEngine.Status.Ready -> {
                blocker.visibility = View.GONE
                dim.animate().alpha(0f).setDuration(260).start()
                shutter.isEnabled = true
                applySession(status.info)
                status.info.notice?.let { toastPill(it) }
            }
            is CameraEngine.Status.Waiting -> { shutter.isEnabled = false; toastPill("Waiting for the camera…") }
            is CameraEngine.Status.Failed -> { shutter.isEnabled = false; showBlocker(status.message, "Retry") { openCamera() } }
        }
    }

    override fun onZoom(ratio: Float, min: Float, max: Float) {
        if (ratio != observedZoom) { trial = null; previewEpoch++; clearFrame("zoom en cours"); observation = null }
        observedZoom = ratio
        zoomRatio = ratio
        if (zoomRange.start != min || zoomRange.endInclusive != max) {
            zoomRange = min..max; presets = zoomPresets(min, max); buildZoomRow()
        }
        highlightZoom()
    }

    override fun onLens(sample: LensSample) {
        lastLens = sample
        updateDirector()
    }

    override fun onFaces(faces: List<RectF>) {
        lastFaces = faces
    }

    private var trackingFace = false
    private var analysisAt = 0L
    private var analysisCount = 0
    private var observation: Observation? = null
    private var guideState = "attente du flux"
    private var decisionAt = 0L

    private var lastExit: String? = null

    private fun missFrame(reason: String) {
        if (composition.showing && frameLock.hold(SystemClock.elapsedRealtime())) {
            guideState = "maintien bref · $reason"
            return
        }
        clearFrame(reason)
    }

    private fun clearFrame(reason: String = "réinitialisé") {
        if (composition.showing && reason != "réinitialisé") lastExit = reason
        frameLock.reset()
        composition.show(null)
        guideState = reason
        decisionAt = SystemClock.elapsedRealtime()
    }

    override fun onPreviewFaces(faces: List<RectF>?) {
        trialFace = null
        val now = SystemClock.elapsedRealtime()
        if (faces != null && faces.isEmpty() && trackingFace && now - facesAt < 700 && composition.showing) {
            faceOverlay.show(emptyList())
            return missFrame("visage perdu")
        }
        if (faces == null || faces.isNotEmpty()) facesAt = now
        val occupied = faces == null || faces.isNotEmpty()
        if (occupied != trackingFace) clearFrame(if (occupied) "changement de sujet" else "visage perdu")
        trackingFace = occupied
        if (prefs.getBoolean("director", true)) faceOverlay.show(faces.orEmpty())
        if (faces == null) return clearFrame("projection visage indisponible")
        if (!occupied) return
        val f = faces.singleOrNull() ?: return clearFrame("plusieurs visages")
        if (f.centerX() !in 0f..1f || f.centerY() !in 0f..1f)
            return clearFrame("visage hors viseur")
        val subject = Subject(Aim(f.centerX(), f.centerY()), f.width(), f.height(), true)
        if (trial != null) trialFace = subject
        suggest(subject)
    }

    private var previewEpoch = 0L
    private var previewCost = 0L
    private var previewError: String? = null

    private fun canSamplePreview(): Boolean {
        val info = engine.current ?: return false
        return usePreviewGrid(info.config.mode, info.analysisBound, prefs.getBoolean("director", true),
            engine.ready && hasWindowFocus() && viewFinder.previewStreamState.value == PreviewView.StreamState.STREAMING,
            engine.inFlight > 0 || processor.busy || !shutter.isEnabled)
    }

    // Only the synchronous CameraX view read and downscale run on the UI thread.
    // This serial loop skips captures and discards work from a previous binding or zoom.
    private suspend fun samplePreview() {
        val epoch = previewEpoch
        val start = SystemClock.elapsedRealtime()
        val pixels = try {
            viewFinder.bitmap?.let { frame ->
                try { PreviewGrid.reduce(frame) } finally { frame.recycle() }
            }
        } catch (_: RuntimeException) { null }
        previewCost = SystemClock.elapsedRealtime() - start
        val result = if (pixels == null) null else withContext(Dispatchers.Default) {
            PreviewGrid.analyse(pixels)
        }
        if (epoch != previewEpoch || !canSamplePreview()) return
        previewError = when {
            result == null -> "lecture viseur indisponible"
            SystemClock.elapsedRealtime() - start > 450 -> "lecture viseur tardive"
            else -> null
        }
        if (result == null || previewError != null) {
            if (!trackingFace) missFrame("viseur sans résultat")
            return
        }
        // Deliberately bypass onScene: the fallback cannot drive HDR or photo settings.
        onAnalysis(result)
    }

    override fun onAnalysis(observation: Observation) {
        analysisCount++
        analysisAt = SystemClock.elapsedRealtime()
        this.observation = observation
        trial?.let { run ->
            if (analysisAt > trialStart + 12000) {
                trial = null
                toastPill("Essai incomplet")
            } else if (analysisAt >= trialStart && hasWindowFocus() && engine.inFlight == 0 && !processor.busy) {
                val recent = trackingFace && analysisAt - facesAt < 700
                val face = trialFace.takeIf { recent }
                run.sample(observation, face, recent && face == null, analysisAt)?.let {
                    trialReports[run.scene] = it
                    trial = null
                    trialFace = null
                    toastPill("Essai terminé · Camera Lab")
                }
            }
        }
        if (trackingFace && analysisAt - facesAt < 700) return
        if (trackingFace) clearFrame("visage perdu")
        trackingFace = false
        val subject = observation.subject ?: return when (observation.reason) {
            "aucun sujet", "contraste incertain" -> missFrame(observation.reason)
            "sujets multiples" -> {
                // No advice during ambiguity. Keep only the lock for one sample,
                // so the same nearby action can resume without three more reads.
                if (composition.showing && frameLock.hold(analysisAt)) {
                    composition.show(null)
                    lastExit = observation.reason
                    guideState = observation.reason
                    decisionAt = analysisAt
                } else clearFrame(observation.reason)
            }
            else -> clearFrame(observation.reason)
        }
        suggest(subject)
    }

    private fun suggest(subject: Subject) {
        val session = engine.current
        if (session == null || session.config.mode !in CameraEngine.HDR_MODES ||
            !prefs.getBoolean("director", true) || !shutter.isEnabled ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
            return clearFrame("guide inactif")
        val now = SystemClock.elapsedRealtime()
        val light = now - analysisAt < 600 && observation?.backlit(subject) == true
        val next = actionFor(subject, light, zoomRatio, zoomRange.endInclusive,
            lastDecision?.guidance == Guidance.TOO_CLOSE)
        val move = frameLock.refine(subject, next, now)
        val centred = frameLock.centring(now) && move != Move.CENTRE &&
            kotlin.math.abs(subject.p.x - .5f) <= .15f && kotlin.math.abs(subject.p.y - .5f) <= .21f &&
            subject.w in .055f..1f && subject.h in .055f..1f
        if (move == null) return clearFrame(if (centred) "sujet centré" else "sujet sans correction fiable")
        val guide = frameLock.update(subject.p, zoomRatio, zoomRange.endInclusive, now, move, subject.factor())
        decisionAt = now
        guideState = (if (subject.face) "visage" else "objet") + " projeté · " + frameLock.status
        if (guide == null) {
            if (composition.showing) lastExit = if (centred) "sujet centré" else "mouvement ou nouveau conseil"
            composition.show(null)
            return
        }
        val title = if (move == Move.ZOOM) "Zoome à " + zoomLabel(guide.zoom) else move.label
        composition.onTimeout = {
            lastExit = if (guideState.startsWith("maintien")) "suivi perdu" else "flux expiré"
            frameLock.reset()
        }
        composition.show(guide, title)
    }

    private fun labGuide(): DirectorReading {
        val now = SystemClock.elapsedRealtime()
        val info = engine.current
        val stream = if (info != null && !info.analysisBound && info.config.mode in CameraEngine.HDR_MODES) {
            val state = previewError ?: when {
                !prefs.getBoolean("director", true) -> "désactivée"
                analysisCount == 0 -> "en attente"
                now - analysisAt > 950 -> "en pause"
                else -> "active"
            }
            "grille viseur $state ($analysisCount résultats · lecture ${previewCost} ms)"
        } else gridStatus(info?.analysisBound, info?.config?.mode?.let { it.isStill && it.vendorExtension == null } == true,
            analysisCount, now - analysisAt)
        val gate = when {
            !prefs.getBoolean("director", true) -> "désactivé"
            decisionAt == 0L || guideState == "réinitialisé" -> "aucune décision"
            now - decisionAt > GUIDE_TTL -> "décision expirée ($guideState)"
            else -> guideState
        }
        val source = info?.config?.let {
            val side = if (it.front) "avant" else "arrière"
            "${it.mode.label} $side ${zoomLabel(zoomRatio)}"
        } ?: "—"
        val state = if (engine.ready) "viseur actif" else "viseur non prêt"
        val exit = lastExit?.let { " · dernier retrait : $it" }.orEmpty()
        return DirectorReading(now, "$source · $state · $stream · $gate · ${composition.drawState}$exit")
    }

    override fun onScene(stats: SceneStats) {
        lastStats = stats
        updateDirector()
    }

    override fun onRecording(state: CameraEngine.RecordingState) {
        when (state) {
            is CameraEngine.RecordingState.Started -> {
                recordStart = SystemClock.elapsedRealtime()
                shutter.recording = true
                recChip.visibility = View.VISIBLE
                recChip.text = "● 00:00"
                if (!state.audio) toastPill("Recording without sound — microphone access is off")
                setControlsForRecording(true)
            }
            is CameraEngine.RecordingState.Progress -> {
                val s = state.durationMs / 1000
                recChip.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
            }
            is CameraEngine.RecordingState.Finished -> {
                shutter.recording = false
                recChip.visibility = View.GONE
                setControlsForRecording(false)
                playSound(MediaActionSound.STOP_VIDEO_RECORDING)
                if (state.uri != null) { lastPhoto = state.uri; loadThumbnail(state.uri, video = true) }
                if (state.error != null && state.uri == null) toastPill("Video couldn't be saved")
            }
        }
    }

    // ---- AI Director ---------------------------------------------------------------------

    private var lastDirectorUpdate = 0L
    private fun updateDirector() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDirectorUpdate < 200) return
        lastDirectorUpdate = now
        val lens = lastLens
        val advice = lens?.let { adviceFilter.update(engine.adviceFor(it)).let { a -> listOfNotNull(a) } } ?: emptyList()
        val d = Director.decide(DirectorInput(
            lastStats, lens?.exposureNs, lens?.iso, lens?.let { engine.lensFor(it)?.let { 1.8f } } ?: 1.8f,
            lastFaces, if (prefs.getBoolean("level", true)) roll else null, lens?.focusDiopters, advice, mode.label
        ))
        lastDecision = d
        val director = prefs.getBoolean("director", true) && mode != CameraMode.VIDEO
        val scene = sceneDebounce.update(d.scene)
        val sceneText = if (director) scene?.label.orEmpty() else ""
        if (sceneChip.text != sceneText) {
            sceneChip.text = sceneText
            sceneChip.animate().alpha(if (sceneText.isEmpty()) 0f else 1f).setDuration(220).start()
        }
        val g = if (director && mode !in CameraEngine.HDR_MODES) guideDebounce.update(d.guidance) else null
        val text = g?.text.orEmpty()
        if (guidance.text != text) {
            guidance.text = text
            guidance.animate().alpha(if (text.isEmpty()) 0f else 1f).setDuration(220).start()
            guidance.tag = g
        }
        val hdrOn = engine.current?.ultraHdr == true && HdrSetting.parse(prefs.getString("hdr", null)) != HdrSetting.OFF
        val active = hdrOn && (HdrSetting.parse(prefs.getString("hdr", null)) == HdrSetting.ON || d.hdrActive)
        styleHdrChip(active)
    }

    // ---- Capture ---------------------------------------------------------------------------

    private fun onShutter() {
        if (!permitted()) return showPermission()
        if (mode == CameraMode.VIDEO) return toggleRecording()
        if (countdownJob != null) return cancelCountdown()
        val seconds = TimerSetting.parse(prefs.getString("timer", null)).seconds
        if (seconds > 0) startCountdown(seconds) else takePhoto()
    }

    private fun startCountdown(seconds: Int) {
        var left = seconds
        countdown.visibility = View.VISIBLE
        val tick = object : Runnable {
            override fun run() {
                if (left == 0) { countdown.visibility = View.GONE; countdownJob = null; takePhoto(); return }
                countdown.text = left.toString()
                countdown.scaleX = 1.4f; countdown.scaleY = 1.4f; countdown.alpha = 1f
                countdown.animate().scaleX(1f).scaleY(1f).alpha(0.6f).setDuration(800).start()
                countdown.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                left--
                countdown.postDelayed(this, 1000)
            }
        }
        countdownJob = tick
        tick.run()
    }

    private fun cancelCountdown() {
        countdownJob?.let { countdown.removeCallbacks(it) }
        countdownJob = null
        countdown.visibility = View.GONE
    }

    private fun finishParams(): FinishParams? {
        val m = mode
        val st = if (m == CameraMode.SOCIAL && style == Style.NATURAL) Style.VIVID else style
        val hdr = HdrSetting.parse(prefs.getString("hdr", null))
        return when (m) {
            CameraMode.PHOTO, CameraMode.SOCIAL -> FinishParams(
                style = st,
                hdrStrength = when (hdr) { HdrSetting.OFF -> 0f; HdrSetting.ON -> 1f; HdrSetting.AUTO -> lastDecision?.hdrStrength ?: 0.6f }
            )
            // Vendor multi-frame output is already tone-mapped: apply colour style only, gently.
            CameraMode.NIGHT, CameraMode.PORTRAIT -> FinishParams(style = st, hdrStrength = 0.2f, autoContrast = false, sharpen = 0.1f)
            else -> null
        }
    }

    private fun takePhoto() {
        val params = finishParams()
        val m = mode
        val accepted = engine.capture(deviceRotation, onStarted = { playShutterFeedback(); if (m == CameraMode.NIGHT) toastPill("Hold still…") },
            onProgress = { pct -> toastPill("Processing $pct%") }) { still, error ->
            shutter.busy = engine.inFlight > 0 || processor.busy
            shutter.isEnabled = engine.canQueue
            if (still == null) { toastPill(if (error == "CAPTURE_3") "Camera closed before the photo was taken" else "Couldn't take the photo"); return@capture }
            lastOutcome = still.record
            session.add(still.record)
            if (still.savedUri != null) { lastPhoto = still.savedUri; loadThumbnail(still.savedUri); return@capture }
            val bytes = still.bytes ?: return@capture
            previewThumbnail(bytes, still.rotationDegrees)
            thumbBusy.visibility = View.VISIBLE
            processor.submit(NovaProcessor.Job(bytes, still.rotationDegrees, params, photoName(System.currentTimeMillis()), m.label)) { out ->
                runOnUiThread {
                    thumbBusy.visibility = if (processor.busy) View.VISIBLE else View.GONE
                    shutter.busy = engine.inFlight > 0 || processor.busy
                    if (out.uri != null) { lastPhoto = out.uri; loadThumbnail(out.uri) } else toastPill("Couldn't save the photo")
                    if (out.processed && out.hdr && (lastDecision?.hdrActive == true)) toastPill("Nova HDR")
                }
            }
        }
        if (!accepted) return
        shutter.busy = true
        shutter.isEnabled = engine.canQueue
    }

    private fun toggleRecording() {
        if (engine.isRecording) { engine.stopRecording(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("askedAudio", false)) {
            prefs.edit().putBoolean("askedAudio", true).apply()
            requestAudio.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (engine.startRecording(deviceRotation)) playSound(MediaActionSound.START_VIDEO_RECORDING)
    }

    private fun setControlsForRecording(rec: Boolean) {
        for (v in listOf<View>(modeScroll, flip, thumb, aspectChip, timerChip, styleChip)) v.animate().alpha(if (rec) 0f else 1f).setDuration(200).start()
        modeScroll.isEnabled = !rec
    }

    private fun playShutterFeedback() {
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        dim.animate().cancel()
        dim.alpha = 0.65f
        dim.animate().alpha(0f).setDuration(200).start()
        playSound(MediaActionSound.SHUTTER_CLICK)
    }

    private fun playSound(which: Int) {
        val audio = getSystemService(AudioManager::class.java)
        if (shouldPlayShutterSound(CameraInfo.mustPlayShutterSound(), audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL)) runCatching { sound.play(which) }
    }

    private fun previewThumbnail(bytes: ByteArray, rotation: Int) {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                runCatching {
                    val o = BitmapFactory.Options().apply { inSampleSize = 16 }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)?.let { rotate(it, rotation) }
                }.getOrNull()
            }
            if (bmp != null) popThumb(bmp)
        }
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap = if (deg == 0) b else
        Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(deg.toFloat()) }, true)

    private fun loadThumbnail(uri: Uri, video: Boolean = false) {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { runCatching { contentResolver.loadThumbnail(uri, android.util.Size(192, 192), null) }.getOrNull() }
            if (bmp != null) popThumb(bmp)
        }
    }

    private fun popThumb(b: Bitmap) {
        thumb.setImageBitmap(b)
        thumb.scaleX = 0.6f; thumb.scaleY = 0.6f
        thumb.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.repeatCount == 0 && shutter.isEnabled) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA) true
        else super.onKeyUp(keyCode, event)

    // ---- Level sensor ----------------------------------------------------------------------

    override fun onSensorChanged(event: SensorEvent) {
        val gx = event.values[0]; val gy = event.values[1]
        val angle = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        val nearest = Math.round(angle / 90f) * 90f
        val r = angle - nearest
        roll = r
        if (prefs.getBoolean("level", true) && mode != CameraMode.VIDEO) {
            levelView.roll = -r
            val lvl = abs(r) < 1f
            if (lvl && !wasLevel) levelView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            wasLevel = lvl
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---- Gestures ----------------------------------------------------------------------

    private fun installGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomAnim?.cancel()
                zoomRatio = (zoomRatio * d.scaleFactor).coerceIn(zoomRange.start, zoomRange.endInclusive)
                engine.setZoom(zoomRatio)
                return true
            }
        })
        var swipeX = 0f
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean { evStart = engine.exposureIndex; dragAccum = 0f; swipeX = 0f; return true }
            override fun onSingleTapUp(e: MotionEvent): Boolean { focusAt(e.x, e.y, false); return true }
            override fun onLongPress(e: MotionEvent) { focusAt(e.x, e.y, true); viewFinder.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
            override fun onDoubleTap(e: MotionEvent): Boolean { engine.resetFocus(); engine.setExposureIndex(0); ring.dismiss(); return true }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scale.isInProgress) return false
                if (ring.visible && abs(dy) > abs(dx)) {
                    val info = engine.current ?: return false
                    dragAccum += dy
                    val index = evIndexForDrag(evStart, dragAccum, px(12f), info.evRange)
                    if (index != engine.exposureIndex) {
                        engine.setExposureIndex(index)
                        ring.label = evLabel(index, info.evStep.numerator, info.evStep.denominator)
                        viewFinder.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    ring.scheduleHide()
                    return true
                }
                swipeX += dx
                return false
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) > abs(vy) * 1.5f && abs(vx) > 900 && !ring.visible) { switchMode(if (vx < 0) 1 else -1); return true }
                return false
            }
        })
        viewFinder.setOnTouchListener { v, event ->
            scale.onTouchEvent(event)
            if (!scale.isInProgress) gestures.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }

    private fun focusAt(x: Float, y: Float, lock: Boolean) {
        val info = engine.current ?: return
        ring.locked = lock
        ring.label = evLabel(engine.exposureIndex, info.evStep.numerator, info.evStep.denominator)
        ring.show(x, y)
        engine.focus(x, y, lock) { ok -> if (ok == false) ring.label = "Can't focus" }
    }

    // ---- Modes -----------------------------------------------------------------------------

    private fun switchMode(delta: Int) {
        val modes = engine.current?.modes ?: return
        val i = modes.indexOf(mode)
        val next = modes.getOrNull(i + delta) ?: return
        selectMode(next)
    }

    private fun selectMode(m: CameraMode) {
        if (m == mode || engine.isRecording) return
        modeRow.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        reopen {
            putString("mode", m.name)
            if (m == CameraMode.SOCIAL && !prefs.contains("aspectSocialSet")) { putString("aspect", AspectRatio.FOUR_FIVE.name); putBoolean("aspectSocialSet", true) }
        }
    }

    private fun buildModeRow(modes: List<CameraMode>) {
        modeRow.removeAllViews()
        for (m in modes) {
            val t = TextView(this).apply {
                text = m.label.uppercase(Locale.US); textSize = 13f; letterSpacing = 0.12f
                setPadding(dp(14), dp(8), dp(14), dp(8))
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (m == mode) Nova.ACCENT else 0xCCFFFFFF.toInt())
                setOnClickListener { selectMode(m) }
                tag = m
            }
            modeRow.addView(t)
        }
        modeRow.post {
            val sel = (0 until modeRow.childCount).map { modeRow.getChildAt(it) }.firstOrNull { it.tag == mode } ?: return@post
            modeScroll.smoothScrollTo(sel.left + sel.width / 2 - modeScroll.width / 2, 0)
        }
    }

    // ---- Zoom ------------------------------------------------------------------------------

    private fun animateZoomTo(target: Float) {
        zoomAnim?.cancel()
        // Interpolate in log space: equal visual steps between lens stops.
        val a = Math.log(zoomRatio.toDouble()); val b = Math.log(target.toDouble())
        zoomAnim = animateFloat(0f, 1f, 260) { t -> engine.setZoom(Math.exp(a + (b - a) * t).toFloat()) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        if (presets.size < 2) return
        for (ratio in presets) {
            val chip = TextView(this).apply {
                tag = ratio; gravity = Gravity.CENTER; textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            zoomRow.addView(chip, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        // Tap a chip = animated jump; drag across the row = continuous logarithmic dial.
        var downX = 0f; var startZoom = 1f; var dragging = false; var lastTick = 0f
        zoomRow.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; startZoom = zoomRatio; dragging = false; lastTick = zoomRatio }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && abs(e.x - downX) > dp(10)) dragging = true
                    if (dragging) {
                        zoomAnim?.cancel()
                        val z = zoomForDial(startZoom, e.x - downX, dp(110).toFloat(), zoomRange.start, zoomRange.endInclusive)
                        engine.setZoom(z)
                        val crossed = presets.any { p -> (lastTick - p) * (z - p) < 0 }
                        if (crossed) zoomRow.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        lastTick = z
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) {
                    val hit = (0 until zoomRow.childCount).map { zoomRow.getChildAt(it) }.firstOrNull { e.x >= it.left && e.x <= it.right }
                    (hit?.tag as? Float)?.let { animateZoomTo(it); zoomRow.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                }
            }
            true
        }
        highlightZoom()
        rotateIcons(iconAngle, animate = false)
    }

    private fun highlightZoom() {
        if (presets.isEmpty()) return
        val active = activePreset(zoomRatio, presets)
        val shown = active ?: presets.lastOrNull { it <= zoomRatio } ?: presets.first()
        for (i in 0 until zoomRow.childCount) {
            val chip = zoomRow.getChildAt(i) as TextView
            val ratio = chip.tag as Float
            val selected = ratio == shown
            chip.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (selected) 0x99000000.toInt() else Nova.CHIP) }
            chip.setTextColor(if (selected) Nova.ACCENT else Color.WHITE)
            chip.text = if (selected) zoomLabel(if (active == null) zoomRatio else ratio) else zoomLabel(ratio).removeSuffix("×")
            chip.scaleX = if (selected) 1.12f else 0.9f; chip.scaleY = chip.scaleX
        }
    }

    // ---- Styles ----------------------------------------------------------------------------

    private fun buildStyleRow() {
        styleRow.removeAllViews()
        for (s in Style.entries) {
            val t = TextView(this).apply {
                text = s.label; textSize = 12f; gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener {
                    prefs.edit().putString("style", s.name).apply()
                    applyPrefsToUi(); performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                tag = s
            }
            styleRow.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginEnd = dp(6) })
        }
    }

    /** Live style preview: an approximating colour matrix on the (TextureView) viewfinder layer. */
    private fun applyStylePreview(s: Style) {
        val m = ColorMatrix()
        m.setSaturation(if (s.mono) 0f else s.saturation)
        val w = s.warmth * 1.6f
        m.postConcat(ColorMatrix(floatArrayOf(1 + w, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1 - w, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
        val c = 1f + (s.contrast - 1f) * 1.4f + (s.detail - 1f) * 0.12f
        val t = 128f * (1 - c) + s.keyStops * 25f
        m.postConcat(ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        viewFinder.setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = ColorMatrixColorFilter(m) })
    }

    // ---- Settings & lab -------------------------------------------------------------------

    private fun showSettings(before: DirectorReading = labGuide()) {
        val info = engine.current
        val items = mutableListOf<Pair<String, () -> Unit>>()
        val cap = CaptureMode.parse(prefs.getString("capture", null))
        items += "Capture priority: ${cap.label}" to {
            val modes = info?.captureModes ?: listOf(CaptureMode.FAST, CaptureMode.QUALITY)
            reopen { putString("capture", modes[(modes.indexOf(cap) + 1).mod(modes.size)].name) }
        }
        items += "Grid: ${onOff("grid", false)}" to { toggle("grid", false, before) }
        items += "Level: ${onOff("level", true)}" to { toggle("level", true, before) }
        items += "AI Director: ${onOff("director", true)}" to { toggle("director", true, before) }
        items += "Camera lab (measurements & diagnostics)" to { showLab(before) }
        android.app.AlertDialog.Builder(this).setTitle("NovaCamera")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setPositiveButton("Done", null).show()
    }

    private fun onOff(key: String, def: Boolean) = if (prefs.getBoolean(key, def)) "On" else "Off"
    private fun toggle(key: String, def: Boolean, before: DirectorReading) {
        prefs.edit().putBoolean(key, !prefs.getBoolean(key, def)).apply(); applyPrefsToUi(); showSettings(before)
    }

    private var trial: TrackingTrial? = null
    private var trialStart = 0L
    private var trialFace: Subject? = null
    private val trialReports = sortedMapOf<Int, String>()

    private fun chooseTrial() {
        android.app.AlertDialog.Builder(this).setTitle("Essai hors ligne · 1×")
            .setItems(TrackingTrial.names.toTypedArray()) { _, scene ->
                val prompt = when (scene) {
                    0 -> "Place un objet isolé au quart gauche de l’écran."
                    1 -> "Place un seul visage au quart gauche de l’écran."
                    else -> "Vise deux objets de même importance sur un fond chargé, sans visage."
                }
                android.app.AlertDialog.Builder(this).setTitle(TrackingTrial.names[scene])
                    .setMessage("$prompt Garde le téléphone fixe jusqu’au message de fin. Le modèle reste invisible. Aucune image enregistrée.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Démarrer") { _, _ ->
                        trialReports.remove(scene)
                        trialFace = null
                        trialStart = SystemClock.elapsedRealtime() + 1500
                        val run = TrackingTrial(scene)
                        trial = run
                        lifecycleScope.launch {
                            delay(13500)
                            if (trial === run) {
                                trial = null
                                trialFace = null
                                toastPill("Essai incomplet · trop peu de données")
                            }
                        }
                    }.show()
            }.show()
    }

    private fun showLab(before: DirectorReading) {
        trial = null
        val entry = labGuide()
        val text = buildString {
            appendLine("Director · avant réglages")
            appendLine(before.text)
            appendLine()
            if (trialReports.isNotEmpty()) {
                appendLine("Essai · cible attendue ou abstention /12 · cadres · pertes")
                trialReports.values.forEach { appendLine(it) }
                appendLine()
            }
            appendLine("Director · ouverture Lab (+${entry.at - before.at} ms)")
            appendLine(entry.text)
            appendLine()
            engine.current?.let { i ->
                appendLine("Camera ${i.cameraId} · ${i.config.mode.label} · ${i.config.capture.label}")
                appendLine("Ultra HDR ${if (i.ultraHdr) "on" else "off"} · faces ${if (i.faceDetection) "on" else "off"} · instant ${i.instant}")
                i.videoQuality?.let { appendLine("Video $it, stabilised") }
            }
            lastDecision?.let { appendLine("Scene ${it.scene} · EV100 ${it.ev100?.let { e -> String.format(Locale.US, "%.1f", e) } ?: "?"} · HDR strength ${String.format(Locale.US, "%.2f", it.hdrStrength)}") }
            if (engine.current?.analysisBound == true) lastStats?.let { appendLine(String.format(Locale.US, "Preview range %.1f stops · clipped %.1f%%", it.rangeStops, it.clippedFraction * 100)) }
            appendLine()
            for (r in session.report()) {
                appendLine("${r.mode} — ${r.attempts} shots, ${r.failures} failed")
                r.shutterLag?.let { appendLine(String.format(Locale.US, "  shutter lag median %.0f ms · p95 %.0f", it.median, it.p95)) }
            }
        }
        android.app.AlertDialog.Builder(this).setTitle("Camera lab").setMessage(text)
            .setPositiveButton("Close", null)
            .apply {
                if (dev.novacamera.probe.BuildConfig.DEBUG && mode == CameraMode.PHOTO &&
                    prefs.getBoolean("director", true) && kotlin.math.abs(zoomRatio - 1f) < .01f)
                    setNegativeButton("Essai A/B") { _, _ -> chooseTrial() }
            }
            .setNeutralButton("Diagnostics") { _, _ -> startActivity(Intent(this, MainActivity::class.java)) }
            .show()
    }

    // ---- Session-dependent UI ---------------------------------------------------------------

    private fun applySession(info: CameraEngine.SessionInfo) {
        buildModeRow(info.modes)
        flash.visibility = if (info.hasFlash && mode != CameraMode.VIDEO) View.VISIBLE else View.INVISIBLE
        flash.setImageResource(when (info.config.flash) { FlashSetting.OFF -> R.drawable.ic_flash_off; FlashSetting.AUTO -> R.drawable.ic_flash_auto; FlashSetting.ON -> R.drawable.ic_flash })
        hdrChip.visibility = if (info.ultraHdr || mode in CameraEngine.HDR_MODES) View.VISIBLE else View.GONE
        flip.isEnabled = info.canFlip; flip.alpha = if (info.canFlip) 1f else 0.4f
        shutter.video = mode == CameraMode.VIDEO
        if (mode == CameraMode.VIDEO) toastPill("Video · ${info.videoQuality ?: "HD"} · stabilised")
        applyPrefsToUi()
    }

    private fun applyPrefsToUi() {
        grid.visibility = if (prefs.getBoolean("grid", false)) View.VISIBLE else View.GONE
        levelView.visibility = if (prefs.getBoolean("level", true) && mode != CameraMode.VIDEO) View.VISIBLE else View.GONE
        if (!prefs.getBoolean("director", true)) { clearFrame(); guidance.alpha = 0f; sceneChip.alpha = 0f; faceOverlay.show(emptyList()) }
        hdrChip.text = HdrSetting.parse(prefs.getString("hdr", null)).label.replace("HDR ", "HDR\u2009")
        timerChip.text = TimerSetting.parse(prefs.getString("timer", null)).let { if (it == TimerSetting.OFF) "⏱" else "⏱ ${it.label}" }
        aspectChip.text = aspect.label
        aspectChip.visibility = if (mode == CameraMode.VIDEO) View.INVISIBLE else View.VISIBLE
        val s = style
        styleChip.text = s.label
        styleChip.visibility = if (mode == CameraMode.RAW || mode == CameraMode.VIDEO) View.INVISIBLE else View.VISIBLE
        for (i in 0 until styleRow.childCount) {
            val t = styleRow.getChildAt(i) as TextView
            val sel = t.tag == s
            t.background = GradientDrawable().apply { cornerRadius = px(16f); setColor(if (sel) Nova.ACCENT else Nova.CHIP) }
            t.setTextColor(if (sel) 0xFF0C1012.toInt() else Color.WHITE)
        }
        applyStylePreview(if (mode == CameraMode.RAW || mode == CameraMode.VIDEO) Style.NATURAL.copyNeutral() else if (mode == CameraMode.SOCIAL && s == Style.NATURAL) Style.VIVID else s)
    }

    /** Neutral preview for modes that save the ISP rendering untouched. */
    private fun Style.copyNeutral(): Style = this

    private fun styleHdrChip(active: Boolean) {
        hdrChip.background = GradientDrawable().apply {
            cornerRadius = px(14f)
            setColor(if (active) Nova.ACCENT else Nova.CHIP)
        }
        hdrChip.setTextColor(if (active) 0xFF0C1012.toInt() else Color.WHITE)
    }

    // ---- Permission & messages -----------------------------------------------------------

    private fun showPermission() {
        shutter.isEnabled = false
        val text = if (asked) "Camera access is off. Allow it in Settings to take photos."
            else "NovaCamera needs camera access to take photos. Photos stay on your phone."
        showBlocker(text, if (asked) "Open Settings" else "Allow camera") {
            if (asked && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            } else { asked = true; requestCamera.launch(Manifest.permission.CAMERA) }
        }
    }

    private fun showBlocker(message: String, action: String, onAction: () -> Unit) {
        blockerText.text = message; blockerAction.text = action
        blockerAction.setOnClickListener { onAction() }
        blocker.visibility = View.VISIBLE
    }

    private fun toastPill(text: String) {
        status.text = text
        status.animate().cancel()
        status.alpha = 1f; status.visibility = View.VISIBLE
        status.animate().alpha(0f).setStartDelay(1800).setDuration(400).start()
    }

    // ---- Layout ----------------------------------------------------------------------------

    private fun rotateIcons(angle: Float, animate: Boolean = true) {
        val views = listOf<View>(thumb, flip, flash, hdrChip, timerChip, aspectChip, styleChip) + (0 until zoomRow.childCount).map { zoomRow.getChildAt(it) }
        val target = shortestRotation(iconAngle, angle)
        iconAngle = target
        for (v in views) if (animate) v.animate().rotation(target).setDuration(240).start() else v.rotation = target
    }

    private fun pill(text: String, size: Float = 12f) = TextView(this).apply {
        this.text = text; textSize = size; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(12), 0, dp(12), 0)
        background = GradientDrawable().apply { cornerRadius = px(14f); setColor(Nova.CHIP) }
        isClickable = true; isFocusable = true
    }

    private fun iconButton(icon: Int, description: String, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon); contentDescription = description; background = null
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))

        // Top bar.
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(4), dp(10), dp(4)) }
        flash = iconButton(R.drawable.ic_flash_off, "Flash") {
            val info = engine.current ?: return@iconButton
            val next = info.config.flash.next()
            prefs.edit().putString("flash", next.name).apply(); engine.setFlash(next)
            engine.current?.let { applySession(it) }; toastPill(next.label)
        }
        hdrChip = pill("HDR Auto").apply {
            contentDescription = "HDR"
            setOnClickListener {
                val next = HdrSetting.parse(prefs.getString("hdr", null)).next()
                reopen { putString("hdr", next.name) }; toastPill(next.label)
            }
        }
        timerChip = pill("⏱").apply { contentDescription = "Timer"; setOnClickListener {
            val next = TimerSetting.parse(prefs.getString("timer", null)).next()
            prefs.edit().putString("timer", next.name).apply(); applyPrefsToUi(); toastPill("Timer ${next.label}") } }
        aspectChip = pill("3:4").apply { contentDescription = "Aspect ratio"; setOnClickListener { reopen { putString("aspect", aspect.next().name) } } }
        val settings = iconButton(R.drawable.ic_lab, "Settings") { showSettings() }
        styleChip = pill("Natural").apply {
            contentDescription = "Photographic style"
            setOnClickListener {
                val show = styleScroll.visibility != View.VISIBLE
                styleScroll.visibility = if (show) View.VISIBLE else View.GONE
                styleScroll.alpha = 0f; styleScroll.animate().alpha(1f).setDuration(200).start()
            }
        }
        top.addView(flash, LinearLayout.LayoutParams(dp(44), dp(44)))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(hdrChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)))
        top.addView(timerChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(8) })
        top.addView(aspectChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(8) })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(settings, LinearLayout.LayoutParams(dp(44), dp(44)))
        column.addView(top, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Viewfinder stage.
        val stage = FrameLayout(this)
        frame = AspectFrame(this, 3, 4).apply {
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, px(10f)) }
            clipToOutline = true
        }
        viewFinder = PreviewView(this).apply {
            // COMPATIBLE (TextureView) so the live style preview can tint the layer.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = "Viewfinder. Tap to focus, hold to lock, drag to adjust brightness, pinch to zoom, swipe to change mode."
        }
        composition = CompositionOverlay(this)
        grid = GridOverlay(this); levelView = LevelView(this); faceOverlay = FaceOverlay(this); ring = FocusRing(this)
        dim = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
        countdown = TextView(this).apply {
            textSize = 96f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; visibility = View.GONE
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); setShadowLayer(18f, 0f, 0f, Color.BLACK)
        }
        for (v in listOf(viewFinder, grid, levelView, faceOverlay, composition, ring, dim, countdown)) frame.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        stage.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        sceneChip = pill("").apply { alpha = 0f; setTextColor(Nova.MINT); isClickable = false }
        stage.addView(sceneChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26), Gravity.TOP or Gravity.START).apply { topMargin = dp(10); marginStart = dp(12) })
        recChip = pill("● 00:00", 13f).apply { visibility = View.GONE; background = GradientDrawable().apply { cornerRadius = px(14f); setColor(Nova.RED) } }
        stage.addView(recChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(10) })
        status = pill("").apply { alpha = 0f; isClickable = false }
        stage.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(46) })
        guidance = pill("", 13f).apply {
            alpha = 0f; setTextColor(0xFF0C1012.toInt())
            background = GradientDrawable().apply { cornerRadius = px(14f); setColor(0xE6FFD479.toInt()) }
            setOnClickListener { if (tag == Guidance.LOW_LIGHT && engine.current?.modes?.contains(CameraMode.NIGHT) == true) selectMode(CameraMode.NIGHT) }
        }
        stage.addView(guidance, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(64) })
        zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(6), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply { cornerRadius = px(24f); setColor(0x33000000) } }
        stage.addView(zoomRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12) })
        column.addView(stage, LinearLayout.LayoutParams(MATCH, 0, 1f))

        // Styles strip + mode carousel.
        styleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), 0, dp(16), 0) }
        styleScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(styleRow); visibility = View.GONE }
        column.addView(styleScroll, LinearLayout.LayoutParams(MATCH, dp(40)).apply { topMargin = dp(8) })
        modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        modeScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(modeRow); isFillViewport = true }
        column.addView(modeScroll, LinearLayout.LayoutParams(MATCH, dp(40)).apply { topMargin = dp(4) })

        // Bottom row.
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(26), dp(8), dp(26), dp(18)) }
        val thumbFrame = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = px(12f); setColor(0xFF1C2326.toInt()) }
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, px(12f)) }
            clipToOutline = true; contentDescription = "Gallery"
            setOnClickListener { startActivity(Intent(this@CameraActivity, GalleryActivity::class.java)) }
        }
        thumbBusy = View(this).apply {
            background = GradientDrawable().apply { cornerRadius = px(12f); setStroke(dp(2), Nova.MINT); setColor(Color.TRANSPARENT) }
            visibility = View.GONE
        }
        thumbFrame.addView(thumb, FrameLayout.LayoutParams(MATCH, MATCH)); thumbFrame.addView(thumbBusy, FrameLayout.LayoutParams(MATCH, MATCH))
        shutter = ShutterButton(this).apply { isEnabled = false; setOnClickListener { onShutter() } }
        flip = iconButton(R.drawable.ic_flip, "Switch camera") {
            val info = engine.current ?: return@iconButton
            if (!info.canFlip) return@iconButton
            flip.animate().rotationBy(180f).setDuration(280).start()
            reopen { putBoolean("front", !info.config.front) }
        }
        flip.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1C2326.toInt()) }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        left.addView(thumbFrame, LinearLayout.LayoutParams(dp(54), dp(54)))
        bottom.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(shutter, LinearLayout.LayoutParams(dp(80), dp(80)))
        val right = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        right.addView(flip, LinearLayout.LayoutParams(dp(50), dp(50)))
        bottom.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(bottom, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        top.addView(styleChip, top.childCount - 2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(8) })

        blocker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(0xF20C1012.toInt())
            setPadding(dp(32), dp(32), dp(32), dp(32)); visibility = View.GONE; isClickable = true
        }
        blockerText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 17f; gravity = Gravity.CENTER }
        blockerAction = pill("Retry", 16f).apply { setPadding(dp(22), 0, dp(22), 0) }
        blocker.addView(blockerText, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        blocker.addView(blockerAction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { topMargin = dp(18) })
        root.addView(blocker, FrameLayout.LayoutParams(MATCH, MATCH))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            column.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        buildStyleRow()
        installGestures()
        return root
    }

    private fun dp(value: Int) = px(value.toFloat()).toInt()

    private companion object { const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT }
}
