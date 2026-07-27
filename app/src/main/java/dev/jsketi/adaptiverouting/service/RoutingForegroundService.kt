package dev.jsketi.adaptiverouting.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.jsketi.adaptiverouting.BuildConfig
import dev.jsketi.adaptiverouting.MainActivity
import dev.jsketi.adaptiverouting.R
import dev.jsketi.adaptiverouting.data.NetworkPreferenceSwitchExecutor
import dev.jsketi.adaptiverouting.data.QualityEstimatorAdapter
import dev.jsketi.adaptiverouting.data.RoutingDecisionAdapter
import dev.jsketi.adaptiverouting.data.bonding.DeviceInteractiveMonitor
import dev.jsketi.adaptiverouting.data.bonding.transport.AndroidDualLegProbeController
import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeState
import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeStatus
import dev.jsketi.adaptiverouting.data.bonding.transport.DualLegProbeConfig
import dev.jsketi.adaptiverouting.data.bonding.transport.UdpEchoEndpoint
import dev.jsketi.adaptiverouting.data.log.DiagCategory
import dev.jsketi.adaptiverouting.data.log.DiagFields
import dev.jsketi.adaptiverouting.data.log.DiagLevel
import dev.jsketi.adaptiverouting.data.log.DiagLogger
import dev.jsketi.adaptiverouting.data.log.LogExporter
import dev.jsketi.adaptiverouting.data.log.LoggingRootShell
import dev.jsketi.adaptiverouting.data.network.CellSignal
import dev.jsketi.adaptiverouting.data.network.NetworkWarmKeeper
import dev.jsketi.adaptiverouting.data.network.SignalCollector
import dev.jsketi.adaptiverouting.data.probe.PathProber
import dev.jsketi.adaptiverouting.data.preference.NetworkPreferenceCommands
import dev.jsketi.adaptiverouting.data.preference.PreferenceCapabilities
import dev.jsketi.adaptiverouting.data.preference.PreferenceSwitchEvent
import dev.jsketi.adaptiverouting.data.preference.RootNetworkPreferenceSwitcher
import dev.jsketi.adaptiverouting.data.preference.RootTetherFastPath
import dev.jsketi.adaptiverouting.data.preference.TetherUpstream
import dev.jsketi.adaptiverouting.data.root.SuRootShell
import dev.jsketi.adaptiverouting.data.tether.TetherController
import dev.jsketi.adaptiverouting.data.tether.TetherDetect
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.model.SignalKind
import dev.jsketi.adaptiverouting.domain.usecase.FsmConfig
import dev.jsketi.adaptiverouting.domain.usecase.Mode
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 전환 실행부와 감지 파이프라인을 소유하는 Foreground Service.
 *
 * ## 시작 시퀀스
 * RootShell 확보 → `cmd wifi` surface 점검·stale override 원복 → WarmKeeper → Collector → Prober →
 * Adapter(Estimator) → FSM(DecisionAdapter) → 기본망 선호 reconcile 워치독. root 실패 시 **모니터 전용 모드**:
 * 감지·판정·로깅은 지속하고 전환만 불가하며 UI 배너를 띄운다.
 *
 * ## 종료 시퀀스
 * FSM 정지 → WiFi scorer reset·구형 S1 규칙 청소 → 나머지 역순.
 *
 * 감지·전환 산출물은 [DetectionState](companion StateFlow)로 UI 에 공유한다(방식 선택 근거는 DetectionState 주석).
 */
class RoutingForegroundService : Service() {

    // 컴포넌트 상태를 DetectionState 로 펌프하는 수집 코루틴 스코프.
    private var serviceScope: CoroutineScope? = null

    // 감지 컴포넌트(기동 순서대로 보유, 중지는 역순).
    private var warmKeeper: NetworkWarmKeeper? = null
    private var collector: SignalCollector? = null
    private var prober: PathProber? = null
    private var adapter: QualityEstimatorAdapter? = null
    private var decisionAdapter: RoutingDecisionAdapter? = null

    // Multipath Phase 0: USB PC가 연결된 동안만 두 Network에 고정한 UDP/443 echo와 wake lock을 유지한다.
    private var dualLegProbe: AndroidDualLegProbeController? = null
    private var interactiveMonitor: DeviceInteractiveMonitor? = null
    private var bondingWakeLock: PowerManager.WakeLock? = null
    private val bondingLifecycleLock = Any()
    private var bondTetherJob: Job? = null
    private var bondProbeStarted = false

    // 진단 로거(지침): 프로세스 수명 동안 유지. onCreate 에서 생성·크래시 핸들러 등록, onDestroy 에서 stop.
    // 감지 시작/중지와 독립(LIFECYCLE·ERROR 는 서비스 생성 시점부터 기록). 실전환 셸 래핑·SAMPLE 펌프에 사용.
    private var diag: DiagLogger? = null

    // OS 기본망 선호 전환 컴포넌트.
    private var rootShell: SuRootShell? = null
    private var switcher: RootNetworkPreferenceSwitcher? = null
    // 테더(PC) 감시. 새 실행부는 iface를 netd pref 21000 upstream 검증에만 사용한다.
    private var tetherController: TetherController? = null
    @Volatile private var capabilityHolder =
        PreferenceCapabilities(wifiScoreControl = false, ipRuleInspection = false)

    @Volatile private var started = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // 진단 로거 기동 + 크래시 핸들러 등록(지침 §1). 감지 시작 전부터 LIFECYCLE·ERROR 를 남긴다.
        val logger = DiagLogger(File(filesDir, "diag"), verbose = DetectionState.diagVerbose.value)
        logger.start()
        logger.installCrashHandler()
        diag = logger
        DetectionState.updateDiagLogBytes(logger.currentSizeBytes())
        logger.log(
            DiagCategory.LIFECYCLE, DiagLevel.INFO,
            listOf("event" to "service_onCreate"),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_MODE -> {
                applyModeFromIntent(intent)
                return START_STICKY
            }
            ACTION_SET_REAL_SWITCH -> {
                applyRealSwitchFromIntent(intent)
                return START_STICKY
            }
            ACTION_TEARDOWN -> {
                applyTeardownFromUi()
                return START_STICKY
            }
            ACTION_SET_VERBOSE -> {
                applyVerboseFromIntent(intent)
                return START_STICKY
            }
            ACTION_FAILSAFE_RESTORE -> {
                startAsForeground()
                restoreFailsafeAndStop(startId)
                return START_NOT_STICKY
            }
            else -> {
                startAsForeground()
                startDetection()
            }
        }
        return START_STICKY
    }

    /** UI 실전환 토글. OFF는 즉시 WiFi score override를 reset해 Android 기본 선택으로 복귀한다. */
    private fun applyRealSwitchFromIntent(intent: Intent) {
        val enabled = intent.getBooleanExtra(EXTRA_REAL_SWITCH, false)
        DetectionState.updateRealSwitchEnabled(enabled)
        val sw = switcher
        val shell = rootShell
        diag?.log(
            DiagCategory.LIFECYCLE, DiagLevel.INFO,
            listOf("event" to "real_switch_changed", "enabled" to enabled, "root" to (shell?.available?.value ?: false)),
        )
        Log.i(TAG, "SET_REAL_SWITCH → $enabled (root=${shell?.available?.value})")
        if (sw == null) return
        serviceScope?.launch(Dispatchers.IO) {
            if (enabled && shell?.available?.value == true) {
                sw.reconcile()
            } else if (!enabled) {
                restoreDefaultAndSync(sw, "real switch disabled")
            }
        }
    }

    /** UI 진단 verbose 토글 반영(지침). 로거 + DetectionState 갱신, LIFECYCLE 기록. */
    private fun applyVerboseFromIntent(intent: Intent) {
        val v = intent.getBooleanExtra(EXTRA_VERBOSE, false)
        DetectionState.updateDiagVerbose(v)
        diag?.setVerbose(v)
        diag?.log(DiagCategory.LIFECYCLE, DiagLevel.INFO, listOf("event" to "verbose_changed", "verbose" to v))
        Log.i(TAG, "SET_VERBOSE → $v")
    }

    /** UI 원복 버튼. WiFi 점수와 구형 S1 잔존물을 정리해 stock 기본망/테더링으로 복귀한다. */
    private fun applyTeardownFromUi() {
        val sw = switcher ?: return
        DetectionState.updateRealSwitchEnabled(false)
        Log.i(TAG, "RESTORE_DEFAULT (UI 원복 버튼)")
        serviceScope?.launch(Dispatchers.IO) { restoreDefaultAndSync(sw, "UI restore") }
    }

    private suspend fun restoreDefaultAndSync(
        sw: RootNetworkPreferenceSwitcher,
        reason: String,
    ) {
        val warm = warmKeeper
        val before = warm?.osDefaultPath?.value
        val hadAppliedPreference = sw.applied.value != null
        sw.restoreDefault()
        val observed = if (warm != null && hadAppliedPreference) {
            withTimeoutOrNull(RESTORE_SYNC_TIMEOUT_MS) {
                warm.osDefaultPath.first { it != null && it != before }
            } ?: warm.osDefaultPath.value
        } else {
            warm?.osDefaultPath?.value
        }
        if (!DetectionState.realSwitchEnabled.value) {
            decisionAdapter?.synchronizeActivePath(observed, reason)
        }
    }

    /** UI AUTO/MANUAL 토글 → FSM 모드 반영(§6.1). 서비스 미기동 시 무시. */
    private fun applyModeFromIntent(intent: Intent) {
        val da = decisionAdapter ?: return
        val manualPathName = intent.getStringExtra(EXTRA_MANUAL_PATH)
        val autoFailover = intent.getBooleanExtra(EXTRA_AUTO_FAILOVER, true)
        val mode = if (manualPathName == null) {
            Mode.Auto
        } else {
            val path = runCatching { NetworkPath.valueOf(manualPathName) }.getOrNull() ?: return
            Mode.Manual(path, autoFailover)
        }
        da.setMode(mode)
        diag?.log(
            DiagCategory.LIFECYCLE, DiagLevel.INFO,
            listOf("event" to "mode_changed", "mode" to mode.toString()),
        )
        Log.i(TAG, "SET_MODE → $mode")
    }

    override fun onDestroy() {
        stopDetection()
        diag?.log(DiagCategory.LIFECYCLE, DiagLevel.INFO, listOf("event" to "service_onDestroy"))
        diag?.stop()
        diag = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 감지 + 판정 + 전환 계층 기동 (산출물 A §9 시작 시퀀스).
     * 순서: RootShell 확보·바이너리 점검 → WarmKeeper(핸들) → Collector(신호) → Prober(RTT) →
     *       Adapter(Estimator) → Switcher(root) → DecisionAdapter(FSM, 실전환 배선) → 1s reconcile 워치독.
     * FSM 은 Phase 3에서 전용 스레드(실전환 대기 격리, §3). root 실패 시 모니터 전용 모드(F6).
     */
    private fun startDetection() {
        if (started) return
        started = true

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        serviceScope = scope

        // ── 1) RootShell 확보 ── 점수 명령 surface 점검과 startup 원복은 IO 코루틴에서 수행한다.
        val suShell = SuRootShell()
        rootShell = suShell
        // 모든 셸 명령(prepare/apply/verify/reconcile/restore)을 SHELL 카테고리로 기록한다.
        // SuRootShell 자체는 미수정(침습 최소, 지침 §2). available/close 는 위임. verbose 는 DetectionState 토글 조회.
        val shell = diag?.let { LoggingRootShell(suShell, it, verbose = { DetectionState.diagVerbose.value }) } ?: suShell

        val warm = NetworkWarmKeeper(this).also { it.start() }
        val coll = SignalCollector(this, warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val prb = PathProber(warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val adp = QualityEstimatorAdapter(coll.samples, prb.results).also { it.start() }

        // ── 1.5) 테더 iface 감시 ── netd pref 21000 upstream 검증과 구형 규칙 마이그레이션 청소에만 쓴다.
        val tc = TetherController(
            ipLinkProvider = {
                if (!shell.available.value) null
                else runCatching { shell.exec(NetworkPreferenceCommands.linkShow()).stdout }.getOrNull()
            },
        ).also { it.start() }
        tetherController = tc

        // ── 1.7) Multipath Phase 0 ── operator relay가 있을 때만 USB PC 수명에 맞춰 dual-leg UDP/443 gate를 연다.
        // 주소 미설정은 정상적인 DISABLED 상태이며 임의의 공용 endpoint로 트래픽을 보내지 않는다.
        var bondConfigurationError: String? = null
        val bondEndpoint = BuildConfig.BOND_PROBE_HOST.trim().takeIf { it.isNotEmpty() }?.let { host ->
            runCatching { UdpEchoEndpoint(host, BuildConfig.BOND_PROBE_PORT) }
                .onFailure {
                    bondConfigurationError = "${it.javaClass.simpleName}: ${it.message.orEmpty().take(160)}"
                    diag?.logError("bond_probe_configuration", it)
                }
                .getOrNull()
        }
        DetectionState.updateBondConfiguration(
            configured = bondEndpoint != null,
            error = bondConfigurationError,
        )

        val screenState = bondEndpoint?.let {
            DeviceInteractiveMonitor(this).also { monitor -> monitor.start() }
        }
        interactiveMonitor = screenState
        val bondController = bondEndpoint?.let { endpoint ->
            AndroidDualLegProbeController(
                wifiNetwork = warm.wifiNetwork,
                cellularNetwork = warm.cellularNetwork,
                config = DualLegProbeConfig(endpoint = endpoint),
                deviceInteractive = checkNotNull(screenState).interactive,
            )
        }
        dualLegProbe = bondController

        bondController?.let { controller ->
            scope.launch { controller.wifiState.collect(::onBondLegProbeState) }
            scope.launch { controller.cellularState.collect(::onBondLegProbeState) }
        }
        bondTetherJob = scope.launch {
            tc.tetherIface.collect { iface ->
                DetectionState.updateBondTetherInterface(iface)
                reconcileBondProbeLifecycle(iface)
            }
        }

        // ── 2) 기본망 선호 실행부 ── netd 수렴 중에만 짧은 forwarding/NAT 브리지를 사용한다.
        val tetherFastPath = RootTetherFastPath(
            shell = shell,
            tetherIface = { tc.tetherIface.value },
            upstreamFor = { path ->
                warm.linkPropsFor(path)?.let { properties ->
                    properties.interfaceName?.let { iface ->
                        val gateway = properties.routes
                            .firstOrNull { route ->
                                route.isDefaultRoute &&
                                    route.hasGateway() &&
                                    route.gateway is java.net.Inet4Address
                            }
                            ?.gateway
                            ?.hostAddress
                        TetherUpstream(iface, gateway)
                    }
                }
            },
            leaseFile = File(filesDir, "tether_fast_path.lease"),
            onEvent = ::onPreferenceSwitchEvent,
        )
        val sw = RootNetworkPreferenceSwitcher(
            shell = shell,
            targetIface = { path -> warm.linkPropsFor(path)?.interfaceName },
            handlePresent = { path -> warm.networkFor(path) != null },
            boundProbeOk = { path -> prb.probeOnce(path).let { !it.timeout && it.rttMs != null } },
            unboundProbeOk = { path -> prb.probeUnbound(path).let { !it.timeout && it.rttMs != null } },
            osDefaultPath = { warm.osDefaultPath.value },
            tetherIface = { tc.tetherIface.value },
            wifiSessionId = { warm.wifiNetwork.value?.networkHandle },
            capabilities = { capabilityHolder },
            leaseFile = File(filesDir, "wifi_score_failsafe.lease"),
            tetherFastPath = tetherFastPath,
            onEvent = ::onPreferenceSwitchEvent,
        )
        switcher = sw

        // ── 3) FSM 배선 ── apply/verify 동안 FSM 전용 스레드만 대기하고 Estimator·프로브는 계속 돈다.
        val executor = NetworkPreferenceSwitchExecutor(
            switcher = sw,
            realSwitchEnabled = { DetectionState.realSwitchEnabled.value },
        )
        val dec = RoutingDecisionAdapter(
            quality = adp.quality,
            handlePresent = { path -> warm.networkFor(path) != null },
            timeoutStreaks = { adp.timeoutStreaks() },
            osDefaultPath = warm.osDefaultPath,
            estimatorOnSwitched = { ts -> adp.onSwitched(ts) },
            // 전파 자체가 10~20초이므로 복귀·재시도·재전환은 기존 S1보다 보수적으로 운용한다.
            // 짧은 τ 예측 코어는 변경하지 않고 L2 dwell만 줄여 정상상태 우위 전환을 일찍 시작한다.
            config = FsmConfig(
                wifiReturnDebounceMs = 5_000L,
                wifiReturnSustainMs = 15_000L,
                fleeHoldoffMs = 60_000L,
                fastReturnSustainMs = 10_000L,
                switchSuppressMs = 15_000L,
                dwellMs = 2_000L,
                backoffMs = listOf(5_000L, 10_000L, 20_000L),
                lockoutMs = 60_000L,
            ),
            switchExecutor = { decision -> executor.invoke(decision) },
            // 진단 DECISION 훅(지침 §2): 새 결정/전이 이벤트를 파일 로거로. 기존 링버퍼(StateFlow)는 그대로 유지·추가만.
            onDecisionEvent = { e ->
                diag?.log(DiagCategory.DECISION, if (e.dryRun) DiagLevel.INFO else DiagLevel.WARN, DiagFields.decision(e))
            },
        )

        warmKeeper = warm
        collector = coll
        prober = prb
        adapter = adp
        decisionAdapter = dec

        DetectionState.setRunning(true)
        DetectionState.updateCellPermsGranted(coll.cellPermissionsGranted())

        // 컴포넌트 StateFlow → DetectionState 펌프(UI 공유).
        scope.launch { adp.quality.collect { DetectionState.updateQuality(it) } }
        scope.launch { warm.osDefaultPath.collect { DetectionState.updateOsDefaultPath(it) } }
        scope.launch { coll.latestWifiRssi.collect { DetectionState.updateWifiRssiRaw(it) } }
        scope.launch { coll.latestCellSummary.collect { DetectionState.updateCellSignalRaw(it) } }
        scope.launch { dec.state.collect { DetectionState.updateFsmState(it) } }
        scope.launch { dec.log.collect { DetectionState.updateDecisionLog(it) } }
        // 실행부 상태 펌프.
        scope.launch { shell.available.collect { DetectionState.updateRootAvailable(it) } }
        scope.launch { sw.applied.collect { DetectionState.updateAppliedPath(it) } }
        scope.launch { sw.reapplyCount.collect { DetectionState.updateReapplyCount(it) } }

        // ── 진단 펌프(지침 §2) ──
        // SAMPLE 결합 지점 = 서비스 펌프(여기). 근거: Estimator 집계(adp.quality)와 원시 최신값
        // (coll.latestWifiRssi/latestCellSummary), streak(adp.timeoutStreaks)를 서비스만 한곳에서 다 본다.
        // adp.quality 는 0.5s tick 마다 갱신되므로 이를 구독하면 tick당 정확히 1회 SAMPLE 기회가 생긴다.
        // verbose 스로틀(4:1)은 DiagLogger.logSample 내부가 담당하므로 여기서는 매 tick 두 경로를 넘기기만 한다.
        scope.launch {
            adp.quality.collect { q ->
                logSampleTick(q, coll.latestWifiRssi.value, coll.latestCellSummary.value, adp.timeoutStreaks())
            }
        }
        // root available 변화 → LIFECYCLE.
        scope.launch {
            shell.available.collect { avail ->
                diag?.log(DiagCategory.LIFECYCLE, DiagLevel.INFO, listOf("event" to "root_available", "available" to avail))
            }
        }
        // 로그 사용량 주기 갱신(UI 표시) — 5s 마다.
        scope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                diag?.let { DetectionState.updateDiagLogBytes(it.currentSizeBytes()) }
                delay(5_000L)
            }
        }
        diag?.log(DiagCategory.LIFECYCLE, DiagLevel.INFO, listOf("event" to "startDetection"))

        // ── 4) surface 점검 + 무조건 startup 원복/구형 S1 청소 + 선호 lease 워치독 ──
        scope.launch(Dispatchers.IO) {
            val caps = runCatching { checkPreferenceCapabilities(shell) }
                .onFailure { diag?.logError("preference_capability_check", it) }
                .getOrDefault(PreferenceCapabilities(false, false))
            capabilityHolder = caps
            DetectionState.updatePreferenceControlAvailable(caps.wifiScoreControl)
            Log.i(TAG, "기본망 surface — wifiScore=${caps.wifiScoreControl} ipRule=${caps.ipRuleInspection}")
            // 프로세스 재시작·업그레이드 때 실전환 토글과 무관하게 fail-open 상태부터 확립한다.
            runCatching { sw.prepare() }
                .onFailure { diag?.logError("preference_prepare", it) }
            if (!isActive || !started) return@launch
            dec.start()
            reconcileWatchdog(sw, shell)
        }

        Log.i(TAG, "감지+판정+기본망 선호 계층 기동 완료")
    }

    /** Tether callback과 stopDetection의 check/start/stop을 같은 lock에서 직렬화해 orphan probe를 막는다. */
    private fun reconcileBondProbeLifecycle(tetherIface: String?) {
        synchronized(bondingLifecycleLock) {
            val controller = dualLegProbe
            val shouldRun = started && tetherIface != null && controller != null
            if (shouldRun && !bondProbeStarted) {
                setBondWakeLockHeld(true)
                runCatching { checkNotNull(controller).start() }
                    .onSuccess {
                        bondProbeStarted = true
                        diag?.log(
                            DiagCategory.LIFECYCLE,
                            DiagLevel.INFO,
                            listOf("event" to "bond_phase0_started", "tetherIface" to tetherIface),
                        )
                    }
                    .onFailure {
                        setBondWakeLockHeld(false)
                        diag?.logError("bond_phase0_start", it)
                    }
            } else if (!shouldRun && bondProbeStarted) {
                controller?.stop()
                bondProbeStarted = false
                setBondWakeLockHeld(false)
                diag?.log(
                    DiagCategory.LIFECYCLE,
                    DiagLevel.INFO,
                    listOf(
                        "event" to "bond_phase0_stopped",
                        "reason" to if (!started) "service_stopping" else "tether_detached",
                    ),
                )
            }
        }
    }

    /** Producer를 차단한 뒤 같은 lifecycle lock에서 controller와 wake lock을 함께 정리한다. */
    private fun stopBondingPhase0() {
        bondTetherJob?.cancel()
        bondTetherJob = null
        synchronized(bondingLifecycleLock) {
            dualLegProbe?.stop()
            dualLegProbe = null
            bondProbeStarted = false
            setBondWakeLockHeld(false)
        }
        interactiveMonitor?.stop()
        interactiveMonitor = null
    }

    /** Phase 0 결과를 UI와 구조화 로그에 함께 반영한다. PROBING은 직전 성공값을 보존하므로 DEBUG로만 남긴다. */
    private fun onBondLegProbeState(state: BondLegProbeState) {
        DetectionState.updateBondLeg(state)
        val level = when (state.status) {
            BondLegProbeStatus.FAILED -> DiagLevel.WARN
            BondLegProbeStatus.PROBING -> DiagLevel.DEBUG
            else -> DiagLevel.INFO
        }
        diag?.log(
            DiagCategory.LEG,
            level,
            listOf(
                "event" to "phase0_udp_echo",
                "leg" to state.leg.name,
                "status" to state.status.name,
                "networkHandle" to state.networkHandle,
                "generation" to state.generation,
                "attempt" to state.attempt,
                "rttMs" to state.rttMs,
                "payloadBytes" to state.validatedPayloadBytes,
                "nextProbeDelayMs" to state.nextProbeDelayMs,
                "error" to state.error,
            ),
        )
    }

    /** USB PC + configured relay 수명에 한정된 partial wake lock. 서비스 종료 경로에서 반드시 해제한다. */
    // 장기 네트워크 측정용 lock이므로 timeout 대신 테더 해제와 stopBondingPhase0에서 명시적으로 해제한다.
    @SuppressLint("WakelockTimeout", "Wakelock")
    @Synchronized
    private fun setBondWakeLockHeld(hold: Boolean) {
        val before = bondingWakeLock?.isHeld == true
        if (hold && !before) {
            val lock = bondingWakeLock ?: requireNotNull(getSystemService(PowerManager::class.java))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:bond-phase0")
                .also {
                    it.setReferenceCounted(false)
                    bondingWakeLock = it
                }
            runCatching { lock.acquire() }
                .onFailure { diag?.logError("bond_wake_lock_acquire", it) }
        } else if (!hold && before) {
            runCatching { bondingWakeLock?.release() }
                .onFailure { diag?.logError("bond_wake_lock_release", it) }
        }

        val held = bondingWakeLock?.isHeld == true
        DetectionState.updateBondWakeLockHeld(held)
        if (before != held) {
            diag?.log(
                DiagCategory.LIFECYCLE,
                DiagLevel.INFO,
                listOf("event" to "bond_wake_lock", "held" to held),
            )
        }
    }

    /**
     * 1s 주기 reconcile 워치독(§7.6). netd 덮어쓰기(IF down/up)·외부 간섭을 이벤트+주기로 방어한다.
     * 여기서는 주기 tick 을 담당하고, WarmKeeper 핸들/LinkProperties 변화 흡수는 reconcile() 내부가 처리한다
     * (LinkProperties diff → DesiredState 갱신). 실전환 비활성/ root 없으면 no-op 루프(부하 최소).
     */
    private suspend fun reconcileWatchdog(
        sw: RootNetworkPreferenceSwitcher,
        shell: dev.jsketi.adaptiverouting.data.root.RootShell,
    ) {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            if (DetectionState.realSwitchEnabled.value && shell.available.value) {
                runCatching { sw.reconcile() }
                    .onFailure { Log.w(TAG, "reconcile 실패(무시·다음 tick 재시도): ${it.message}") }
            }
            delay(RECONCILE_TICK_MS)
        }
    }

    /** 기본망 전환 이벤트 → DetectionState/JSONL. */
    private fun onPreferenceSwitchEvent(ev: PreferenceSwitchEvent) {
        when (ev) {
            is PreferenceSwitchEvent.ReapplyStorm -> DetectionState.updateReapplyStorm(true)
            is PreferenceSwitchEvent.Reapplied -> if (!ev.storm) DetectionState.updateReapplyStorm(false)
            else -> {}
        }
        diag?.log(DiagCategory.SWITCH, DiagFields.switchLevel(ev), DiagFields.switch(ev))
        Log.i(TAG, "PreferenceSwitchEvent: $ev")
    }

    /**
     * 한 tick 의 두 경로 SAMPLE 을 진단 로거로(지침 §2). 원시 최신값 + Estimator 집계 + streak 결합.
     * WiFi 대표 채널=RSSI, 셀 대표 채널=RSRP. 스로틀(4:1)·verbose 는 DiagLogger.logSample 이 처리.
     */
    private fun logSampleTick(
        quality: Map<NetworkPath, PathQuality>,
        wifiRssi: Int?,
        cell: CellSignal?,
        streaks: Map<NetworkPath, Int>,
    ) {
        val logger = diag ?: return
        // 두 경로를 한 tick 단위로 넘긴다(스로틀·verbose 는 DiagLogger.logSampleTick 이 tick 단위로 판정).
        logger.logSampleTick(
            listOf(
                DiagFields.sample(
                    path = NetworkPath.WIFI,
                    quality = quality[NetworkPath.WIFI],
                    rawKind = SignalKind.RSSI.name,
                    raw = wifiRssi?.toDouble(),
                    rssi = wifiRssi,
                    cell = null,
                    timeoutStreak = streaks[NetworkPath.WIFI] ?: 0,
                ),
                DiagFields.sample(
                    path = NetworkPath.CELLULAR,
                    quality = quality[NetworkPath.CELLULAR],
                    rawKind = SignalKind.RSRP.name,
                    raw = cell?.rsrpDbm?.toDouble(),
                    rssi = null,
                    cell = cell,
                    timeoutStreak = streaks[NetworkPath.CELLULAR] ?: 0,
                ),
            ),
        )
    }

    /** `cmd wifi` score surface와 `ip rule` 검증 surface를 시작 시 1회 확인한다. */
    private suspend fun checkPreferenceCapabilities(
        shell: dev.jsketi.adaptiverouting.data.root.RootShell,
    ): PreferenceCapabilities =
        withContext(Dispatchers.IO) {
            dev.jsketi.adaptiverouting.data.root.BinaryResolver.resolve(shell)
        }

    /** 부팅 리시버가 호출하는 최소 원복 경로. 감지 계층을 띄우지 않고 score와 구형 규칙만 정리한다. */
    private fun restoreFailsafeAndStop(startId: Int) {
        if (serviceScope != null) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope
        scope.launch {
            val su = SuRootShell()
            val shell = diag?.let { LoggingRootShell(su, it, verbose = { DetectionState.diagVerbose.value }) } ?: su
            runCatching {
                shell.exec(NetworkPreferenceCommands.restoreDefault())
                val links = shell.exec(NetworkPreferenceCommands.linkShow()).stdout
                val tether = TetherDetect.pickTether(TetherDetect.parseIpLink(links))
                NetworkPreferenceCommands.legacyCleanup(tether).forEach { shell.exec(it) }
                File(filesDir, "wifi_score_failsafe.lease").delete()
            }.onFailure { Log.w(TAG, "부팅 failsafe 원복 실패: ${it.message}") }
            su.close()
            serviceScope = null
            stopSelf(startId)
        }
    }

    /** 감지+판정 계층 정리. 정상 종료는 항상 Android 기본망 선택으로 복귀한다. */
    private fun stopDetection() {
        if (!started) return
        started = false
        decisionAdapter?.stop(); decisionAdapter = null
        stopBondingPhase0()
        switcher?.let { sw ->
            runCatching { runBlocking(Dispatchers.IO) { sw.restoreDefault() } }
                .onFailure { Log.w(TAG, "기본망 원복 실패(lease failsafe 대기): ${it.message}") }
        }
        switcher = null
        tetherController?.stop(); tetherController = null
        serviceScope?.cancel()
        serviceScope = null
        // 역순: Bond probe → Adapter → Prober → Collector → WarmKeeper → RootShell
        adapter?.stop(); adapter = null
        prober?.stop(); prober = null
        collector?.stop(); collector = null
        warmKeeper?.stop(); warmKeeper = null
        rootShell?.close(); rootShell = null
        DetectionState.reset()
        Log.i(TAG, "감지+판정+기본망 선호 계층 정리 완료")
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // 장시간 USB 테더·두 경로를 유지하는 서비스이므로 Android 15 시간 제한이 있는 dataSync에 의존하지 않는다.
            // 부팅 failsafe도 같은 네트워크 설정 작업이며 CHANGE_NETWORK_STATE prerequisite를 충족한다.
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            startForeground(
                NOTIFICATION_ID,
                notification,
                types,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val contentIntent = android.app.PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.service_notification_title))
            .setContentText(getString(R.string.service_notification_text))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.service_channel_desc)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "RoutingFgService"
        private const val CHANNEL_ID = "adaptive_routing_service"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "dev.jsketi.adaptiverouting.action.START"
        const val ACTION_STOP = "dev.jsketi.adaptiverouting.action.STOP"
        const val ACTION_SET_MODE = "dev.jsketi.adaptiverouting.action.SET_MODE"
        const val ACTION_SET_REAL_SWITCH = "dev.jsketi.adaptiverouting.action.SET_REAL_SWITCH"
        const val ACTION_TEARDOWN = "dev.jsketi.adaptiverouting.action.TEARDOWN"
        const val ACTION_SET_VERBOSE = "dev.jsketi.adaptiverouting.action.SET_VERBOSE"
        const val ACTION_FAILSAFE_RESTORE = "dev.jsketi.adaptiverouting.action.FAILSAFE_RESTORE"
        private const val EXTRA_MANUAL_PATH = "manual_path"      // null=AUTO, "WIFI"/"CELLULAR"=MANUAL
        private const val EXTRA_AUTO_FAILOVER = "auto_failover"
        private const val EXTRA_REAL_SWITCH = "real_switch"      // 실전환(root) 활성 여부(지침 §3)
        private const val EXTRA_VERBOSE = "verbose"              // 진단 로거 verbose 여부

        private const val RECONCILE_TICK_MS = 1_000L             // §7.6 reconcile 워치독 1s 주기
        private const val RESTORE_SYNC_TIMEOUT_MS = 2_000L

        fun start(context: Context) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        /**
         * 운용 모드 설정 인텐트 발행(§6.1). [manualPath]=null 이면 AUTO, WIFI/CELLULAR 이면 MANUAL 고정.
         * @param autoFailover MANUAL 지정 경로 핸들 소실 시 자동 failover 여부(기본 on).
         */
        fun setMode(context: Context, manualPath: NetworkPath?, autoFailover: Boolean = true) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_SET_MODE
                putExtra(EXTRA_MANUAL_PATH, manualPath?.name)
                putExtra(EXTRA_AUTO_FAILOVER, autoFailover)
            }
            context.startService(intent)
        }

        /** 실전환(root) 활성 토글. OFF 시 WiFi score override를 즉시 reset한다. */
        fun setRealSwitch(context: Context, enabled: Boolean) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_SET_REAL_SWITCH
                putExtra(EXTRA_REAL_SWITCH, enabled)
            }
            context.startService(intent)
        }

        /** 원복 인텐트. Android 기본 scorer 복구 + 구형 S1 규칙 청소. */
        fun requestTeardown(context: Context) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_TEARDOWN
            }
            context.startService(intent)
        }

        /** 진단 verbose 토글 인텐트(지침). 서비스 미기동이어도 startService 로 onCreate 후 반영. */
        fun setVerbose(context: Context, enabled: Boolean) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_SET_VERBOSE
                putExtra(EXTRA_VERBOSE, enabled)
            }
            context.startService(intent)
        }

        /** 부팅 시 stale score override/구형 규칙을 fail-open 상태로 되돌리는 짧은 foreground 작업. */
        fun restoreDefaultAfterBoot(context: Context) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_FAILSAFE_RESTORE
            }
            context.startForegroundService(intent)
        }
    }
}
