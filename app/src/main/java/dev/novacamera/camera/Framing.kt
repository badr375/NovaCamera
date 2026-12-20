package dev.novacamera.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** All coordinates are fractions of the visible preview, never screen or sensor pixels. */
data class Aim(val x: Float, val y: Float)
internal data class Guide(val centre: Aim, val factor: Float, val zoom: Float) {
    fun bounds(width: Int, height: Int): FloatArray {
        val half = 0.5f / factor
        return floatArrayOf((centre.x - half) * width, (centre.y - half) * height,
            (centre.x + half) * width, (centre.y + half) * height)
    }
}

internal object Framing {
    // UseCaseGroup shares the preview ViewPort. Normalise inside the unrotated ImageProxy
    // crop, rotate to the display and then mirror once for the selfie preview.
    fun project(x: Float, y: Float, degrees: Int, mirror: Boolean): Aim? {
        if (x !in 0f..1f || y !in 0f..1f) return null
        val p = when (degrees) {
            0 -> Aim(x, y)
            90 -> Aim(1 - y, x)
            180 -> Aim(1 - x, 1 - y)
            270 -> Aim(y, 1 - x)
            else -> return null
        }
        return if (mirror) Aim(1 - p.x, p.y) else p
    }

    /** Conservative fallback for still life. One compact contrast island on a quiet surround.
     * Use the existing 16x12 grid. Exclude cells outside the actual preview crop. */
    fun isolated(grid: FloatArray, cols: Int, rows: Int, left: Float, top: Float, right: Float, bottom: Float,
                 degrees: Int, mirror: Boolean): Aim? {
        if (right <= left || bottom <= top || grid.size != cols * rows) return null
        fun x(i: Int) = ((i % cols + .5f) / cols - left) / (right - left)
        fun y(i: Int) = ((i / cols + .5f) / rows - top) / (bottom - top)
        val visible = grid.indices.filter { x(it) in 0f..1f && y(it) in 0f..1f }
        if (visible.size < 48) return null
        val levels = visible.map { grid[it] }.sorted()
        val bg = levels[levels.size / 2]
        if (bg !in 22f..232f || levels[levels.size * 3 / 4] - levels[levels.size / 4] > 32f) return null
        val island = visible.filter { abs(grid[it] - bg) >= 46f }
        if (island.size !in 5..(visible.size / 5)) return null
        if (island.any { grid[it] !in 8f..247f || x(it) !in .08f..0.92f || y(it) !in .08f..0.92f }) return null
        val w = island.maxOf { it % cols } - island.minOf { it % cols } + 1
        val h = island.maxOf { it / cols } - island.minOf { it / cols } + 1
        if (minOf(w, h) < 2 || max(w, h) > 2 * minOf(w, h) || island.size < .72f * w * h) return null
        if (w / (cols * (right - left)) > .44f || h / (rows * (bottom - top)) > .44f) return null
        // A tight bounding box can still contain two unrelated, separated objects.
        val remaining = island.toMutableSet()
        val queue = ArrayDeque<Int>()
        queue.add(remaining.first())
        remaining.remove(queue.first())
        while (queue.isNotEmpty()) {
            val i = queue.removeFirst()
            for (j in intArrayOf(i - 1, i + 1, i - cols, i + cols)) {
                if (abs(j % cols - i % cols) <= 1 && remaining.remove(j)) queue.add(j)
            }
        }
        if (remaining.isNotEmpty()) return null
        return project(island.map { x(it) }.average().toFloat(), island.map { y(it) }.average().toFloat(), degrees, mirror)
    }
}

/** Lock only after three independent observations. Ignore small jitter. Never coast through a miss. */
internal class FrameLock {
    private var anchor: Aim? = null
    private var count = 0
    private var last = 0L

    fun reset() { anchor = null; count = 0 }

    fun update(point: Aim?, zoom: Float, maxZoom: Float, now: Long): Guide? {
        if (!zoom.isFinite() || !maxZoom.isFinite()) { reset(); return null }
        val target = (zoom * 1.6f * 10).roundToInt() / 10f
        if (point == null || zoom !in .5f..2f || target > maxZoom || target > 3f ||
            point.x !in .24f..0.76f || point.y !in .24f..0.76f) {
            reset()
            return null
        }
        val prior = anchor
        if (prior == null || now - last !in 0L..600L ||
            max(abs(point.x - prior.x), abs(point.y - prior.y)) > .045f) {
            anchor = point
            count = 0
        }
        last = now
        if (++count < 3) return null
        val p = anchor ?: return null
        val factor = target / zoom
        val inset = .5f / factor + .018f
        fun fit(v: Float) = v.coerceIn(inset, 1f - inset)
        return Guide(Aim(fit(p.x), fit(p.y)), factor, target)
    }
}
