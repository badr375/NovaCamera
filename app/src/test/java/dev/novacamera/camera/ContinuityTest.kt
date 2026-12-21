package dev.novacamera.camera

import org.junit.Assert.*
import org.junit.Test

class ContinuityTest {
    private val p = Aim(.29f, .5f)
    private val lock = FrameLock()
    private fun start() {
        assertFalse(lock.hold(0))
        repeat(3) { i ->
            assertEquals(i == 2, lock.update(p, 1f, 3f, i * 560L, Move.CENTRE) != null)
        }
    }

    @Test fun singleLostSlowSampleDoesNotRestartAcquisition() {
        start()
        assertTrue(lock.hold(1680))
        assertNotNull(lock.update(p, 1f, 3f, 2240, Move.CENTRE))
    }

    @Test fun missesCannotExtendTheDeadline() {
        start()
        assertTrue(lock.hold(1680))
        assertTrue(lock.hold(2240))
        assertFalse(lock.hold(2420))
        assertNull(lock.update(p, 1f, 3f, 2420, Move.CENTRE))
    }

    @Test fun centreBoundaryNoiseIsNotCompletion() {
        start()
        val near = Subject(Aim(.33f, .5f), .35f, .6f)
        assertEquals(Move.CENTRE, lock.refine(near, null, 1500))
        assertEquals(Move.CENTRE, lock.refine(near, Move.ZOOM, 1500))
        assertEquals(Move.LIGHT, lock.refine(near, Move.LIGHT, 1500))
        assertNull(lock.refine(near.copy(p = Aim(.5f,.5f)), null, 1500))
    }

    @Test fun briefAmbiguityCannotResumeAnotherAction() {
        start()
        assertTrue(lock.hold(1680))
        assertNull(lock.update(p,1f,3f,2240,Move.LIGHT))
    }

    @Test fun differentSubjectAndExplicitResetDropGuide() {
        start()
        assertTrue(lock.hold(1300))
        assertNull(lock.update(Aim(.8f,.5f),1f,3f,1700,Move.CENTRE))
        lock.reset()
        assertFalse(lock.hold(1800))
    }
}
