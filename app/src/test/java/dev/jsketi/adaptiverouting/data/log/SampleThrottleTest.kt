package dev.jsketi.adaptiverouting.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SampleThrottle] verbose 4:1 샘플링 유닛 테스트 (지침 §4 — verbose 샘플링 4:1).
 */
class SampleThrottleTest {

    @Test
    fun `verbose OFF 는 4 tick당 1건만 keep`() {
        val t = SampleThrottle(keepEvery = 4)
        // tick 0,4,8,... keep. 나머지 drop.
        val kept = (0 until 12).map { t.shouldKeep(verbose = false) }
        assertEquals(
            listOf(true, false, false, false, true, false, false, false, true, false, false, false),
            kept,
        )
        // 12 tick 중 3건 keep.
        assertEquals(3, kept.count { it })
    }

    @Test
    fun `verbose ON 은 전부 keep`() {
        val t = SampleThrottle(keepEvery = 4)
        repeat(10) { assertTrue(t.shouldKeep(verbose = true)) }
    }

    @Test
    fun `verbose ON 중에도 카운터는 전진(OFF 복귀 위상 일관)`() {
        val t = SampleThrottle(keepEvery = 4)
        // tick 0(keep), 1,2,3 을 verbose ON 으로 통과 → 카운터=4.
        t.shouldKeep(verbose = false)   // tick0 keep, count→1
        t.shouldKeep(verbose = true)    // count→2
        t.shouldKeep(verbose = true)    // count→3
        t.shouldKeep(verbose = true)    // count→4
        // 이제 tick4 → keep(4%4==0).
        assertTrue(t.shouldKeep(verbose = false))
        assertFalse(t.shouldKeep(verbose = false))   // tick5 drop
    }
}
