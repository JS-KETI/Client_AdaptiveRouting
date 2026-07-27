package dev.jsketi.adaptiverouting.vm

import androidx.lifecycle.ViewModel
import dev.jsketi.adaptiverouting.data.network.CellSignal
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent
import dev.jsketi.adaptiverouting.domain.usecase.FsmState
import dev.jsketi.adaptiverouting.service.BondingFeasibilityState
import dev.jsketi.adaptiverouting.service.DetectionState
import kotlinx.coroutines.flow.StateFlow

/**
 * 메인 화면 상태 보관 (산출물 A §11).
 *
 * Phase 1~2: 서비스가 [DetectionState](companion StateFlow)로 밀어넣는 감지·판정 산출물을 그대로 노출한다.
 * ViewModel 은 상태를 소유하지 않고 중계만 한다(서비스 프로세스 로컬 공유이므로 충분 — DetectionState 주석).
 * Phase 3: reapplyCount·root 상태·applied·실전환 토글 추가(산출물 A §11).
 */
class MainViewModel : ViewModel() {

    /** 서비스 감지 루프 기동 여부. */
    val serviceRunning: StateFlow<Boolean> = DetectionState.running

    /** 경로별 품질(Estimator 출력). */
    val quality: StateFlow<Map<NetworkPath, PathQuality>> = DetectionState.quality

    /** 실제 Android Network 핸들이 존재하는 경로. */
    val availablePaths: StateFlow<Set<NetworkPath>> = DetectionState.availablePaths

    /** OS 기본 송신 경로. */
    val osDefaultPath: StateFlow<NetworkPath?> = DetectionState.osDefaultPath

    /** WiFi 원시 RSSI(dBm). */
    val wifiRssiRaw: StateFlow<Int?> = DetectionState.wifiRssiRaw

    /** 셀 원시 신호 요약. */
    val cellSignalRaw: StateFlow<CellSignal?> = DetectionState.cellSignalRaw

    /** 셀 메트릭 권한 충족 여부. */
    val cellPermsGranted: StateFlow<Boolean> = DetectionState.cellPermsGranted

    /** Decision FSM 상태(Phase 2, 산출물 A §6·§11). */
    val fsmState: StateFlow<FsmState?> = DetectionState.fsmState

    /** 전환 결정 로그(최신 우선, Phase 2, §A11). */
    val decisionLog: StateFlow<List<DecisionEvent>> = DetectionState.decisionLog

    // ── Phase 3: 실전환·root 상태 (산출물 A §7·§11) ──

    /** root(su) 세션 확보 여부 — false 면 모니터 전용 배너(F6). */
    val rootAvailable: StateFlow<Boolean> = DetectionState.rootAvailable

    /** Switcher 가 실제 적용한 경로(§7.4). */
    val appliedPath: StateFlow<NetworkPath?> = DetectionState.appliedPath

    /** reconcile 재적용 누적 횟수(§7.6). */
    val reapplyCount: StateFlow<Int> = DetectionState.reapplyCount

    /** 재적용 폭풍 경고(§7.6·F8). */
    val reapplyStorm: StateFlow<Boolean> = DetectionState.reapplyStorm

    /** 실전환(root) 활성 토글(기본 OFF=dry-run). */
    val realSwitchEnabled: StateFlow<Boolean> = DetectionState.realSwitchEnabled

    /** 기기의 root policy-routing surface 지원 여부. */
    val preferenceControlAvailable: StateFlow<Boolean> = DetectionState.preferenceControlAvailable

    // ── 진단 로깅 (지침 — verbose 토글 + 로그 사용량) ──

    /** 진단 로거 verbose 토글(ON=매 tick SAMPLE·SHELL 전문). */
    val diagVerbose: StateFlow<Boolean> = DetectionState.diagVerbose

    /** 현재 진단 로그 총 바이트(UI 사용량 표시). */
    val diagLogBytes: StateFlow<Long> = DetectionState.diagLogBytes

    /** Phase 0 operator relay를 향한 WiFi·cell 동시 UDP/443 readiness. */
    val bondingFeasibility: StateFlow<BondingFeasibilityState> = DetectionState.bondingFeasibility
}
