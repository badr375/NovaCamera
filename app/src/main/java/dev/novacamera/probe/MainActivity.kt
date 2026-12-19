package dev.novacamera.probe

import android.Manifest
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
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
    private var lastSample: LensSample? = null
    private var sampleTime = 0L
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
                state.front = !state.front
                release()
                start()
            }
        }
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
        if (state.inReport && state.inventory.value != null) return
        if (permitted()) start() else permissionScreen()
    }

    override fun onStop() {
        release()
        super.onStop()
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
        token = gate.reset()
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
        ui.shutter.enabledWhen(gate.canCapture)
        for (i in 0 until ui.zoom.childCount) ui.zoom.getChildAt(i).enabledWhen(gate.canCapture)
        ui.flip.enabledWhen(canFlip && !gate.busy)
        ui.view.enabledWhen(state.lastPhoto != null && !gate.busy)
        ui.report.enabledWhen(state.inventory.value != null && !gate.busy)
    }

    private fun start() {
        if (opening || camera != null || state.inReport || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (!permitted()) return permissionScreen()
        if (state.inventory.value == null) {
            ui.report.text = "Scanning…"
            state.scan()
        }
        ui.promptContainer.visibility = View.GONE
        ui.message.text = "Starting camera…"
        opening = true
        val session = gate.reset()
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
            if (gate.current(session) && !gate.canCapture && !gate.busy && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                failure("Preview timed out. Check the camera privacy switch and retry.")
            }
        }, 15000)
    }

    private fun failure(reason: String) {
        release()
        if (!permitted()) return permissionScreen()
        ui.message.text = "Camera paused"
        prompt(reason, "Retry") { start() }
        if (state.front) {
            ui.flip.enabledWhen(true)
            canFlip = true
        }
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bind(p: ProcessCameraProvider, session: Long) {
        val builder = Preview.Builder()
        lastSample = null
        // Sample preview metadata only. A still can come from a different physical lens.
        Camera2Interop.Extender(builder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            private var nextSample = 0L
            override fun onCaptureCompleted(
                active: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
            ) {
                val now = SystemClock.elapsedRealtime()
                if (now < nextSample) return
                nextSample = now + 200
                val sample = attempt {
                    LensSample(
                        result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID]?.let { state.aliases.alias(it) },
                        result[CaptureResult.CONTROL_ZOOM_RATIO]?.takeIf { it.isFinite() },
                        result[CaptureResult.LENS_FOCAL_LENGTH]?.takeIf { it.isFinite() }
                    )
                }
                mainExecutor.execute {
                    if (gate.current(session)) {
                        lastSample = sample
                        sampleTime = now
                    }
                }
            }
        })
        val preview = builder.build()
        preview.setSurfaceProvider(ui.preview.surfaceProvider)
        val shot = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
        val selector = if (state.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val begin = SystemClock.elapsedRealtime()
        previewTime = null
        val bound = p.bindToLifecycle(this, selector, preview, shot)
        camera = bound
        capture = shot
        opening = false
        activeId = attempt { state.aliases.alias(Camera2CameraInfo.from(bound.cameraInfo).cameraId) } ?: "unknown"
        val side = if (state.front) "Front" else "Back"
        fun updateStream() {
            if (!gate.current(session)) return
            val ready = open && streaming
            gate.stream(session, ready)
            if (ready && previewTime == null) {
                previewTime = SystemClock.elapsedRealtime() - begin
                state.record(Run(activeId, previewTime))
                ui.message.text = "Ready  ·  JPEG to Pictures/NovaCamera"
            }
            controls()
        }
        bound.cameraInfo.cameraState.observe(this) { status ->
            if (!gate.current(session)) return@observe
            if (status.error != null) {
                state.record(Run(activeId, previewTime, error = "CAMERA_${status.error?.code}"))
                failure("Camera interrupted. Check access and retry.")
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
            ui.lens.text = String.format(Locale.US, "%s  ·  ID %s  ·  %.2f×", side, activeId, z.zoomRatio)
            if (ui.zoom.childCount == 0) {
                val options = listOf(z.minZoomRatio, 1f, 2f, 3f)
                    .filter { it in z.minZoomRatio..z.maxZoomRatio }.distinct().sorted()
                if (options.size > 1) options.forEach { ratio ->
                    val title = String.format(Locale.US, "%.2f", ratio).trimEnd('0').trimEnd('.') + "×"
                    ui.zoom.item(action(title) {
                        if (gate.current(session) && gate.canCapture) {
                            val result = bound.cameraControl.setZoomRatio(ratio)
                            result.addListener({
                                if (gate.current(session) && !result.isCancelled) {
                                    try { result.get() } catch (_: Exception) { toast("Zoom unavailable") }
                                }
                            }, mainExecutor)
                        }
                    }, 0, WRAP, 1f, if (ui.zoom.childCount == 0) 0 else 6)
                }
            }
        }
    }

    private fun takePhoto() {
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
        val sample = lastSample?.takeIf { start - sampleTime in 0..1000 }
        var started: Long? = null
        fun finish(uri: Uri?, code: String?) {
            val ms = SystemClock.elapsedRealtime() - start
            state.record(Run(id, elapsedPreview, started, if (uri != null) ms else null, code, sample))
            if (uri != null) state.lastPhoto = uri
            if (!gate.current(session)) return
            gate.complete(session)
            ui.message.text = if (uri != null) "Saved to Gallery  ·  $ms ms" else "Couldn’t save. Check storage and retry."
            controls()
        }
        try {
            shot.targetRotation = ui.preview.display?.rotation ?: android.view.Surface.ROTATION_0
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
