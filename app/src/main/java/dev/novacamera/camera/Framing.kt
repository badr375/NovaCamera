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

    /** One compact region separated from the typical visible background by tone or colour. */
    fun analyse(grid: FloatArray, cols: Int, rows: Int, left: Float, top: Float, right: Float, bottom: Float,
                degrees: Int, mirror: Boolean, cb: FloatArray = FloatArray(grid.size),
                cr: FloatArray = FloatArray(grid.size)): Observation {
        val invalid = Observation(reason = "projection indisponible")
        if (right <= left || bottom <= top || grid.size != cols * rows) return invalid
        val dx = 1f / (cols * (right - left))
        val dy = 1f / (rows * (bottom - top))
        val points = Array(grid.size) { i ->
            project(((i % cols + .5f) / cols - left) / (right - left),
                ((i / cols + .5f) / rows - top) / (bottom - top), degrees, mirror)
        }
        val visible = grid.indices.filter { points[it] != null }
        if (visible.size < 48) return invalid
        val samples = visible.map { Cell(points[it]!!, grid[it]) }
        fun median(a: FloatArray) = visible.map { a[it] }.sorted()[visible.size / 2]
        val bg = median(grid)
        val blue = median(cb)
        val red = median(cr)
        val mask = BooleanArray(grid.size)
        for (i in visible) {
            val colour = abs(cb[i] - blue) + abs(cr[i] - red)
            mask[i] = abs(grid[i] - bg) >= 38 || colour >= 42
        }
        val regions = mutableListOf<List<Int>>()
        for (start in visible) {
            if (!mask[start]) continue
            val part = mutableListOf(start)
            mask[start] = false
            var pos = 0
            while (pos < part.size) {
                val i = part[pos++]
                for (j in intArrayOf(i - 1, i + 1, i - cols, i + cols)) {
                    if (j in mask.indices && mask[j] && abs(j % cols - i % cols) <= 1) {
                        mask[j] = false
                        part.add(j)
                    }
                }
            }
            if (part.size >= 3) regions.add(part)
        }
        fun miss(s: String) = Observation(null, s, samples)
        val best = regions.maxByOrNull { it.size } ?: return miss("aucun sujet")
        if (regions.any { it !== best && it.size * 3 >= best.size }) return miss("sujets multiples")
        if (best.size !in 5..visible.size / 2 || best.all { grid[it] >= 247 || grid[it] <= 8 })
            return miss("contraste incertain")
        val pts = best.map { points[it]!! }
        val horizontal = degrees == 90 || degrees == 270
        val w = pts.maxOf { it.x } - pts.minOf { it.x } + if (horizontal) dy else dx
        val h = pts.maxOf { it.y } - pts.minOf { it.y } + if (horizontal) dx else dy
        if (w > .8f || h > .8f || w > 3*h || h > 3*w || best.size * dx * dy < .48f*w*h)
            return miss("fond trop complexe")
        val p = Aim(pts.map { it.x }.average().toFloat(), pts.map { it.y }.average().toFloat())
        return Observation(Subject(p, w, h), "objet", samples)
    }
}

data class Cell(val p: Aim, val brightness: Float)
data class Subject(val p: Aim, val w: Float, val h: Float, val face: Boolean = false)
data class Observation(val subject: Subject? = null, val reason: String, val samples: List<Cell> = emptyList()) {
    // Compare the projected subject itself with its surroundings, including off-centre faces.
    fun backlit(s: Subject): Boolean {
        var inside = 0f
        var n = 0
        var bright = 0
        for ((p, y) in samples) {
            if (abs(p.x - s.p.x) <= s.w/2 && abs(p.y - s.p.y) <= s.h/2) {
                inside += y
                n++
            } else if (y >= 210) bright++
        }
        return n >= 3 && inside / n < 110 && bright >= samples.size * .16f
    }
}

internal enum class Move(val label: String) {
    LIGHT("Décale-toi vers la lumière"), BACK("Recule un peu"), CENTRE("Recentre le sujet"),
    RAISE("Place les yeux plus haut"), SPACE("Laisse de l’espace en haut"), ZOOM("Zoome à"), CLOSER("Rapproche-toi")
}

// Leave about 30% of the long axis for context instead of always asking for 1.6×.
internal fun Subject.factor() = if (face) 1.6f else (.70f / max(w, h)).coerceIn(1.2f, 1.6f)

internal fun actionFor(s: Subject, backlit: Boolean, zoom: Float, limit: Float, tooClose: Boolean): Move? {
    if (s.p.x !in 0f..1f || s.p.y !in 0f..1f || s.w !in .055f..1f || s.h !in .055f..1f) return null
    val size = max(s.w, s.h)
    return when {
        backlit -> Move.LIGHT
        tooClose || size > (if (s.face) .46f else .72f) -> Move.BACK
        s.face && s.p.y - s.h / 2 < .08f -> Move.SPACE
        abs(s.p.x - .5f) > .18f || abs(s.p.y - .5f) > .24f -> Move.CENTRE
        size < (if (s.face) .29f else .56f) ->
            if (zoom in .5f..1.85f && (zoom * s.factor() * 10f).roundToInt() / 10f <= minOf(limit, 3f)) Move.ZOOM else Move.CLOSER
        s.face && s.p.y > .475f -> Move.RAISE
        else -> null
    }
}

internal const val GUIDE_TTL = 1300L

internal class FrameLock {
    private var missed = false
    private fun live(now: Long) = count >= 3 && now - last in 0L until GUIDE_TTL

    // A miss never refreshes last or the overlay timer.
    fun hold(now: Long): Boolean {
        if (!live(now)) return false
        missed = true
        return true
    }

    fun centring(now: Long) = live(now) && action == Move.CENTRE

    fun refine(s: Subject, next: Move?, now: Long): Move? {
        if (!centring(now) || next !in listOf(null, Move.ZOOM, Move.CLOSER, Move.RAISE)) return next
        if (s.w !in .055f..1f || s.h !in .055f..1f || s.p.x !in 0f..1f || s.p.y !in 0f..1f) return next
        // Require movement inside the boundary before declaring a correction complete.
        return if (abs(s.p.x - .5f) > .15f || abs(s.p.y - .5f) > .21f) Move.CENTRE else next
    }

    private var anchor: Aim? = null
    private var count = 0
    private var last = 0L
    private var action: Move? = null
    private var lockedZoom = 1f
    var status = "attente"
        private set

    fun reset() { missed = false; anchor = null; count = 0; status = "attente" }

    fun update(point: Aim?, zoom: Float, maxZoom: Float, now: Long, move: Move = Move.ZOOM, scale: Float = 1.6f): Guide? {
        if (point == null || !zoom.isFinite() || !maxZoom.isFinite() || zoom <= 0f) { reset(); return null }
        val target = (zoom * scale * 10).roundToInt() / 10f
        if (move == Move.ZOOM && (target > maxZoom || target > 3f ||
            point.x !in .24f..0.76f || point.y !in .24f..0.76f)) {
            reset()
            status = "zoom hors limites"
            return null
        }
        val prior = anchor
        if (prior == null || move != action || (now - last !in 0L..850L && !(missed && live(now))) ||
            max(abs(point.x - prior.x), abs(point.y - prior.y)) > .065f) {
            anchor = point
            action = move
            lockedZoom = target
            count = 0
        }
        missed = false
        last = now
        if (++count < 3) {
            status = "stabilité $count/3"
            return null
        }
        status = "stable"
        val p = anchor ?: return null
        val factor = if (move == Move.ZOOM) lockedZoom / zoom else 1.12f
        val inset = .5f / factor + .018f
        fun fit(v: Float) = v.coerceIn(inset, 1f - inset)
        return Guide(Aim(fit(p.x), fit(p.y)), factor, if (move == Move.ZOOM) lockedZoom else zoom)
    }
}
