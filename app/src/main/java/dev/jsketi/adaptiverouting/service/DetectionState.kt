package dev.jsketi.adaptiverouting.service

import dev.jsketi.adaptiverouting.data.network.CellSignal
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent
import dev.jsketi.adaptiverouting.domain.usecase.FsmPhase
import dev.jsketi.adaptiverouting.domain.usecase.FsmState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Service ↔ UI 상태 공유 (산출물 A §11).
 *
 * **선택 근거(지침): companion StateFlow 방식.** Phase 1의 UI 는 서비스가 산출한 감지 데이터를
 * 단방향으로 읽기만 한다(명령은 start/stop 인텐트로 충분). bound-service 는 IPC·바인딩 생명주기
 * 관리 비용이 있어 이 단순 읽기 흐름에는 과하다. 프로세스 단일(폰 로컬 서비스)이므로 정적 StateFlow
 * 공유가 가장 단순하고 충분하다. Phase 3에서 양방향 제어(모드 전환·teardown 버튼)가 늘면 재검토.
 *
 * 서비스가 감지 컴포넌트에서 값을 밀어넣고(update…), UI(ViewModel)가 collect 한다.
 * 서비스 미기동 시 기본값(빈 맵·false·null)을 노출한다.
 */
object DetectionState {

    private val _running = MutableStateFlow(false)
    /** 서비스 감지 루프 기동 여부. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _quality = MutableStateFlow<Map<NetworkPath, PathQuality>>(emptyMap())
    /** 경로별 품질(Estimator 출력). */
    val quality: StateFlow<Map<NetworkPath, PathQuality>> = _quality.asStateFlow()

    private val _osDefaultPath = MutableStateFlow<NetworkPath?>(null)
    /** OS 기본 송신 경로(WarmKeeper). */
    val osDefaultPath: StateFlow<NetworkPath?> = _osDefaultPath.asStateFlow()

    private val _wifiRssiRaw = MutableStateFlow<Int?>(null)
    /** WiFi 원시 RSSI(dBm, 최신). */
    val wifiRssiRaw: StateFlow<Int?> = _wifiRssiRaw.asStateFlow()

    private val _cellSignalRaw = MutableStateFlow<CellSignal?>(null)
    /** 셀 원시 신호 요약(최신). null=n/a. */
    val cellSignalRaw: StateFlow<CellSignal?> = _cellSignalRaw.asStateFlow()

    private val _cellPermsGranted = MutableStateFlow(true)
    /** 셀 메트릭 권한(READ_PHONE_STATE+FINE_LOCATION) 충족 여부. false면 UI 에 "권한 필요" 표시. */
    val cellPermsGranted: StateFlow<Boolean> = _cellPermsGranted.asStateFlow()

    // ── Phase 2: Decision FSM 상태·전환 로그 (산출물 A §6 로깅·§11 전환 로그 리스트) ──

    private val _fsmState = MutableStateFlow<FsmState?>(null)
    /** Decision FSM 상태(단계·활성 경로·MANUAL·동결·lockout). null=FSM 미기동. */
    val fsmState: StateFlow<FsmState?> = _fsmState.asStateFlow()

    private val _decisionLog = MutableStateFlow<List<DecisionEvent>>(emptyList())
    /** 최근 전환 결정 로그(최신 우선). UI "전환 로그" 리스트(§A11). */
    val decisionLog: StateFlow<List<DecisionEvent>> = _decisionLog.asStateFlow()

    fun setRunning(v: Boolean) { _running.value = v }
    fun updateQuality(v: Map<NetworkPath, PathQuality>) { _quality.value = v }
    fun updateOsDefaultPath(v: NetworkPath?) { _osDefaultPath.value = v }
    fun updateWifiRssiRaw(v: Int?) { _wifiRssiRaw.value = v }
    fun updateCellSignalRaw(v: CellSignal?) { _cellSignalRaw.value = v }
    fun updateCellPermsGranted(v: Boolean) { _cellPermsGranted.value = v }
    fun updateFsmState(v: FsmState?) { _fsmState.value = v }
    /** 결정 로그(오래된→최신)를 최신 우선으로 뒤집어 노출(UI 리스트 상단이 최신). */
    fun updateDecisionLog(v: List<DecisionEvent>) { _decisionLog.value = v.asReversed() }

    /** 서비스 중지 시 값 초기화(UI 가 stale 데이터를 붙잡지 않도록). */
    fun reset() {
        _running.value = false
        _quality.value = emptyMap()
        _osDefaultPath.value = null
        _wifiRssiRaw.value = null
        _cellSignalRaw.value = null
        _fsmState.value = null
        _decisionLog.value = emptyList()
    }
}
