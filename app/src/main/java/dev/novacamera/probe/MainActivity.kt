package dev.novacamera.probe

import android.Manifest
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.app.AlertDialog
import android.content.res.Configuration
import android.os.PowerManager
import android.view.OrientationEventListener
import androidx.camera.core.UseCase
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val state by viewModels<ProbeState>()
    private lateinit var ui: CameraScreen
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var token = 0L
    private var activeId = "unknown"
    private var previewTime: Long? = null
    private var zoomEvidence = ZoomEvidence()
    private var evidence: CaptureEvidence? = null
    private var zoomPending = false
    private var interrupted = false
    private var cancelPending: (() -> Unit)? = null
    private var deviceRotation: Int? = null
    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) deviceRotation = UseCase.snapToSurfaceRotation(degrees)
            }
        }
    }
    private var canFlip = false
    private var opening = false
    private var open = false
    private var streaming = false
    private val gate = SessionGate()
    private val closeReport = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showCamera()
    }

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else permissionScreen()
    }
    private val saveReport = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val data = state.pendingSave
        state.pendingSave = null
        if (uri != null && data != null) lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                attempt { requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(data.toByteArray()) } } != null
            }
            toast(if (saved) "Report saved" else "Couldn’t save the report. Try another folder.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ui = CameraScreen(this)
        setContentView(ui.root)
        onBackPressedDispatcher.addCallback(this, closeReport)
        ui.shutter.setOnClickListener { takePhoto() }
        ui.settings.setOnClickListener {
            attempt { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        }
        ui.flip.setOnClickListener {
            if (!gate.busy) {
                state.selectedAlias = null
                state.front = !state.front
                release()
                start()
            }
        }
        ui.cameras.setOnClickListener { chooseCamera() }
        ui.view.setOnClickListener {
            state.lastPhoto?.let {
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(it, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (attempt { startActivity(intent) } == null) toast("Open the photo in Gallery.")
            }
        }
        ui.report.setOnClickListener { if (!gate.busy) showReport() }
        state.inventory.observe(this) {
            state.scanFinished()
            ui.report.text = "Report"
            controls()
            if (state.inReport) showReport()
        }
        controls()
    }

    override fun onResume() {
        super.onResume()
        if (orientation.canDetectOrientation()) orientation.enable()
        if (state.inReport && state.inventory.value != null) return
        if (permitted()) start() else permissionScreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ui.arrange(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    override fun onStop() {
        orientation.disable()
        // CameraX still follows the Activity lifecycle. Allow an existing save to
        // finish, without holding the camera open in the background.
        if (gate.busy) interrupted = true else release()
        super.onStop()
    }

    override fun onDestroy() {
        cancelPending?.invoke()
        super.onDestroy()
    }

    private fun chooseCamera() {
        if (gate.busy || !permitted()) return
        val listed = state.inventory.value?.cameras?.filter { it.optBoolean("listed") } ?: return
        val titles = listOf("Default back", "Default front") + listed.map {
            "${it.optString("facing")}  ·  ID ${it.getString("cameraId")}"
        }
        AlertDialog.Builder(this).setTitle("Camera to test")
            .setItems(titles.toTypedArray()) { _, which ->
                if (!gate.busy) {
                    val entry = listed.getOrNull(which - 2)
                    state.front = which == 1 || entry?.optString("facing") == "Front"
                    state.selectedAlias = entry?.getString("cameraId")
                    release()
                    start()
                }
            }.show()
    }

    private fun permitted() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun permissionScreen() {
        release()
        prompt("Allow camera access to test the viewfinder and take a photo. Pictures stay on your phone.", "Allow camera") {
            state.asked = true
            requestCamera.launch(Manifest.permission.CAMERA)
        }
        ui.settings.visibility = if (state.asked) View.VISIBLE else View.GONE
        ui.message.text = if (state.asked) "If no prompt appears, allow Camera in Settings." else "Only camera permission is needed."
    }

    private fun prompt(info: String, label: String, action: () -> Unit) {
        ui.help.text = info
        ui.retry.text = label
        ui.retry.setOnClickListener { action() }
        ui.settings.visibility = View.GONE
        ui.promptContainer.visibility = View.VISIBLE
    }

    private fun release() {
        if (gate.busy) {
            interrupted = true
            cancelPending?.invoke()
            return
        }
        token = gate.reset()
        zoomPending = false
        evidence = null
        opening = false
        open = false
        streaming = false
        camera?.cameraInfo?.cameraState?.removeObservers(this)
        ui.preview.previewStreamState.removeObservers(this)
        camera?.cameraInfo?.zoomState?.removeObservers(this)
        provider?.unbindAll()
        camera = null
        capture = null
        canFlip = false
        ui.lens.text = ""
        ui.zoom.removeAllViews()
        controls()
    }

    private fun controls() {
        ui.shutter.enabledWhen(gate.canCapture && !zoomPending)
        ui.cameras.enabledWhen(state.inventory.value != null && !gate.busy && permitted())
        for (i in 0 until ui.zoom.childCount) ui.zoom.getChildAt(i).enabledWhen(gate.canCapture && !zoomPending)
        ui.flip.enabledWhen(canFlip && !gate.busy)
        ui.view.enabledWhen(state.lastPhoto != null && !gate.busy)
        ui.report.enabledWhen(state.inventory.value != null && !gate.busy)
    }

    private fun start() {
        if (opening || camera != null || state.inReport || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (!permitted()) return permissionScreen()
        if (state.inventory.value == null) {
            ui.report.text = "Scanning…"
        }
        ui.promptContainer.visibility = View.GONE
        ui.message.text = "Starting camera…"
        opening = true
        val session = gate.reset()
        previewTime = null
        token = session
        val future = attempt { ProcessCameraProvider.getInstance(applicationContext) }
            ?: return failure("Couldn’t initialize the camera.")
        future.addListener({
            if (!gate.current(session)) return@addListener
            try {
                val p = future.get()
                provider = p
                val back = attempt { p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) } == true
                val front = attempt { p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) } == true
                if (!back && !front) {
                    failure("No front or rear camera is currently available.")
                    return@addListener
                }
                state.front = front && (!back || state.front)
                canFlip = back && front
                bind(p, session)
            } catch (_: Exception) {
                failure("Camera unavailable. Close any other camera app and retry.")
            }
        }, mainExecutor)
        ui.root.postDelayed({
            if (gate.current(session) && previewTime == null && !gate.canCapture && !gate.busy && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                failure("Preview timed out. Check the camera privacy switch and retry.")
            }
        }, 15000)
    }

    private fun failure(reason: String) {
        release()
        if (!permitted()) return permissionScreen()
        ui.message.text = "Camera paused"
        prompt(reason, "Retry") { start() }
        if (state.inventory.value == null) state.scan()
        canFlip = true
        controls()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bind(p: ProcessCameraProvider, session: Long) {
        val selected = state.selectedAlias
        val selector = if (selected == null) {
            if (state.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            p.availableCameraInfos.firstOrNull {
                attempt { state.aliases.alias(Camera2CameraInfo.from(it).cameraId) } == selected
            }?.cameraSelector ?: run {
                state.record(Run(selected, error = "ID_NOT_EXPOSED_BY_CAMERAX"))
                failure("CameraX cannot open ID $selected. Choose another under Lenses.")
                return
            }
        }
        val side = if (state.front) "Front" else "Back"
        zoomEvidence = ZoomEvidence()
        fun renderLens(ratio: Float, sample: LensSample? = null) {
            val physical = sample?.physicalId?.let { " → $it" }.orEmpty()
            val focal = sample?.focalMm?.let { " · $it mm" }.orEmpty()
            ui.lens.text = String.format(Locale.US, "%s · ID %s%s · %.2f×%s", side, activeId, physical, ratio, focal)
        }
        val callback = CaptureEvidence(state.aliases) { sample, now ->
            mainExecutor.execute {
                if (gate.current(session) && !zoomPending && zoomEvidence.observe(sample, now)) {
                    renderLens(sample.zoom ?: 1f, sample)
                    state.record(Run(activeId, previewTime, zoomSample = sample))
                }
            }
        }
        evidence = callback
        val builder = Preview.Builder()
        val image = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        Camera2Interop.Extender(builder).setSessionCaptureCallback(callback)
        Camera2Interop.Extender(image).setSessionCaptureCallback(callback)
        val preview = builder.build()
        preview.setSurfaceProvider(ui.preview.surfaceProvider)
        val shot = image.build()
        val concurrent = state.scanning
        val begin = SystemClock.elapsedRealtime()
        previewTime = null
        val bound = p.bindToLifecycle(this, selector, preview, shot)
        camera = bound
        capture = shot
        opening = false
        activeId = attempt { state.aliases.alias(Camera2CameraInfo.from(bound.cameraInfo).cameraId) } ?: "unknown"
        if (selected != null && selected != activeId) {
            state.record(Run(selected, error = "UNEXPECTED_BOUND_ID"))
            failure("Unexpected camera. Choose a different ID.")
            return
        }
        var recovering = false
        fun updateStream() {
            if (!gate.current(session)) return
            val ready = open && streaming
            gate.stream(session, ready)
            if (ready && previewTime == null) {
                previewTime = SystemClock.elapsedRealtime() - begin
                state.record(Run(activeId, previewTime, context = runContext(shot, concurrent)))
                if (state.inventory.value == null) state.scan()
                ui.message.text = "Ready  ·  JPEG to Pictures/NovaCamera"
            }
            if (ready && recovering) {
                recovering = false
                ui.message.text = "Camera reconnected"
            }
            controls()
        }
        bound.cameraInfo.cameraState.observe(this) { status ->
            if (!gate.current(session)) return@observe
            if (status.error != null) {
                val error = status.error ?: return@observe
                state.record(Run(activeId, previewTime, error = "CAMERA_${error.code}"))
                open = false
                updateStream()
                if (error.type == CameraState.ErrorType.RECOVERABLE) {
                    if (!recovering) {
                        ui.root.postDelayed({
                            if (gate.current(session) && recovering && !gate.busy) {
                                failure("Camera still busy. Close other apps and retry.")
                            }
                        }, 15000)
                    }
                    recovering = true
                    ui.message.text = "Waiting for the camera…"
                } else {
                    cancelPending?.invoke()
                    if (gate.current(session)) failure("Camera interrupted. Check access and retry.")
                }
                return@observe
            }
            open = status.type == CameraState.Type.OPEN
            updateStream()
        }
        if (!gate.current(session)) return
        ui.preview.previewStreamState.observe(this) {
            if (gate.current(session)) {
                streaming = it == PreviewView.StreamState.STREAMING
                updateStream()
            }
        }
        bound.cameraInfo.zoomState.observe(this) { z ->
            if (!gate.current(session)) return@observe
            if (!zoomPending) {
                zoomEvidence.reset(z.zoomRatio, SystemClock.elapsedRealtime())
                renderLens(z.zoomRatio)
            }
            if (ui.zoom.childCount == 0) {
                val options = listOf(z.minZoomRatio, 1f, 2f, 3f)
                    .filter { it in z.minZoomRatio..z.maxZoomRatio }.distinct().sorted()
                if (options.size > 1) options.forEach { ratio ->
                    val title = String.format(Locale.US, "%.2f", ratio).trimEnd('0').trimEnd('.') + "×"
                    ui.zoom.item(action(title) {
                        if (gate.current(session) && gate.canCapture && !zoomPending) {
                            zoomPending = true
                            controls()
                            zoomEvidence.reset(ratio, SystemClock.elapsedRealtime())
                            renderLens(ratio)
                            val result = attempt { bound.cameraControl.setZoomRatio(ratio) }
                            ui.root.postDelayed({
                                if (gate.current(session) && zoomPending && result?.isDone == false)
                                    failure("Zoom timed out. Retry the camera.")
                            }, 5000)
                            fun settle(ok: Boolean) {
                                if (!gate.current(session)) return
                                zoomPending = false
                                val target = if (ok) ratio else bound.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                                zoomEvidence.reset(target, SystemClock.elapsedRealtime())
                                renderLens(target)
                                if (!ok) toast("Zoom unavailable")
                                controls()
                            }
                            if (result == null) settle(false)
                            else result.addListener({
                                settle(attempt { result.get(); true } == true)
                            }, mainExecutor)
                        }
                    }, 0, WRAP, 1f, if (ui.zoom.childCount == 0) 0 else 6)
                }
            }
        }
    }

    private fun runContext(shot: ImageCapture, concurrent: Boolean) = RunContext(
        "MINIMIZE_LATENCY", attempt { shot.resolutionInfo?.resolution?.toString() },
        attempt { getSystemService(PowerManager::class.java)?.currentThermalStatus },
        concurrent, camera?.cameraInfo?.zoomState?.value?.zoomRatio, ui.preview.implementationMode.name
    )

    private fun takePhoto() {
        if (zoomPending) return
        val shot = capture ?: return
        if (!permitted()) return permissionScreen()
        val session = token
        if (!gate.startCapture(session)) return
        controls()
        val id = activeId
        val elapsedPreview = previewTime
        ui.message.text = "Saving photo…"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Nova_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/NovaCamera")
        }
        val start = SystemClock.elapsedRealtime()
        val sample = zoomEvidence.recent(start)
        val window = evidence?.still
        window?.begin()
        val context = runContext(shot, state.scanning)
        interrupted = false
        var finished = false
        var started: Long? = null
        fun finish(uri: Uri?, code: String?) {
            if (finished) return
            finished = true
            cancelPending = null
            val ms = SystemClock.elapsedRealtime() - start
            state.record(Run(id, elapsedPreview, started, if (uri != null) ms else null,
                captureError(code, interrupted), sample, window?.finish(), context = context, interrupted = interrupted))
            if (uri != null) state.lastPhoto = uri
            if (!gate.current(session)) return
            gate.complete(session)
            if (interrupted) {
                release()
                if (permitted() && !isDestroyed && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) start()
                if (uri == null) toast("Capture interrupted. Check Gallery before retrying.")
                return
            }
            ui.message.text = if (uri != null) "Saved to Gallery  ·  $ms ms" else "Couldn’t save. Check storage and retry."
            controls()
        }
        cancelPending = { finish(null, "CAPTURE_CANCELLED") }
        ui.root.postDelayed({
            if (!finished && gate.current(session)) {
                finish(null, "CAPTURE_TIMEOUT")
                if (gate.current(session)) failure("Save timed out. Check Gallery before retrying.")
            }
        }, 15000)
        try {
            shot.targetRotation = deviceRotation ?: ui.preview.display?.rotation ?: android.view.Surface.ROTATION_0
            val out = ImageCapture.OutputFileOptions.Builder(contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
            shot.takePicture(out, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onCaptureStarted() { started = SystemClock.elapsedRealtime() - start }
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    val uri = result.savedUri
                    finish(uri, if (uri == null) "NO_MEDIA_URI" else null)
                }
                override fun onError(error: ImageCaptureException) = finish(null, "CAPTURE_${error.imageCaptureError}")
            })
        } catch (_: Exception) { finish(null, "CAPTURE_FAILED") }
    }

    private fun showCamera() {
        state.inReport = false
        closeReport.isEnabled = false
        setContentView(ui.root)
        ui.root.requestApplyInsets()
        start()
    }

    private fun showReport() {
        val inventory = state.inventory.value ?: return
        state.inReport = true
        closeReport.isEnabled = true
        release()
        val tests = state.runs.toList()
        val json = inventory.export(tests)
        setContentView(reportPage(inventory, tests, json, ::showCamera, {
            state.pendingSave = json
            if (attempt { saveReport.launch("novacamera-report.json") } == null) toast("No file picker available.")
        }, { share(json) }, {
            if (permitted()) {
                state.scan()
                toast("Refreshing camera report…")
            } else showCamera()
        }))
    }

    private fun share(json: String) {
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                attempt {
                    val dir = File(cacheDir, "reports").apply { mkdirs() }
                    val file = File.createTempFile("novacamera-", ".json", dir)
                    file.writeText(json)
                    dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86400000 }?.forEach { it.delete() }
                    FileProvider.getUriForFile(this@MainActivity, "$packageName.reports", file)
                }
            }
            if (uri == null) return@launch toast("Couldn’t prepare report. Try Save JSON.")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("Camera report", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (attempt { startActivity(Intent.createChooser(send, "Share camera report")) } == null) {
                toast("No sharing app available. Try Save JSON.")
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
