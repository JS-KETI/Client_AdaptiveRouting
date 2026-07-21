package dev.jsketi.adaptiverouting.data.bonding.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SlidingDedupWindowTest {
    @Test
    fun `same packet fragment is accepted exactly once`() {
        val window = SlidingDedupWindow()

        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(100uL, 0))
        assertEquals(SlidingDedupWindow.Observation.DUPLICATE, window.observe(100uL, 0))
        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(100uL, 1))
        assertEquals(SlidingDedupWindow.Observation.DUPLICATE, window.observe(100uL, 1))
    }

    @Test
    fun `packets outside the left edge are too old`() {
        val window = SlidingDedupWindow()
        val edge = SlidingDedupWindow.DEFAULT_WINDOW_SIZE.toULong()

        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(0uL, 0))
        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(edge, 0))
        assertEquals(SlidingDedupWindow.Observation.TOO_OLD, window.observe(0uL, 1))
        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(1uL, 0))
    }

    @Test
    fun `ring slot reuse does not create a false duplicate`() {
        val window = SlidingDedupWindow()
        val distance = SlidingDedupWindow.DEFAULT_WINDOW_SIZE.toULong()

        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(7uL, 3))
        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(7uL + distance, 3))
    }

    @Test
    fun `reset starts a new session epoch window`() {
        val window = SlidingDedupWindow()
        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(ULong.MAX_VALUE, 15))
        assertEquals(SlidingDedupWindow.Observation.DUPLICATE, window.observe(ULong.MAX_VALUE, 15))

        window.reset()

        assertEquals(SlidingDedupWindow.Observation.NEW, window.observe(ULong.MAX_VALUE, 15))
    }

    @Test
    fun `window and fragment bounds are enforced`() {
        assertThrows(IllegalArgumentException::class.java) {
            SlidingDedupWindow(SlidingDedupWindow.MIN_WINDOW_SIZE - 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SlidingDedupWindow(SlidingDedupWindow.MAX_WINDOW_SIZE + 1)
        }

        val window = SlidingDedupWindow()
        assertThrows(IllegalArgumentException::class.java) { window.observe(1uL, -1) }
        assertThrows(IllegalArgumentException::class.java) {
            window.observe(1uL, BondDatagramCodec.MAX_FRAGMENT_COUNT)
        }
    }
}
