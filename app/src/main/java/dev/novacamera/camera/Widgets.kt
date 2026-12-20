package dev.novacamera.camera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.min

internal fun Context.px(dp: Float) = dp * resources.displayMetrics.density

/** Lays out its children at a fixed width:height ratio, centred in the available space. */
internal class AspectFrame(context: Context, ratioWidth: Int, ratioHeight: Int) : FrameLayout(context) {
    var ratioWidth = ratioWidth
        private set
    var ratioHeight = ratioHeight
        private set

    fun setRatio(w: Int, h: Int) {
        if (w == ratioWidth && h == ratioHeight) return
        ratioWidth = w; ratioHeight = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var targetW = w
        var targetH = w * ratioHeight / ratioWidth
        if (h in 1 until targetH) {
            targetH = h
            targetW = h * ratioWidth / ratioHeight
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY)
        )
    }
}

/** Round shutter: outer ring plus an inner disc that compresses on press and pulses while saving. */
internal class ShutterButton(context: Context) : View(context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = context.px(4f)
    }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val busyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(179, 248, 209)
        strokeWidth = context.px(4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF453A.toInt() }
    private var scale = 1f
    private var sweep = 0f
    /** Video mode draws a red disc; recording morphs it into a rounded square. */
    var video = false
        set(v) { field = v; invalidate() }
    var recording = false
        set(v) {
            if (field == v) return
            field = v
            ValueAnimator.ofFloat(morph, if (v) 1f else 0f).apply {
                duration = 220; interpolator = DecelerateInterpolator()
                addUpdateListener { morph = it.animatedValue as Float; invalidate() }
                start()
            }
        }
    private var morph = 0f
    private val arc = RectF()
    private var spinner: ValueAnimator? = null

    var busy: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            spinner?.cancel()
            spinner = if (value) ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { sweep = it.animatedValue as Float; invalidate() }
                start()
            } else null
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Take photo"
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - ring.strokeWidth
        canvas.drawCircle(cx, cy, radius, ring)
        disc.alpha = if (isEnabled) 255 else 90
        val inner = (radius - context.px(6f)) * scale
        if (video) {
            // Disc → rounded square while recording.
            val half = inner * (1f - 0.45f * morph)
            val corner = half * (1f - 0.75f * morph)
            canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, corner, corner, redPaint)
        } else canvas.drawCircle(cx, cy, inner, disc)
        if (busy) {
            arc.set(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawArc(arc, sweep, 70f, false, busyPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animateScale(0.86f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animateScale(1f)
        }
        return super.onTouchEvent(event)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        invalidate()
    }

    override fun performClick(): Boolean = super.performClick()

    private fun animateScale(target: Float) {
        ValueAnimator.ofFloat(scale, target).apply {
            duration = 90
            interpolator = DecelerateInterpolator()
            addUpdateListener { scale = it.animatedValue as Float; invalidate() }
            start()
        }
    }
}

/** Focus/metering indicator with an exposure label, drawn where the user tapped. */
internal class FocusRing(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.px(1.6f)
        color = Color.rgb(179, 248, 209)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(179, 248, 209)
        textSize = context.px(13f)
        textAlign = Paint.Align.LEFT
    }
    private var x0 = 0f
    private var y0 = 0f
    private var size = 0f
    var label: String = ""
        set(value) { field = value; invalidate() }
    var locked = false
        set(value) { field = value; invalidate() }
    private val hide = Runnable { animate().alpha(0f).setDuration(250).start() }

    init {
        alpha = 0f
        isClickable = false
    }

    fun show(x: Float, y: Float) {
        x0 = x
        y0 = y
        removeCallbacks(hide)
        animate().cancel()
        alpha = 1f
        ValueAnimator.ofFloat(context.px(56f), context.px(38f)).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { size = it.animatedValue as Float; invalidate() }
            start()
        }
        scheduleHide()
    }

    fun scheduleHide(delayMs: Long = 4500) {
        removeCallbacks(hide)
        if (!locked) postDelayed(hide, delayMs)
    }

    fun dismiss() {
        locked = false
        removeCallbacks(hide)
        hide.run()
    }

    val visible get() = alpha > 0.01f

    override fun onDraw(canvas: Canvas) {
        if (size <= 0f) return
        canvas.drawRoundRect(x0 - size, y0 - size, x0 + size, y0 + size, context.px(6f), context.px(6f), paint)
        val tag = if (locked) "Locked  $label" else label
        if (tag.isNotEmpty()) canvas.drawText(tag, x0 + size + context.px(8f), y0 + text.textSize / 3, text)
    }
}
