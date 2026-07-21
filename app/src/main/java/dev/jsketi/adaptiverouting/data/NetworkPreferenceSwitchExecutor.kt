package dev.jsketi.adaptiverouting.data

import android.util.Log
import dev.jsketi.adaptiverouting.data.preference.NetworkPreferenceSwitcher
import dev.jsketi.adaptiverouting.domain.usecase.SwitchDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** FSM의 동기 콜백과 최대 25초 걸릴 수 있는 기본망 apply/verify 경계를 잇는다. */
class NetworkPreferenceSwitchExecutor(
    private val switcher: NetworkPreferenceSwitcher?,
    private val realSwitchEnabled: () -> Boolean,
) {
    fun invoke(decision: SwitchDecision): Boolean {
        val preferenceSwitcher = switcher
        if (preferenceSwitcher == null || !realSwitchEnabled()) {
            Log.d(TAG, "dry-run target=${decision.target}")
            return true
        }
        return runBlocking {
            val result = withContext(Dispatchers.IO) {
                preferenceSwitcher.apply(decision.target, decision.reason)
            }
            Log.i(TAG, "기본망 전환 결과 target=${decision.target} result=$result")
            result.isSuccess
        }
    }

    companion object { private const val TAG = "PreferenceExecutor" }
}
