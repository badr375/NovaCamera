package dev.novacamera.camera

import org.junit.Assert.*
import org.junit.Test

class TrackingTrialTest {
    private fun grid(low: Boolean, pair: Boolean): Observation {
        val y = FloatArray(192) {
            val x = it % 12
            if ((x in 2..4 || pair && x in 7..9) && it / 12 in 5..9)
                (if (low) 70f else 60f) else if (pair) 120f + (it * 17 % 41) else if (low) 100f else 140f
        }
        return Framing.analyse(y,12,16,0f,0f,1f,1f,0,false)
    }

    private fun compare(scene: Int): String {
        val trial = TrackingTrial(scene)
        var result: String? = null
        repeat(12) { i ->
            val face = if (scene == 1) Subject(Aim(.27f,.42f),.25f,.32f,true) else null
            result = trial.sample(grid(i == 5 && scene == 0, scene == 2), face, false, 400L*i)
        }
        return result!!
    }

    @Test fun objectWithOneContrastDrop() {
        assertTrue(compare(0).contains("référence 11/12 · 7 · 1\nModèle 12/12 · 10 · 0"))
    }
    @Test fun oneSimulatedHalFace() {
        assertTrue(compare(1).contains("référence 12/12 · 10 · 0\nModèle 12/12 · 10 · 0"))
    }
    @Test fun clutterWithTwoEqualRegions() {
        assertTrue(compare(2).contains("référence 12/12 · 0 · 0\nModèle 12/12 · 0 · 0"))
    }
    @Test fun cannotPropagateAcrossAmbiguityOrRepeatedLoss() {
        val t = AppearanceTracker()
        assertNotNull(t.detect(grid(false,false),null,false))
        assertNull(t.detect(grid(false,true),null,false))
        assertNull(t.detect(grid(true,false),null,false))
        assertNotNull(t.detect(grid(false,false),null,false))
        assertNotNull(t.detect(grid(true,false),null,false))
        assertNull(t.detect(grid(true,false),null,false))
    }
}
