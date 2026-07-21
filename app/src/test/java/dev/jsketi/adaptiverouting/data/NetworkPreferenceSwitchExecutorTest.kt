package dev.jsketi.adaptiverouting.data

import dev.jsketi.adaptiverouting.data.preference.NetworkPreferenceSwitcher
import dev.jsketi.adaptiverouting.data.preference.PreferenceReconcileResult
import dev.jsketi.adaptiverouting.data.preference.PreferenceSwitchResult
import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.usecase.SwitchDecision
import dev.jsketi.adaptiverouting.domain.usecase.SwitchTrigger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPreferenceSwitchExecutorTest {
    private class Stub(private val result: PreferenceSwitchResult) : NetworkPreferenceSwitcher {
        var calls = 0
        override val applied = MutableStateFlow<NetworkPath?>(null)
        override val reapplyCount = MutableStateFlow(0)
        override suspend fun prepare() = true
        override suspend fun apply(target: NetworkPath, reason: String): PreferenceSwitchResult {
            calls++
            return result
        }
        override suspend fun reconcile() = PreferenceReconcileResult(0)
        override suspend fun restoreDefault() = Unit
    }

    private val decision = SwitchDecision(
        target = NetworkPath.CELLULAR,
        reason = "test",
        trigger = SwitchTrigger.DEGRADED,
        triggerLevel = DetectorLevel.DEGRADED,
        scoreActive = 20,
        scoreTarget = 80,
        tau = null,
        dryRun = false,
    )

    @Test
    fun `dry-run은 실행부를 호출하지 않고 성공한다`() {
        val stub = Stub(PreferenceSwitchResult.APPLY_FAIL)
        assertTrue(NetworkPreferenceSwitchExecutor(stub) { false }.invoke(decision))
        assertEquals(0, stub.calls)
    }

    @Test
    fun `실전환 결과를 FSM boolean으로 매핑한다`() {
        assertTrue(NetworkPreferenceSwitchExecutor(Stub(PreferenceSwitchResult.SUCCESS)) { true }.invoke(decision))
        assertFalse(NetworkPreferenceSwitchExecutor(Stub(PreferenceSwitchResult.VERIFY_FAIL)) { true }.invoke(decision))
    }
}
