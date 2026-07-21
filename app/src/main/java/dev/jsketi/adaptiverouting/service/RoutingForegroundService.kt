package dev.jsketi.adaptiverouting.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.jsketi.adaptiverouting.MainActivity
import dev.jsketi.adaptiverouting.R
import dev.jsketi.adaptiverouting.data.QualityEstimatorAdapter
import dev.jsketi.adaptiverouting.data.RouteSwitchExecutor
import dev.jsketi.adaptiverouting.data.RoutingDecisionAdapter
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
import dev.jsketi.adaptiverouting.data.root.BinaryCheck
import dev.jsketi.adaptiverouting.data.root.LinkInfo
import dev.jsketi.adaptiverouting.data.root.RootRouteSwitcher
import dev.jsketi.adaptiverouting.data.root.RouteCommands
import dev.jsketi.adaptiverouting.data.root.SuRootShell
import dev.jsketi.adaptiverouting.data.root.SwitchEvent
import dev.jsketi.adaptiverouting.data.tether.TetherController
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.model.SignalKind
import dev.jsketi.adaptiverouting.domain.usecase.Mode
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * 산출물 A §9 — Foreground Service (connectedDevice + dataSync).
 *
 * ## 시작 시퀀스 (§9)
 * RootShell 확보 → 바이너리 점검 → (실전환 토글 ON 이면) setup+reconcile → WarmKeeper → Collector → Prober →
 * Adapter(Estimator) → FSM(DecisionAdapter) → 1s reconcile 워치독. root 실패 시 **모니터 전용 모드**(F6):
 * 감지·판정·로깅은 지속하고 전환만 불가하며 UI 배너를 띄운다.
 *
 * ## 종료 시퀀스 (§9)
 * FSM 정지 → teardown()(규칙 원복, 설정 "종료 시 규칙 유지" 기본 off=원복, fail-open §1) → 나머지 역순.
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

    // 진단 로거(지침): 프로세스 수명 동안 유지. onCreate 에서 생성·크래시 핸들러 등록, onDestroy 에서 stop.
    // 감지 시작/중지와 독립(LIFECYCLE·ERROR 는 서비스 생성 시점부터 기록). 실전환 셸 래핑·SAMPLE 펌프에 사용.
    private var diag: DiagLogger? = null

    // Phase 3: root 전환 컴포넌트.
    private var rootShell: SuRootShell? = null
    private var switcher: RootRouteSwitcher? = null
    // Phase 4: 테더(PC) 감시. reconcile 이 tetherIface 를 받아 NAT 스캐폴드를 설치/제거(§7.3·§8).
    private var tetherController: TetherController? = null
    // 바이너리 점검 결과 홀더(§7.7·F11). 비동기 점검 완료 전까지 보수적 기본값(전부 존재)을 쓴다.
    // @Volatile: IO 코루틴이 쓰고 switcher(IO)가 읽는다 — 단일 참조 교체라 volatile 로 충분.
    // 비동기 점검 완료 전 보수적 기본값(전부 존재 가정 — 확장 탐색이 늦게 끝나도 전환이 정리 단계를 건너뛰지 않게).
    @Volatile private var binaryHolder: BinaryCheck =
        BinaryCheck(ip = true, iptables = true, sysctl = true, conntrackInvocation = "conntrack", ssInvocation = "ss")

    private var started = false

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
            else -> {
                startAsForeground()
                startDetection()
            }
        }
        return START_STICKY
    }

    /**
     * UI 실전환(root) 토글 반영(지침 §3). ON 전환 시 setup+reconcile 을 즉시 수행한다(아직 안 됐으면).
     * OFF 전환 시 teardown 으로 규칙을 원복(dry-run 복귀). 서비스 미기동/ root 미확보 시 무시.
     */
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
                sw.setup()
                sw.reconcile()
            } else if (!enabled) {
                // 실전환 해제 → 규칙 원복(fail-open, stock 복귀).
                sw.teardown()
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

    /** UI 원복 버튼(§7.2 teardown·§11). 규칙 전체 해제 → 폴스루 stock 복귀. */
    private fun applyTeardownFromUi() {
        val sw = switcher ?: return
        Log.i(TAG, "TEARDOWN (UI 원복 버튼)")
        serviceScope?.launch(Dispatchers.IO) { sw.teardown() }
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

        // ── 1) RootShell 확보(§9·§7.7) ── su 세션은 첫 명령(command -v) 시 생성 시도. 바이너리 점검은
        //    메인스레드 ANR 회피를 위해 아래 IO 코루틴에서 비동기 수행하고, 그 사이 보수적 기본값(전부 존재 가정)을
        //    switcher 에 공급한다. 점검 완료 시 binaryHolder 갱신 → switcher 가 실행 시점에 최신값을 읽는다.
        val suShell = SuRootShell()
        rootShell = suShell
        // 진단: 모든 셸 명령(setup/apply/reconcile/teardown·바이너리 점검)을 SHELL 카테고리로 로깅하도록 데코레이터로 감싼다.
        // SuRootShell 자체는 미수정(침습 최소, 지침 §2). available/close 는 위임. verbose 는 DetectionState 토글 조회.
        val shell = diag?.let { LoggingRootShell(suShell, it, verbose = { DetectionState.diagVerbose.value }) } ?: suShell

        val warm = NetworkWarmKeeper(this).also { it.start() }
        val coll = SignalCollector(this, warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val prb = PathProber(warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val adp = QualityEstimatorAdapter(coll.samples, prb.results).also { it.start() }

        // ── 1.5) TetherController(§8, Phase 4) ── 테더(PC) iface 감시.
        //   테더 IF 감지는 **root 셸 `ip -o link show` 우선**(자바 NetworkInterface 는 Android 11+ 에서 테더
        //   IF(ncm0 등)를 못 봄 — 실기기 버그 원인). PC IP 는 `ip neigh` 로 best-effort.
        val tc = TetherController(
            ipLinkProvider = {
                if (!shell.available.value) null
                else runCatching { shell.exec(RouteCommands.linkShow()).stdout }.getOrNull()
            },
            pcIpResolver = { t ->
                if (!shell.available.value) null
                else runCatching {
                    dev.jsketi.adaptiverouting.data.tether.TetherDetect.parseNeighIpv4(
                        shell.exec(RouteCommands.neighShow(t)).stdout,
                    )
                }.getOrNull()
            },
        ).also { it.start() }
        tetherController = tc

        // ── 2) Switcher(root, §7) ── LinkProperties→LinkInfo·핸들·probeOnce·바이너리·테더 주입. 이벤트는 DetectionState 로.
        val sw = RootRouteSwitcher(
            shell = shell,
            linkInfoFor = { path -> LinkInfo.from(warm.linkPropsFor(path)) },
            handlePresent = { path -> warm.networkFor(path) != null },
            probeOnce = { path -> prb.probeOnce(path) },
            probeUnbound = { path -> prb.probeUnbound(path) },   // §7.4-5c VERIFY(c) 비바인딩.
            binaries = { binaryHolder },                         // 비동기 점검 완료 시점의 최신값을 읽음.
            tetherIfaceFor = { tc.tetherIface.value },           // §7.3·§8 Phase 4 — NAT 스캐폴드 대상.
            pcIpFor = { tc.pcIp.value },                         // §7.4-5b VERIFY(b) best-effort.
            onEvent = { ev -> onSwitchEvent(ev) },
        )
        switcher = sw

        // ── 3) FSM 실전환 배선(§7.4·§9, 지침 §3) ── executor 는 설정 토글 OFF 면 dry-run 가상 성공.
        val executor = RouteSwitchExecutor(
            switcher = sw,
            realSwitchEnabled = { DetectionState.realSwitchEnabled.value },
        )
        val dec = RoutingDecisionAdapter(
            quality = adp.quality,
            handlePresent = { path -> warm.networkFor(path) != null },
            timeoutStreaks = { adp.timeoutStreaks() },
            osDefaultPath = warm.osDefaultPath,
            estimatorOnSwitched = { ts -> adp.onSwitched(ts) },
            switchExecutor = { decision -> executor.invoke(decision) },
            // 진단 DECISION 훅(지침 §2): 새 결정/전이 이벤트를 파일 로거로. 기존 링버퍼(StateFlow)는 그대로 유지·추가만.
            onDecisionEvent = { e ->
                diag?.log(DiagCategory.DECISION, if (e.dryRun) DiagLevel.INFO else DiagLevel.WARN, DiagFields.decision(e))
            },
        ).also { it.start() }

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
        // Phase 3 상태 펌프.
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

        // ── 4) 바이너리 점검(비동기·IO, ANR 회피) + 토글 ON 이면 setup+reconcile(§9) → 1s 워치독(§7.6) ──
        scope.launch(Dispatchers.IO) {
            val binaries = checkBinaries(shell)
            binaryHolder = binaries
            DetectionState.updateConntrackAvailable(binaries.conntrack)
            Log.i(TAG, "바이너리 점검 — ip=${binaries.ip} iptables=${binaries.iptables} sysctl=${binaries.sysctl} " +
                "conntrack=${binaries.conntrackInvocation ?: "부재"} ss=${binaries.ssInvocation ?: "부재(F11)"}")

            if (DetectionState.realSwitchEnabled.value && shell.available.value) {
                sw.setup()
                sw.reconcile()
            }
            // ── 5) 1s reconcile 워치독(§7.6) ── 실전환 활성 && root 있을 때만 재적용. 핸들/링크 변화는 reconcile 내부 흡수.
            reconcileWatchdog(sw, shell)
        }

        Log.i(TAG, "감지+판정+전환 계층 기동 완료 (RootShell→WarmKeeper→…→Switcher→FSM→워치독)")
    }

    /**
     * 1s 주기 reconcile 워치독(§7.6). netd 덮어쓰기(IF down/up)·외부 간섭을 이벤트+주기로 방어한다.
     * 여기서는 주기 tick 을 담당하고, WarmKeeper 핸들/LinkProperties 변화 흡수는 reconcile() 내부가 처리한다
     * (LinkProperties diff → DesiredState 갱신). 실전환 비활성/ root 없으면 no-op 루프(부하 최소).
     */
    private suspend fun reconcileWatchdog(sw: RootRouteSwitcher, shell: dev.jsketi.adaptiverouting.data.root.RootShell) {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            if (DetectionState.realSwitchEnabled.value && shell.available.value) {
                runCatching { sw.reconcile() }
                    .onFailure { Log.w(TAG, "reconcile 실패(무시·다음 tick 재시도): ${it.message}") }
            }
            delay(RECONCILE_TICK_MS)
        }
    }

    /** Switcher 이벤트(§10) → DetectionState/로그 반영. storm 은 UI 경고 플래그로. */
    private fun onSwitchEvent(ev: SwitchEvent) {
        when (ev) {
            is SwitchEvent.ReapplyStorm -> DetectionState.updateReapplyStorm(true)
            is SwitchEvent.Reapplied -> if (!ev.storm) DetectionState.updateReapplyStorm(false)
            else -> {}
        }
        // 진단 SWITCH 로깅(지침 §2). onEvent 는 IO 스레드에서 오지만 DiagLogger 가 큐잉하므로 안전.
        diag?.log(DiagCategory.SWITCH, DiagFields.switchLevel(ev), DiagFields.switch(ev))
        Log.i(TAG, "SwitchEvent: $ev")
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

    /**
     * 시작 시 1회 바이너리 점검·확장 탐색(§7.7·F11). su 없으면 첫 exec 가 sessionError → 전부 false/null(F6).
     * conntrack 대체 경로(vendor/xbin/Magisk)·busybox·ss fallback 탐색은 [BinaryResolver] 가 담당(순수 로직 위임).
     */
    private suspend fun checkBinaries(shell: dev.jsketi.adaptiverouting.data.root.RootShell): BinaryCheck =
        withContext(Dispatchers.IO) {
            dev.jsketi.adaptiverouting.data.root.BinaryResolver.resolve(shell)
        }

    /** 감지+판정+전환 계층 정리 — 기동 역순 (MoQ stop() 정리 패턴). 종료 시 teardown(규칙 원복, §9). */
    private fun stopDetection() {
        if (!started) return
        started = false
        // 종료 시퀀스(§9): FSM 정지 후 teardown(규칙 원복, 기본 off=원복 fail-open §1).
        decisionAdapter?.stop(); decisionAdapter = null
        // teardown 은 스코프 취소 전에 동기 실행(규칙을 확실히 원복). "종료 시 규칙 유지" 설정은 후속(기본 원복).
        switcher?.let { sw ->
            runCatching { runBlocking(Dispatchers.IO) { sw.teardown() } }
                .onFailure { Log.w(TAG, "teardown 실패(무시): ${it.message}") }
        }
        switcher = null
        tetherController?.stop(); tetherController = null   // Phase 4 테더 감시 정지(teardown 이 스캐폴드는 이미 원복)
        serviceScope?.cancel()
        serviceScope = null
        // 역순: Adapter → Prober → Collector → WarmKeeper → RootShell
        adapter?.stop(); adapter = null
        prober?.stop(); prober = null
        collector?.stop(); collector = null
        warmKeeper?.stop(); warmKeeper = null
        rootShell?.close(); rootShell = null
        DetectionState.reset()
        Log.i(TAG, "감지+판정+전환 계층 정리 완료 (FSM정지→teardown→역순)")
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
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
        private const val EXTRA_MANUAL_PATH = "manual_path"      // null=AUTO, "WIFI"/"CELLULAR"=MANUAL
        private const val EXTRA_AUTO_FAILOVER = "auto_failover"
        private const val EXTRA_REAL_SWITCH = "real_switch"      // 실전환(root) 활성 여부(지침 §3)
        private const val EXTRA_VERBOSE = "verbose"              // 진단 로거 verbose 여부

        private const val RECONCILE_TICK_MS = 1_000L             // §7.6 reconcile 워치독 1s 주기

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

        /** 실전환(root) 활성 토글 인텐트(지침 §3, 기본 OFF). ON 시 setup+reconcile, OFF 시 teardown. */
        fun setRealSwitch(context: Context, enabled: Boolean) {
            val intent = Intent(context, RoutingForegroundService::class.java).apply {
                action = ACTION_SET_REAL_SWITCH
                putExtra(EXTRA_REAL_SWITCH, enabled)
            }
            context.startService(intent)
        }

        /** 원복(전체 규칙 해제) 인텐트(§7.2 teardown·§11 원복 버튼). */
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
    }
}
