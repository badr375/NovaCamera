package dev.novacamera.camera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.min

internal object Nova {
    const val ACCENT = 0xFFFFD479.toInt()     // warm amber: focus, active controls
    const val MINT = 0xFFB3F8D1.toInt()       // "Nova processing" highlights
    const val RED = 0xFFFF453A.toInt()
    const val SCRIM = 0x8C000000.toInt()
    const val CHIP = 0x59000000
}

/** Rule-of-thirds grid with hairline strokes. */
internal class GridOverlay(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = context.px(0.8f) }
    override fun onDraw(canvas: Canvas) {
        for (i in 1..2) {
            canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), p)
            canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, p)
        }
    }
}

/**
 * Horizon level: a segmented line that tilts with the device roll and snaps to amber and solid when
 * within ±1°. Hidden for large, evidently intentional tilts.
 */
internal class LevelView(context: Context) : View(context) {
    private val idle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); strokeWidth = context.px(1.5f); strokeCap = Paint.Cap.ROUND }
    private val level = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Nova.ACCENT; strokeWidth = context.px(2f); strokeCap = Paint.Cap.ROUND }
    var roll: Float = 0f
        set(v) { field = v; invalidate() }
    val isLevel get() = abs(roll) < 1f

    override fun onDraw(canvas: Canvas) {
        if (abs(roll) > 20f) return
        val cx = width / 2f; val cy = height / 2f; val half = min(width, height) * 0.18f; val gap = context.px(18f)
        canvas.save()
        canvas.rotate(-roll, cx, cy)
        val paint = if (isLevel) level else idle
        canvas.drawLine(cx - half - gap, cy, cx - gap, cy, paint)
        canvas.drawLine(cx + gap, cy, cx + half + gap, cy, paint)
        canvas.restore()
        if (!isLevel) {
            // Fixed reference ticks so the user sees which way to rotate.
            canvas.drawLine(cx - half - gap - context.px(10f), cy, cx - half - gap - context.px(2f), cy, idle)
            canvas.drawLine(cx + half + gap + context.px(2f), cy, cx + half + gap + context.px(10f), cy, idle)
        }
    }
}

/** Soft corner brackets around detected faces (normalised view coordinates). */
internal class FaceOverlay(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Nova.ACCENT; style = Paint.Style.STROKE; strokeWidth = context.px(1.5f); strokeCap = Paint.Cap.ROUND }
    private var faces: List<RectF> = emptyList()
    private val fade = ValueAnimator.ofFloat(1f, 0f).apply { duration = 600; startDelay = 900; addUpdateListener { alpha = it.animatedValue as Float } }

    fun show(list: List<RectF>) {
        faces = list
        if (list.isNotEmpty()) { fade.cancel(); alpha = 1f; fade.start() }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        for (f in faces) {
            val l = f.left * width; val t = f.top * height; val r = f.right * width; val b = f.bottom * height
            val k = min(r - l, b - t) * 0.22f
            canvas.drawLine(l, t, l + k, t, p); canvas.drawLine(l, t, l, t + k, p)
            canvas.drawLine(r, t, r - k, t, p); canvas.drawLine(r, t, r, t + k, p)
            canvas.drawLine(l, b, l + k, b, p); canvas.drawLine(l, b, l, b - k, p)
            canvas.drawLine(r, b, r - k, b, p); canvas.drawLine(r, b, r, b - k, p)
        }
    }
}

/** Animates any float property smoothly (used for zoom transitions and fades). */
internal fun animateFloat(from: Float, to: Float, ms: Long, onUpdate: (Float) -> Unit): ValueAnimator =
    ValueAnimator.ofFloat(from, to).apply {
        duration = ms
        interpolator = DecelerateInterpolator(1.6f)
        addUpdateListener { onUpdate(it.animatedValue as Float) }
        start()
    }

/** Tint for chips/text. */
internal fun alphaColor(c: Int, a: Float) = Color.argb((a * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))

/** Sibling of the PreviewView. Coordinates are local to the same AspectFrame. */
internal class CompositionOverlay(context: Context) : View(context) {
    private val unit = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * unit
        color = Nova.MINT
        setShadowLayer(3 * unit, 0f, unit, Color.BLACK)
    }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC101618.toInt() }
    private val type = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13 * unit
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private var guide: Guide? = null
    private var label = ""
    var drawState = "masqué"
        private set
    var onTimeout: () -> Unit = {}
    val showing get() = guide != null
    private val expire = Runnable {
        onTimeout()
        show(null)
        drawState = "expiré"
    }

    fun show(next: Guide?, text: String = "") {
        removeCallbacks(expire)
        if (next != null) postDelayed(expire, GUIDE_TTL)
        if (next == guide && text == label) return
        drawState = if (next == null) "masqué" else "dessin en attente"
        guide = next
        label = text
        contentDescription = text.ifEmpty { null }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val g = guide ?: return
        val (l, t, r, b) = g.bounds(width, height)
        val half = type.measureText(label) / 2 + 10 * unit
        if (width < 2 * half || height < 100 * unit) {
            drawState = "viseur trop petit"
            return
        }
        drawState = "dessiné"
        val cx = ((l + r) / 2).coerceIn(half, width - half)
        val cy = maxOf(56 * unit, if (t > 84 * unit) t - 17 * unit else t + 18 * unit)
        canvas.drawRoundRect(l, t, r, b, 10 * unit, 10 * unit, line)
        canvas.drawRoundRect(cx - half, cy - 13 * unit, cx + half, cy + 13 * unit, 13 * unit, 13 * unit, ink)
        canvas.drawText(label, cx, cy - (type.ascent() + type.descent()) / 2, type)
    }
}
