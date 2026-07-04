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
import dev.jsketi.adaptiverouting.data.network.NetworkWarmKeeper
import dev.jsketi.adaptiverouting.data.network.SignalCollector
import dev.jsketi.adaptiverouting.data.probe.PathProber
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
            else -> {
                startAsForeground()
                startDetection()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopDetection()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 감지 계층 기동 (산출물 A §9 시작 시퀀스의 Phase 1 부분).
     * 순서: WarmKeeper(핸들) → Collector(신호) → Prober(RTT) → Adapter(Estimator).
     */
    private fun startDetection() {
        if (started) return
        started = true

        val warm = NetworkWarmKeeper(this).also { it.start() }
        val coll = SignalCollector(this, warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val prb = PathProber(warm.wifiNetwork, warm.cellularNetwork).also { it.start() }
        val adp = QualityEstimatorAdapter(coll.samples, prb.results).also { it.start() }

        warmKeeper = warm
        collector = coll
        prober = prb
        adapter = adp

        // 컴포넌트 StateFlow → DetectionState 펌프(UI 공유).
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        serviceScope = scope
        DetectionState.setRunning(true)
        DetectionState.updateCellPermsGranted(coll.cellPermissionsGranted())
        scope.launch { adp.quality.collect { DetectionState.updateQuality(it) } }
        scope.launch { warm.osDefaultPath.collect { DetectionState.updateOsDefaultPath(it) } }
        scope.launch { coll.latestWifiRssi.collect { DetectionState.updateWifiRssiRaw(it) } }
        scope.launch { coll.latestCellSummary.collect { DetectionState.updateCellSignalRaw(it) } }
        Log.i(TAG, "감지 계층 기동 완료 (WarmKeeper→Collector→Prober→Adapter)")
    }

    /** 감지 계층 정리 — 기동 역순 (MoQ stop() 정리 패턴). */
    private fun stopDetection() {
        if (!started) return
        started = false
        serviceScope?.cancel()
        serviceScope = null
        // 역순: Adapter → Prober → Collector → WarmKeeper
        adapter?.stop(); adapter = null
        prober?.stop(); prober = null
        collector?.stop(); collector = null
        warmKeeper?.stop(); warmKeeper = null
        DetectionState.reset()
        Log.i(TAG, "감지 계층 정리 완료 (역순)")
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
    }
}
