package dev.jsketi.adaptiverouting.vm

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 메인 화면 상태 보관. Phase 0에서는 서비스 시작/중지 요청 여부만 보유한다.
 * TODO(Phase 1+): FSM state·PathQuality·reapplyCount·root 상태를 StateFlow로 노출(산출물 A §11).
 */
class MainViewModel : ViewModel() {

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    fun onServiceStarted() {
        _serviceRunning.value = true
    }

    fun onServiceStopped() {
        _serviceRunning.value = false
    }
}
