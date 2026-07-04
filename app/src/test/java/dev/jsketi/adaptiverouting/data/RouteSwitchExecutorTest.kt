package dev.jsketi.adaptiverouting.data

import dev.jsketi.adaptiverouting.data.root.RouteSwitcher
import dev.jsketi.adaptiverouting.data.root.ReconcileResult
import dev.jsketi.adaptiverouting.data.root.SwitchResult
import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.usecase.SwitchDecision
import dev.jsketi.adaptiverouting.domain.usecase.SwitchTrigger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RouteSwitchExecutor] dry-run↔실전환 배선 유닛 테스트 (지침 §3 — 실전환 토글).
 *
 * OFF(기본)면 apply 미호출·가상 성공(true), ON 이면 apply 결과([SwitchResult.isSuccess]) 반환을 검증한다.
 * switcher=null(root 미확보)이면 항상 dry-run.
 */
class RouteSwitchExecutorTest {

    private fun decision(target: NetworkPath = NetworkPath.CELLULAR) = SwitchDecision(
        target = target, reason = "테스트", trigger = SwitchTrigger.CRITICAL,
        triggerLevel = DetectorLevel.CRITICAL, scoreActive = 10, scoreTarget = 60, tau = null,
    )

    /** apply 호출을 기록하는 스텁 switcher. */
    private class StubSwitcher(private val result: SwitchResult) : RouteSwitcher {
        var applyCalls = 0
        override suspend fun apply(target: NetworkPath, reason: String): SwitchResult {
            applyCalls++; return result
        }
        override suspend fun setup(): Boolean = true
        override suspend fun reconcile(): ReconcileResult = ReconcileResult(0)
        override suspend fun teardown() {}
        override val applied: StateFlow<NetworkPath?> = MutableStateFlow(null)
        override val reapplyCount: StateFlow<Int> = MutableStateFlow(0)
    }

    @Test
    fun `토글 OFF - apply 미호출·가상 성공`() {
        val stub = StubSwitcher(SwitchResult.SUCCESS)
        val exec = RouteSwitchExecutor(switcher = stub, realSwitchEnabled = { false })
        assertTrue("dry-run 가상 성공", exec.invoke(decision()))
        assertEquals("apply 미호출", 0, stub.applyCalls)
    }

    @Test
    fun `토글 ON - apply 호출·SUCCESS 면 true`() {
        val stub = StubSwitcher(SwitchResult.SUCCESS)
        val exec = RouteSwitchExecutor(switcher = stub, realSwitchEnabled = { true })
        assertTrue(exec.invoke(decision()))
        assertEquals(1, stub.applyCalls)
    }

    @Test
    fun `토글 ON - apply 실패(VERIFY_FAIL)면 false`() {
        val stub = StubSwitcher(SwitchResult.VERIFY_FAIL)
        val exec = RouteSwitchExecutor(switcher = stub, realSwitchEnabled = { true })
        assertFalse("실패 → FSM 백오프 유도", exec.invoke(decision()))
        assertEquals(1, stub.applyCalls)
    }

    @Test
    fun `switcher null(root 미확보) - 항상 dry-run 성공`() {
        val exec = RouteSwitchExecutor(switcher = null, realSwitchEnabled = { true })
        assertTrue(exec.invoke(decision()))
    }
}
