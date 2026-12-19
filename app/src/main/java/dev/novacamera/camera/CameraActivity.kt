package dev.novacamera.camera

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Size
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
import dev.novacamera.probe.LensSample
import dev.novacamera.probe.MainActivity
import dev.novacamera.probe.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * NovaCamera's main photo screen (M1). Portrait-locked UI whose controls rotate to stay
 * upright; capture orientation follows the physical device via [OrientationEventListener].
 */
class CameraActivity : ComponentActivity(), CameraEngine.Callbacks {
    private lateinit var prefs: SharedPreferences
    private lateinit var engine: CameraEngine
    private lateinit var viewFinder: PreviewView
    private lateinit var frame: AspectFrame
    private lateinit var ring: FocusRing
    private lateinit var shutter: ShutterButton
    private lateinit var thumb: ImageView
    private lateinit var flip: ImageButton
    private lateinit var flash: ImageButton
    private lateinit var lab: ImageButton
    private lateinit var modeChip: TextView
    private lateinit var hdrChip: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var status: TextView
    private lateinit var blocker: LinearLayout
    private lateinit var blockerText: TextView
    private lateinit var blockerAction: TextView
    private lateinit var flashOverlay: View

    private val session = CaptureSession()
    private val adviceFilter = AdviceFilter()
    private lateinit var advice: TextView
    private var lastOutcome: CameraEngine.CaptureOutcome? = null
    private var lastPhoto: Uri? = null
    private var lastLens: LensSample? = null
    private var deviceRotation = Surface.ROTATION_0
    private var iconAngle = 0f
    private var presets: List<Float> = emptyList()
    private var zoomRatio = 1f
    private var zoomRange = 1f..1f
    private var evStart = 0
    private var dragAccum = 0f
    private var asked = false
    private val sound = MediaActionSound()

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openCamera() else showPermission()
    }

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val rotation = UseCase.snapToSurfaceRotation(degrees)
                if (rotation != deviceRotation) {
                    deviceRotation = rotation
                    rotateIcons(iconRotation(rotation))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("camera", MODE_PRIVATE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        engine = CameraEngine(this, this, viewFinder, this)
        runCatching { sound.load(MediaActionSound.SHUTTER_CLICK) }
    }

    override fun onStart() {
        super.onStart()
        if (orientation.canDetectOrientation()) orientation.enable()
        if (permitted()) {
            if (engine.current == null) openCamera()
        } else showPermission()
    }

    override fun onStop() {
        orientation.disable()
        super.onStop()
    }

    override fun onDestroy() {
        engine.close()
        runCatching { sound.release() }
        super.onDestroy()
    }

    private fun permitted() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun config() = CameraEngine.Config(
        front = prefs.getBoolean("front", false),
        mode = CaptureMode.parse(prefs.getString("mode", null)),
        ultraHdr = prefs.getBoolean("ultraHdr", false),
        flash = FlashSetting.parse(prefs.getString("flash", null))
    )

    private fun openCamera() {
        blocker.visibility = View.GONE
        // Bind after layout so the viewport (visible preview crop) is known.
        viewFinder.post { if (!isDestroyed) engine.open(config()) }
    }

    private fun reopen(change: SharedPreferences.Editor.() -> Unit) {
        if (engine.inFlight > 0) return
        prefs.edit().apply(change).apply()
        ring.dismiss()
        engine.open(config())
    }

    // ---- Engine callbacks -------------------------------------------------------------

    override fun onStatus(status: CameraEngine.Status) {
        when (status) {
            CameraEngine.Status.Opening -> {
                shutter.isEnabled = false
                setStatus("")
            }
            is CameraEngine.Status.Ready -> {
                blocker.visibility = View.GONE
                shutter.isEnabled = true
                applySession(status.info)
                setStatus(status.info.notice.orEmpty())
            }
            is CameraEngine.Status.Waiting -> {
                shutter.isEnabled = false
                setStatus("Waiting for the camera…")
            }
            is CameraEngine.Status.Failed -> {
                shutter.isEnabled = false
                showBlocker(status.message, "Retry") { openCamera() }
            }
        }
    }

    override fun onZoom(ratio: Float, min: Float, max: Float) {
        zoomRatio = ratio
        if (zoomRange.start != min || zoomRange.endInclusive != max) {
            zoomRange = min..max
            presets = zoomPresets(min, max)
            buildZoomRow()
        }
        highlightZoom()
    }

    override fun onLens(sample: LensSample) {
        lastLens = sample
        val shown = adviceFilter.update(engine.adviceFor(sample))
        val text = shown?.text.orEmpty()
        if (advice.text != text) {
            advice.text = text
            advice.animate().alpha(if (text.isEmpty()) 0f else 1f).setDuration(200).start()
        }
    }

    private fun applySession(info: CameraEngine.SessionInfo) {
        modeChip.text = info.config.mode.label
        modeChip.alpha = if (info.modes.size > 1) 1f else 0.5f
        hdrChip.visibility = if (info.ultraHdrSupported) View.VISIBLE else View.GONE
        styleChip(hdrChip, info.config.ultraHdr)
        flash.visibility = if (info.hasFlash) View.VISIBLE else View.INVISIBLE
        flash.setImageResource(when (info.config.flash) {
            FlashSetting.OFF -> R.drawable.ic_flash_off
            FlashSetting.AUTO -> R.drawable.ic_flash_auto
            FlashSetting.ON -> R.drawable.ic_flash
        })
        flash.contentDescription = info.config.flash.label
        flip.isEnabled = info.canFlip
        flip.alpha = if (info.canFlip) 1f else 0.4f
        viewFinder.scaleX = 1f
    }

    // ---- Capture ----------------------------------------------------------------------

    private fun takePhoto() {
        if (!permitted()) return showPermission()
        val vendor = engine.current?.config?.mode?.isVendor == true
        val accepted = engine.capture(deviceRotation, onStarted = {
            playShutterFeedback()
            if (vendor) setStatus("Hold still…")
        }, onProgress = { pct -> setStatus("Processing $pct%") }) { outcome -> onCaptured(outcome) }
        if (!accepted) return
        shutter.busy = engine.inFlight > 0
        shutter.isEnabled = engine.canQueue
    }

    private fun playShutterFeedback() {
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        flashOverlay.animate().cancel()
        flashOverlay.alpha = 0.55f
        flashOverlay.animate().alpha(0f).setDuration(180).start()
        val audio = getSystemService(AudioManager::class.java)
        if (shouldPlayShutterSound(CameraInfo.mustPlayShutterSound(), audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL)) {
            runCatching { sound.play(MediaActionSound.SHUTTER_CLICK) }
        }
    }

    private fun onCaptured(outcome: CameraEngine.CaptureOutcome) {
        lastOutcome = outcome
        shutter.busy = engine.inFlight > 0
        shutter.isEnabled = engine.canQueue
        session.add(outcome.record)
        if (outcome.uri != null) {
            lastPhoto = outcome.uri
            loadThumbnail(outcome.uri)
            setStatus("")
        } else {
            setStatus(if (outcome.error == "CAPTURE_3") "Camera closed before the photo was saved."
                else "Couldn't save the photo. Try again.")
        }
    }

    private fun loadThumbnail(uri: Uri) {
        lifecycleScope.launch {
            val bitmap: Bitmap? = withContext(Dispatchers.IO) {
                runCatching { contentResolver.loadThumbnail(uri, Size(192, 192), null) }.getOrNull()
            }
            if (bitmap != null) thumb.setImageBitmap(bitmap)
            thumb.alpha = 1f
            thumb.scaleX = 0.6f
            thumb.scaleY = 0.6f
            thumb.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }
    }

    private fun openLastPhoto() {
        val uri = lastPhoto ?: return
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(intent) }.onFailure { setStatus("Open the photo in Gallery.") }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.repeatCount == 0 && shutter.isEnabled) takePhoto()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_CAMERA) return true
        return super.onKeyUp(keyCode, event)
    }

    // ---- Gestures: tap = focus+meter, long press = lock, vertical drag = EV, pinch = zoom --

    private fun installGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (zoomRatio * detector.scaleFactor).coerceIn(zoomRange.start, zoomRange.endInclusive)
                zoomRatio = target
                engine.setZoom(target)
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                evStart = engine.exposureIndex
                dragAccum = 0f
                return true
            }
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                focusAt(e.x, e.y, lock = false)
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                focusAt(e.x, e.y, lock = true)
                viewFinder.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (!ring.visible || scale.isInProgress || abs(dy) < abs(dx)) return false
                val info = engine.current ?: return false
                dragAccum += dy
                val index = evIndexForDrag(evStart, dragAccum, px(14f), info.evRange)
                if (index != engine.exposureIndex) {
                    engine.setExposureIndex(index)
                    ring.label = evLabel(index, info.evStep.numerator, info.evStep.denominator)
                    viewFinder.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                ring.scheduleHide()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                engine.resetFocus()
                engine.setExposureIndex(0)
                ring.dismiss()
                return true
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
        engine.focus(x, y, lock) { ok ->
            if (ok == false) ring.label = "Focus not found"
        }
    }

    // ---- Zoom row ---------------------------------------------------------------------

    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        if (presets.size < 2) return
        for (ratio in presets) {
            val chip = chip(zoomLabel(ratio)).apply {
                tag = ratio
                setOnClickListener {
                    engine.setZoom(ratio)
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }
            zoomRow.addView(chip, LinearLayout.LayoutParams(dp(48), dp(36)).apply { marginStart = dp(5); marginEnd = dp(5) })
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
            styleChip(chip, selected)
            chip.text = if (selected && active == null) zoomLabel(zoomRatio) else zoomLabel(ratio)
        }
    }

    // ---- Lab: measured latencies and diagnostics ------------------------------------

    private fun showLab() {
        val text = buildString {
            appendLine("Measured on this phone during this session.")
            engine.current?.let { info ->
                appendLine("Camera ${info.cameraId} · modes: ${info.modes.joinToString { it.label }}")
                appendLine("Ultra HDR ${if (info.ultraHdrSupported) "available" else "not available"} for ${info.config.mode.label}")
                appendLine("Instant via ${when (info.instant) {
                    InstantStrategy.CAMERAX_ZSL -> "CameraX zero-shutter-lag"
                    InstantStrategy.HAL_ZSL_HINT -> "HAL zero-shutter-lag hint"
                    InstantStrategy.NONE -> "— (not supported)"
                }}")
            }
            appendLine()
            val reports = session.report()
            if (reports.isEmpty()) appendLine("No photos yet. Take 10+ per mode for stable numbers.")
            for (r in reports) {
                appendLine("${r.mode} — ${r.attempts} shots, ${r.failures} failed")
                r.shutterLag?.let { appendLine("  shutter lag " + line(it)) }
                r.saved?.let { appendLine("  saved after " + line(it)) }
            }
            lastOutcome?.let { o ->
                appendLine()
                appendLine("Last photo")
                val rec = o.record
                appendLine("  ${rec.mode} · zoom ${rec.zoom?.let(::zoomLabel) ?: "?"} · lens ${rec.physicalId ?: "?"}" +
                    (rec.cropFactor?.let { String.format(java.util.Locale.US, " · digital ×%.1f", it) } ?: ""))
                appendLine("  ISO ${rec.iso ?: "?"} · ${rec.exposureNs?.let { exposureLabel(it) } ?: "?"} · " +
                    "AF ${rec.afState ?: "?"} · focus ${rec.focusDiopters?.let { String.format(java.util.Locale.US, "%.1f dpt", it) } ?: "?"}")
                rec.error?.let { appendLine("  error $it") }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Camera lab")
            .setMessage(text)
            .setPositiveButton("Close", null)
            .setNegativeButton("Export") { _, _ -> exportSession() }
            .setNeutralButton("Diagnostics") { _, _ -> startActivity(Intent(this, MainActivity::class.java)) }
            .show()
    }

    private fun line(s: Summary) = String.format(java.util.Locale.US,
        "median %.0f ms · p95 %.0f · mean %.0f ±%.0f (95%% CI) · n=%d", s.median, s.p95, s.mean, (s.ciHigh - s.ciLow) / 2, s.n)

    /** Shares the session measurements (no photos, names or location) through the system sheet. */
    private fun exportSession() {
        val device = org.json.JSONObject().apply {
            put("model", android.os.Build.MODEL.takeIf { it.matches(Regex("SM-S92[0-9][A-Z0-9/]{0,5}")) } ?: "other")
            put("api", android.os.Build.VERSION.SDK_INT)
        }
        val json = session.export(dev.novacamera.probe.BuildConfig.VERSION_NAME, device)
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = java.io.File(cacheDir, "reports").apply { mkdirs() }
                    val file = java.io.File.createTempFile("nova-session-", ".json", dir)
                    file.writeText(json)
                    androidx.core.content.FileProvider.getUriForFile(this@CameraActivity, "$packageName.reports", file)
                }.getOrNull()
            }
            if (uri == null) return@launch setStatus("Couldn't prepare the export.")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri("NovaCamera session", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(Intent.createChooser(send, "Export camera measurements")) }
        }
    }

    private fun exposureLabel(ns: Long): String =
        if (ns >= 1_000_000_000L) String.format(java.util.Locale.US, "%.1f s", ns / 1e9)
        else "1/" + (1e9 / ns).toInt() + " s"

    // ---- Permission and errors ------------------------------------------------------

    private fun showPermission() {
        shutter.isEnabled = false
        val text = if (asked) "Camera access is off. Allow it in Settings to take photos."
            else "NovaCamera needs camera access to take photos. Photos stay on your phone."
        showBlocker(text, if (asked) "Open Settings" else "Allow camera") {
            if (asked && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            } else {
                asked = true
                requestCamera.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private fun showBlocker(message: String, action: String, onAction: () -> Unit) {
        blockerText.text = message
        blockerAction.text = action
        blockerAction.setOnClickListener { onAction() }
        blocker.visibility = View.VISIBLE
    }

    private fun setStatus(text: String) {
        status.text = text
        status.visibility = if (text.isEmpty()) View.INVISIBLE else View.VISIBLE
    }

    // ---- Layout -----------------------------------------------------------------------

    private fun rotateIcons(angle: Float, animate: Boolean = true) {
        val views = listOf<View>(thumb, flip, flash, lab, modeChip, hdrChip) +
            (0 until zoomRow.childCount).map { zoomRow.getChildAt(it) }
        val target = shortestRotation(iconAngle, angle)
        iconAngle = target
        for (v in views) {
            if (animate) v.animate().rotation(target).setDuration(220).start() else v.rotation = target
        }
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        flash = iconButton(R.drawable.ic_flash_off, "Flash off") {
            val info = engine.current ?: return@iconButton
            val next = info.config.flash.next()
            prefs.edit().putString("flash", next.name).apply()
            engine.setFlash(next)
            engine.current?.let { applySession(it) }
            setStatus(next.label)
        }
        modeChip = chip("Fast").apply {
            contentDescription = "Capture mode"
            setOnClickListener {
                val info = engine.current ?: return@setOnClickListener
                val next = nextMode(info.config.mode, info.modes)
                reopen { putString("mode", next.name) }
            }
        }
        hdrChip = chip("HDR").apply {
            contentDescription = "Ultra HDR"
            visibility = View.GONE
            setOnClickListener {
                val info = engine.current ?: return@setOnClickListener
                reopen { putBoolean("ultraHdr", !info.config.ultraHdr) }
            }
        }
        lab = iconButton(R.drawable.ic_lab, "Camera lab") { showLab() }
        top.addView(flash, LinearLayout.LayoutParams(dp(44), dp(44)))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(modeChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        top.addView(hdrChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginStart = dp(8) })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(lab, LinearLayout.LayoutParams(dp(44), dp(44)))
        column.addView(top, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))

        val stage = FrameLayout(this)
        frame = AspectFrame(this, 3, 4)
        viewFinder = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = "Viewfinder. Tap to focus, hold to lock, drag up or down to adjust brightness, pinch to zoom."
        }
        ring = FocusRing(this)
        flashOverlay = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
        frame.addView(viewFinder, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(flashOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(ring, FrameLayout.LayoutParams(MATCH, MATCH))
        stage.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply { cornerRadius = px(14f); setColor(0x99000000.toInt()) }
            visibility = View.INVISIBLE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        stage.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(10) })
        advice = TextView(this).apply {
            setTextColor(0xFF0C1012.toInt())
            textSize = 13f
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply { cornerRadius = px(14f); setColor(0xE6FFD479.toInt()) }
            alpha = 0f
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        stage.addView(advice, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(60) })
        zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        stage.addView(zoomRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(14) })
        column.addView(stage, LinearLayout.LayoutParams(MATCH, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(18), dp(28), dp(22))
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1C2326.toInt()) }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
            }
            clipToOutline = true
            contentDescription = "Last photo"
            setOnClickListener { openLastPhoto() }
        }
        shutter = ShutterButton(this).apply {
            isEnabled = false
            setOnClickListener { takePhoto() }
        }
        flip = iconButton(R.drawable.ic_flip, "Switch camera") {
            val info = engine.current ?: return@iconButton
            if (!info.canFlip) return@iconButton
            flip.animate().rotationBy(180f).setDuration(260).start()
            reopen { putBoolean("front", !info.config.front) }
        }
        flip.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1C2326.toInt()) }
        bottom.addView(thumb, LinearLayout.LayoutParams(dp(52), dp(52)))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottom.addView(shutter, LinearLayout.LayoutParams(dp(78), dp(78)))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottom.addView(flip, LinearLayout.LayoutParams(dp(52), dp(52)))
        column.addView(bottom, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))

        blocker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF20C1012.toInt())
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            isClickable = true
        }
        blockerText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 17f; gravity = Gravity.CENTER }
        blockerAction = chip("Retry").apply { textSize = 16f; setPadding(dp(22), 0, dp(22), 0) }
        blocker.addView(blockerText, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        blocker.addView(blockerAction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { topMargin = dp(18) })
        root.addView(blocker, FrameLayout.LayoutParams(MATCH, MATCH))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            column.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        installGestures()
        return root
    }

    private fun chip(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        isFocusable = true
        minWidth = dp(48)
        styleChip(this, false)
    }

    private fun styleChip(view: TextView, selected: Boolean) {
        view.background = GradientDrawable().apply {
            cornerRadius = px(18f)
            setColor(if (selected) 0xFFB3F8D1.toInt() else 0x66000000)
        }
        view.setTextColor(if (selected) 0xFF0C1012.toInt() else Color.WHITE)
    }

    private fun iconButton(icon: Int, description: String, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = description
        background = null
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int) = px(value.toFloat()).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
