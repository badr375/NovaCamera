package dev.novacamera.probe

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
internal val mint = Color.rgb(179, 248, 209)
internal val ink = Color.rgb(12, 16, 18)
internal val panel = Color.rgb(28, 35, 38)
internal val soft = Color.rgb(187, 200, 202)
internal fun Context.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
internal fun Context.shape(color: Int, radius: Int = 24) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat()
    setColor(color)
}

internal fun Context.line(horizontal: Boolean = false) = LinearLayout(this).apply {
    orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    gravity = Gravity.CENTER_VERTICAL
}

internal fun Context.page() = line().apply {
    setBackgroundColor(ink)
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, window ->
        val safe = window.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.setPadding(safe.left + dp(16), safe.top + dp(8), safe.right + dp(16), safe.bottom + dp(8))
        window
    }
}

internal fun Context.label(value: String, sp: Int = 15, color: Int = Color.WHITE, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = sp.toFloat()
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

internal fun Context.action(title: String, primary: Boolean = false, block: () -> Unit) =
    Button(this).apply {
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(15), dp(6), dp(15), dp(6))
        text = title
        textSize = 14f
        setTextColor(if (primary) ink else mint)
        background = shape(if (primary) mint else panel)
        setOnClickListener { block() }
    }

internal fun View.enabledWhen(enabled: Boolean) {
    isEnabled = enabled
    alpha = if (enabled) 1f else 0.42f
}

internal fun LinearLayout.item(child: View, w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, gap: Int = 0) {
    addView(child, LinearLayout.LayoutParams(w, h, weight).apply {
        if (orientation == LinearLayout.HORIZONTAL) marginStart = context.dp(gap)
        else topMargin = context.dp(gap)
    })
}

internal class CameraScreen(val context: Context) {
    val root = context.page()
    val preview = PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FIT_CENTER
        contentDescription = "Camera preview"
    }
    val cameras = context.action("Lenses") {}
    val report = context.action("Report") {}
    val message = context.label("Starting camera…", 15, soft).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val retry = context.action("Retry", true) {}
    val settings = context.action("Settings") {}
    val prompt = context.line().apply {
        gravity = Gravity.CENTER
        setBackgroundColor(ink)
    }
    val promptContainer = context.scroll(prompt).apply { isFillViewport = true }
    val help = context.label("", 16).apply { gravity = Gravity.CENTER }
    val flip = context.action("Flip") {}
    val view = context.action("View") {}
    val shutter = context.action("") {}.apply {
        contentDescription = "Take photo"
        background = context.shape(mint, 60).apply { setStroke(context.dp(5), ink) }
    }
    val zoom = context.line(true).apply { gravity = Gravity.CENTER }
    val lens = context.label("", 13, mint, true).apply { gravity = Gravity.CENTER }

    private val frame = FrameLayout(context)
    private val header = context.line(true)
    private val footer = context.line()
    private val panelItems = context.line()
    private val side = context.scroll(panelItems)

    fun arrange(landscape: Boolean) {
        root.removeAllViews()
        panelItems.removeAllViews()
        root.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (landscape) {
            root.item(frame, 0, MATCH, 1f)
            panelItems.item(header)
            panelItems.item(footer)
            root.item(side, context.dp(295), MATCH, gap = 12)
        } else {
            root.item(header)
            root.item(frame, MATCH, 0, 1f, 10)
            root.item(footer)
        }
        root.requestApplyInsets()
    }

    init {
        with(context) {
            header.item(label("Nova", 23, Color.WHITE, true), 0, WRAP, 1f)
            header.item(cameras, WRAP)
            header.item(report, WRAP, gap = 6)
            prompt.item(help)
            prompt.item(retry, WRAP, gap = 14)
            prompt.item(settings, WRAP, gap = 8)
            promptContainer.visibility = View.GONE
            frame.apply {
                background = shape(Color.BLACK, 20)
                clipToOutline = true
                addView(preview, MATCH, MATCH)
                addView(promptContainer, MATCH, MATCH)
            }
            footer.item(lens, gap = 8)
            footer.item(zoom, gap = 6)
            footer.item(message, gap = 6)
            val ring = FrameLayout(context).apply {
                background = shape(ink, 60).apply { setStroke(dp(2), mint) }
                addView(shutter, MATCH, MATCH)
            }
            footer.item(line(true).apply {
                item(view, 0, WRAP, 1f)
                item(ring, dp(78), dp(78), gap = 16)
                item(flip, 0, WRAP, 1f, 16)
            }, gap = 12)
        }
        arrange(context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        cameras.enabledWhen(false)
        shutter.enabledWhen(false)
        view.enabledWhen(false)
        flip.enabledWhen(false)
        report.enabledWhen(false)
    }
}

internal fun Context.scroll(child: View) = ScrollView(this).apply {
    addView(child, MATCH, WRAP)
    isFillViewport = false
}
