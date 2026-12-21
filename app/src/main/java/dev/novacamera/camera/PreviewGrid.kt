package dev.novacamera.camera

import android.graphics.Bitmap

/** No configuration changes. The camera's own analysis always wins when bound. */
internal fun usePreviewGrid(mode: CameraMode?, bound: Boolean?, enabled: Boolean, streaming: Boolean,
                            busy: Boolean): Boolean =
    (mode == CameraMode.PHOTO || mode == CameraMode.SOCIAL) && bound == false && enabled && streaming && !busy

internal object PreviewGrid {
    private const val cols = 12
    private const val rows = 16
    private const val side = 4
    const val width = cols * side
    const val height = rows * side

    // CameraX returns the displayed viewport with rotation, crop and mirroring already applied.
    // Keep only a small array for the worker. Never include the overlay, save or export pixels.
    fun reduce(frame: Bitmap): IntArray? {
        if (frame.width < width || frame.height < height) return null
        val small = Bitmap.createScaledBitmap(frame, width, height, true)
        return try {
            IntArray(width * height).also { small.getPixels(it, 0, width, 0, 0, width, height) }
        } finally {
            if (small !== frame) small.recycle()
        }
    }

    fun analyse(rgb: IntArray): Observation? {
        if (rgb.size != width * height || rgb.all { it and 0xffffff == 0 }) return null
        val y = FloatArray(cols * rows)
        val cb = FloatArray(y.size)
        val cr = FloatArray(y.size)
        for (i in rgb.indices) {
            val c = rgb[i]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            val index = i / width / side * cols + i % width / side
            val luma = .299f * r + .587f * g + .114f * b
            y[index] += luma / (side * side)
            cb[index] += .564f * (b - luma) / (side * side)
            cr[index] += .713f * (r - luma) / (side * side)
        }
        return Framing.analyse(y, cols, rows, 0f, 0f, 1f, 1f, 0, false, cb, cr)
    }
}
