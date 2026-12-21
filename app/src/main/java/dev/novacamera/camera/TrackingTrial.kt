package dev.novacamera.camera

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** Lab only. Fit a diagonal Gaussian appearance model from the last isolated region.
 * Never learn from predictions. Reject ambiguous regions and expire after one missing frame.
 */
internal class AppearanceTracker {
    private var anchor: Subject? = null
    private var mean = 0f
    private var variance = 0f

    fun detect(o: Observation, face: Subject?, blocked: Boolean): Subject? {
        val previous = anchor
        anchor = null
        if (blocked) return null
        val measured = face ?: o.subject
        if (measured != null) {
            val cells = o.samples.filter {
                abs(it.p.x - measured.p.x) <= measured.w * .45f &&
                    abs(it.p.y - measured.p.y) <= measured.h * .45f
            }
            if (cells.size >= 3) {
                mean = cells.map { it.brightness }.average().toFloat()
                variance = max(100f, cells.sumOf {
                    val delta = it.brightness - mean
                    (delta * delta).toDouble()
                }.toFloat() / cells.size)
                if (variance < 1600f) anchor = measured
            }
            return measured
        }
        if (previous == null || o.reason !in setOf("aucun sujet", "contraste incertain")) return null
        // Squared Mahalanobis distance for luminance and a broad spatial prior.
        var x = 0f
        var y = 0f
        var n = 0
        for (cell in o.samples) {
            val dx = (cell.p.x - previous.p.x) / previous.w
            val dy = (cell.p.y - previous.p.y) / previous.h
            val delta = cell.brightness - mean
            if (delta * delta / variance + dx * dx + dy * dy > 4f) continue
            x += cell.p.x
            y += cell.p.y
            n++
        }
        val expected = previous.w * previous.h * o.samples.size
        if (n < 3 || n < expected * .5f || n > expected * 1.5f) return null
        val p = Aim(x/n, y/n)
        return if (hypot(p.x - previous.p.x, p.y - previous.p.y) < .07f) previous.copy(p = p) else null
    }
}

/** Paired replay on the same observations. No outputs feed the real overlay or camera.
 * Protocol: one target at left quarter, or an ambiguous scene with two peers.
 */
internal class TrackingTrial(val scene: Int) {
    companion object {
        val names = listOf("Objet seul", "Personne", "Fond chargé")
        const val COUNT = 12
    }

    private class Score {
        var correct = 0
        var guides = 0
        var drops = 0
        private var shown = false
        private val lock = FrameLock()

        fun add(s: Subject?, scene: Int, now: Long, light: Boolean) {
            if (when (scene) {
                2 -> s == null
                else -> s != null && s.face == (scene == 1) && s.p.x in 0.1f..0.4f && s.p.y in 0.2f..0.8f
            }) correct++
            val action = s?.let { actionFor(it, light, 1f, 3f, false) }
            val visible = if (s == null || action == null) {
                lock.reset()
                false
            } else lock.update(s.p, 1f, 3f, now, action, s.factor()) != null
            if (visible) guides++
            if (shown && !visible) drops++
            shown = visible
        }
        override fun toString() = "$correct/$COUNT · $guides · $drops"
    }

    private val tracker = AppearanceTracker()
    private val baseline = Score()
    private val candidate = Score()
    private var nanos = 0L
    private var count = 0
    private var last = -1L

    fun sample(o: Observation, face: Subject?, blocked: Boolean, now: Long): String? {
        if (last >= 0 && now - last < 300) return null
        last = now
        val original = if (blocked) null else face ?: o.subject
        val start = System.nanoTime()
        val prediction = tracker.detect(o, face, blocked)
        nanos += System.nanoTime() - start
        baseline.add(original, scene, now, original?.let(o::backlit) == true)
        candidate.add(prediction, scene, now, prediction?.let(o::backlit) == true)
        if (++count < COUNT) return null
        return "${names[scene]} · référence $baseline\nModèle $candidate · ${nanos / COUNT / 1000} µs/lecture"
    }
}
