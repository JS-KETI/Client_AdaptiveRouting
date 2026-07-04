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
import dev.jsketi.adaptiverouting.data.RoutingDecisionAdapter
import dev.jsketi.adaptiverouting.data.network.NetworkWarmKeeper
import dev.jsketi.adaptiverouting.data.network.SignalCollector
import dev.jsketi.adaptiverouting.data.probe.PathProber
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.usecase.Mode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 산출물 A §9 — Foreground Service (connectedDevice + dataSync).
 *
 * Phase 1: 감지 계층 오케스트레이션. 시작 시퀀스(§9)의 Phase 1 부분만 기동한다:
 *   WarmKeeper → Collector → Prober → Adapter (RootShell·reconcile·FSM·watchdog 은 Phase 2~3).
 * 중지 시 역순으로 정리한다(MoQ stop() 정리 패턴 — 코루틴 스코프 취소 + 각 컴포넌트 stop()).
 *
 * 감지 산출물은 [DetectionState](companion StateFlow)로 UI 에 공유한다(방식 선택 근거는 DetectionState 주석).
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

    private var started = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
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
            else -> {
                startAsForeground()
                startDetection()
            }
        }
        return START_STICKY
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
        Log.i(TAG, "SET_MODE → $mode")
    }

    override fun onDestroy() {
        stopDetection()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 감지 + 판정 계층 기동 (산출물 A §9 시작 시퀀스).
     * 순서: WarmKeeper(핸들) → Collector(신호) → Prober(RTT) → Adapter(Estimator) → DecisionAdapter(FSM).
     * FSM 은 Estimator 어댑터의 confined 디스패처를 공유해 판정까지 단일 스레드로 유지한다(Phase 1 보고 권고).
     */
    private fun startDetection() {
        if (started) return
        started = true

        val warm = NetworkWarmKeeper(this).also { it.start() }
        val coll = SignalCollector(this, warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val prb = PathProber(warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val adp = QualityEstimatorAdapter(coll.samples, prb.results).also { it.start() }
        // Phase 2: Decision FSM 어댑터. switchExecutor 미지정 → 기본 가상 성공(로그만, 실제 전환 없음).
        val dec = RoutingDecisionAdapter(
            quality = adp.quality,
            handlePresent = { path -> warm.networkFor(path) != null },
            timeoutStreaks = { adp.timeoutStreaks() },
            osDefaultPath = warm.osDefaultPath,
            confined = adp.confinedDispatcher(),
            estimatorOnSwitched = { ts -> adp.onSwitched(ts) },
        ).also { it.start() }

        warmKeeper = warm
        collector = coll
        prober = prb
        adapter = adp
        decisionAdapter = dec

        // 컴포넌트 StateFlow → DetectionState 펌프(UI 공유).
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        serviceScope = scope
        DetectionState.setRunning(true)
        DetectionState.updateCellPermsGranted(coll.cellPermissionsGranted())
        scope.launch { adp.quality.collect { DetectionState.updateQuality(it) } }
        scope.launch { warm.osDefaultPath.collect { DetectionState.updateOsDefaultPath(it) } }
        scope.launch { coll.latestWifiRssi.collect { DetectionState.updateWifiRssiRaw(it) } }
        scope.launch { coll.latestCellSummary.collect { DetectionState.updateCellSignalRaw(it) } }
        scope.launch { dec.state.collect { DetectionState.updateFsmState(it) } }
        scope.launch { dec.log.collect { DetectionState.updateDecisionLog(it) } }
        Log.i(TAG, "감지+판정 계층 기동 완료 (WarmKeeper→Collector→Prober→Adapter→DecisionAdapter)")
    }

    /** 감지+판정 계층 정리 — 기동 역순 (MoQ stop() 정리 패턴). */
    private fun stopDetection() {
        if (!started) return
        started = false
        serviceScope?.cancel()
        serviceScope = null
        // 역순: DecisionAdapter → Adapter → Prober → Collector → WarmKeeper
        decisionAdapter?.stop(); decisionAdapter = null
        adapter?.stop(); adapter = null
        prober?.stop(); prober = null
        collector?.stop(); collector = null
        warmKeeper?.stop(); warmKeeper = null
        DetectionState.reset()
        Log.i(TAG, "감지+판정 계층 정리 완료 (역순)")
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
        private const val EXTRA_MANUAL_PATH = "manual_path"      // null=AUTO, "WIFI"/"CELLULAR"=MANUAL
        private const val EXTRA_AUTO_FAILOVER = "auto_failover"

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
    }
}
