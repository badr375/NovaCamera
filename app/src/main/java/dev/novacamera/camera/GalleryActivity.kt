package dev.novacamera.camera

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app viewer for NovaCamera photos and videos (DCIM/NovaCamera). Swipe between items, pinch or
 * double-tap to zoom, share, delete and inspect. The window requests HDR colour mode so Ultra HDR
 * photos show their extra highlight range on HDR panels such as the Galaxy S24's.
 */
class GalleryActivity : ComponentActivity() {
    data class Item(val uri: Uri, val video: Boolean, val date: Long, val name: String)

    private val items = mutableListOf<Item>()
    private lateinit var pager: RecyclerView
    private lateinit var title: TextView
    private lateinit var empty: TextView
    private lateinit var chrome: List<View>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 34) window.colorMode = ActivityInfo.COLOR_MODE_HDR
        setContentView(buildUi())
        lifecycleScope.launch { load() }
    }

    private suspend fun load() {
        val list = withContext(Dispatchers.IO) { query() }
        items.clear(); items.addAll(list)
        pager.adapter?.notifyDataSetChanged()
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        updateTitle(0)
    }

    private fun query(): List<Item> {
        val out = mutableListOf<Item>()
        fun scan(collection: Uri, video: Boolean) {
            val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DISPLAY_NAME)
            runCatching {
                contentResolver.query(collection, proj, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} NOT LIKE ?",
                    arrayOf("DCIM/NovaCamera%", "%.dng"), "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                    while (c.moveToNext()) out += Item(ContentUris.withAppendedId(collection, c.getLong(0)), video, c.getLong(1), c.getString(2) ?: "")
                }
            }
        }
        scan(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false)
        scan(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
        return out.sortedByDescending { it.date }
    }

    private fun current(): Item? {
        val lm = pager.layoutManager as LinearLayoutManager
        return items.getOrNull(lm.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 } ?: lm.findFirstVisibleItemPosition())
    }

    private fun updateTitle(pos: Int) {
        val it = items.getOrNull(pos)
        title.text = it?.let { i -> DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(i.date * 1000)) } ?: ""
    }

    private fun share() {
        val it = current() ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (it.video) "video/mp4" else "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, it.uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(send, "Share")) }
    }

    private fun delete() {
        val it = current() ?: return
        android.app.AlertDialog.Builder(this).setMessage(if (it.video) "Delete this video?" else "Delete this photo?")
            .setPositiveButton("Delete") { _, _ ->
                // NovaCamera owns these files, so it may delete them directly.
                if (runCatching { contentResolver.delete(it.uri, null, null) }.getOrDefault(0) > 0) {
                    val pos = items.indexOf(it); items.removeAt(pos); pager.adapter?.notifyItemRemoved(pos)
                    empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                    updateTitle(pos.coerceAtMost(items.size - 1))
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun info() {
        val it = current() ?: return
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                if (it.video) "Video\n${it.name}" else runCatching {
                    contentResolver.openInputStream(it.uri)!!.use { s ->
                        val e = ExifInterface(s)
                        val exp = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                        buildString {
                            appendLine(it.name)
                            appendLine("${e.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)} × ${e.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)}")
                            if (exp > 0) appendLine(if (exp >= 1) String.format(Locale.US, "%.1f s", exp) else "1/${Math.round(1 / exp)} s")
                            e.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { iso -> appendLine("ISO $iso") }
                            e.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { f -> appendLine("f/$f") }
                            e.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)?.let { f -> appendLine("$f mm (35 mm equivalent)") }
                            e.getAttribute(ExifInterface.TAG_SOFTWARE)?.let { sw -> appendLine(sw) }
                        }
                    }
                }.getOrDefault(it.name)
            }
            android.app.AlertDialog.Builder(this@GalleryActivity).setTitle("Details").setMessage(text).setPositiveButton("OK", null).show()
        }
    }

    private fun toggleChrome() {
        val show = chrome.first().alpha < 0.5f
        chrome.forEach { v -> v.animate().alpha(if (show) 1f else 0f).setDuration(200).start() }
    }

    private fun bar(vararg labels: Pair<String, () -> Unit>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(6), dp(8), dp(6))
        for ((label, action) in labels) addView(TextView(this@GalleryActivity).apply {
            text = label; textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(16), dp(10), dp(16), dp(10)); setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pager = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@GalleryActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = PageAdapter()
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                    if (state == RecyclerView.SCROLL_STATE_IDLE) updateTitle((layoutManager as LinearLayoutManager).findFirstVisibleItemPosition())
                }
            })
        }
        PagerSnapHelper().attachToRecyclerView(pager)
        root.addView(pager, FrameLayout.LayoutParams(MATCH, MATCH))
        empty = TextView(this).apply { text = "No NovaCamera photos yet"; setTextColor(0xAAFFFFFF.toInt()); textSize = 16f; gravity = Gravity.CENTER; visibility = View.GONE }
        root.addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xAA000000.toInt(), 0x00000000))
            setPadding(dp(8), dp(8), dp(8), dp(18))
        }
        val back = TextView(this).apply { text = "‹ Camera"; textSize = 16f; setTextColor(Nova.ACCENT); setPadding(dp(10), dp(8), dp(10), dp(8)); setOnClickListener { finish() } }
        title = TextView(this).apply { textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.END; setPadding(dp(10), 0, dp(10), 0) }
        top.addView(back); top.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val bottom = bar("Share" to ::share, "Info" to ::info, "Delete" to ::delete).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xAA000000.toInt(), 0x00000000))
        }
        root.addView(top, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        root.addView(bottom, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        chrome = listOf(top, bottom)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            top.setPadding(dp(8), b.top + dp(4), dp(8), dp(18)); bottom.setPadding(dp(8), dp(6), dp(8), b.bottom + dp(6))
            insets
        }
        return root
    }

    private inner class PageAdapter : RecyclerView.Adapter<PageAdapter.Holder>() {
        inner class Holder(val view: ZoomImageView, val play: TextView, val frame: FrameLayout) : RecyclerView.ViewHolder(frame)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val frame = FrameLayout(parent.context).apply { layoutParams = RecyclerView.LayoutParams(MATCH, MATCH) }
            val img = ZoomImageView(parent.context).apply { onTap = { toggleChrome() } }
            val play = TextView(parent.context).apply {
                text = "▶"; textSize = 44f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
            }
            frame.addView(img, FrameLayout.LayoutParams(MATCH, MATCH))
            frame.addView(play, FrameLayout.LayoutParams(dp(88), dp(88), Gravity.CENTER))
            return Holder(img, play, frame)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = items[position]
            h.view.setImageDrawable(null); h.view.tag = item.uri
            h.play.visibility = if (item.video) View.VISIBLE else View.GONE
            h.play.setOnClickListener {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            }
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { decode(item) }
                if (h.view.tag == item.uri && bmp != null) { h.view.setImageBitmap(bmp); h.view.alpha = 0f; h.view.animate().alpha(1f).setDuration(150).start() }
            }
        }
    }

    private fun decode(item: Item): Bitmap? = runCatching {
        if (item.video) return@runCatching contentResolver.loadThumbnail(item.uri, android.util.Size(1440, 1440), null)
        val target = resources.displayMetrics.widthPixels * 2
        // ImageDecoder applies EXIF orientation and keeps the Ultra HDR gain map.
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, item.uri)) { d, info, _ ->
            val s = maxOf(1, info.size.width / target)
            d.setTargetSampleSize(s)
            d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
        }
    }.getOrNull()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private companion object { const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT }
}

/** ImageView with pinch-zoom, double-tap zoom and panning (matrix-based, bounded). */
@SuppressLint("ClickableViewAccessibility")
class ZoomImageView(context: android.content.Context) : ImageView(context) {
    var onTap: (() -> Unit)? = null
    private val m = Matrix()
    private var scale = 1f
    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomBy(d.scaleFactor, d.focusX, d.focusY); return true }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { if (scale > 1.05f) reset() else zoomBy(2.5f, e.x, e.y); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale <= 1.01f) return false
            m.postTranslate(-dx, -dy); clamp(); imageMatrix = m; return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
        setOnTouchListener { v, e ->
            scaler.onTouchEvent(e); gestures.onTouchEvent(e)
            // Let the pager swipe when not zoomed.
            v.parent.requestDisallowInterceptTouchEvent(scale > 1.01f || e.pointerCount > 1)
            true
        }
    }

    override fun setImageBitmap(bm: Bitmap?) { super.setImageBitmap(bm); post { reset() } }

    fun reset() {
        val d = drawable ?: return
        val src = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        val dst = RectF(0f, 0f, width.toFloat(), height.toFloat())
        m.setRectToRect(src, dst, Matrix.ScaleToFit.CENTER)
        scale = 1f; imageMatrix = m
    }

    private fun zoomBy(f: Float, x: Float, y: Float) {
        val next = (scale * f).coerceIn(1f, 8f)
        val k = next / scale
        m.postScale(k, k, x, y); scale = next; clamp(); imageMatrix = m
    }

    private fun clamp() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()); m.mapRect(r)
        var dx = 0f; var dy = 0f
        if (r.width() <= width) dx = width / 2f - r.centerX() else { if (r.left > 0) dx = -r.left; if (r.right < width) dx = width - r.right }
        if (r.height() <= height) dy = height / 2f - r.centerY() else { if (r.top > 0) dy = -r.top; if (r.bottom < height) dy = height - r.bottom }
        m.postTranslate(dx, dy)
    }
}
