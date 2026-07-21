package dev.jsketi.adaptiverouting.data.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.RadioSample
import dev.jsketi.adaptiverouting.domain.model.SignalKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 라디오 신호 수집기 (산출물 A §4.1 — MoQ NetworkManagerImpl 의 RSSI 폴·셀 메트릭 이식(수집 부분)).
 *
 * MoQ에서는 NetworkManagerImpl 이 핸들 + 신호 + health 를 한 클래스로 다뤘으나, 본 앱은
 * WarmKeeper(핸들)와 SignalCollector(신호)로 관심사를 분리한다(산출물 A §3 재사용 매핑).
 * health 디바운스 판정은 :estimator 백스톱으로 옮겼으므로 여기서는 **원시 샘플 방출**만 한다.
 *
 * - WiFi RSSI: WifiManager.connectionInfo 를 0.5 s 폴(-127/양수 무효 처리 — MoQ 방식 그대로).
 *   LinkSpeed·주파수 병행 로깅. 셀 바인딩과 무관하게 실제 신호를 읽는다.
 * - 셀룰러: TelephonyCallback.SignalStrengthsListener(push) 우선 + 3 s 폴 백업.
 *   LTE RSRP/RSRQ/RSSNR, NR ssRsrp/ssRsrq/ssSinr. 권한(READ_PHONE_STATE/FINE_LOCATION) 없으면
 *   조용히 "n/a" degrade — 절대 crash 금지(MoQ cellularSignalSummary 방식).
 *
 * 출력: SharedFlow<RadioSample> (domain/model 기존 타입). ts 는 방출 시각(elapsedRealtime 아님 —
 * :estimator 는 벽시계 ms 를 인자로 받으므로 System.currentTimeMillis 사용, 어댑터에서 그대로 주입).
 *
 * 방출 신호: RSSI(WiFi), RSRP·SINR(셀). SignalKind.SINR 은 셀 SINR(ssSinr/RSSNR)에 매핑.
 */
class SignalCollector(
    context: Context,
    private val wifiNetwork: StateFlow<Network?>,
    private val cellularNetwork: StateFlow<Network?>,
) {
    private val appContext: Context = context.applicationContext

    private val wifiManager: WifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val telephonyManager: TelephonyManager? =
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    // replay=0, extraBufferCapacity 로 느린 소비자에도 emit 이 막히지 않게 한다(tryEmit).
    private val _samples = MutableSharedFlow<RadioSample>(
        replay = 0,
        extraBufferCapacity = 64,
    )
    /** 라디오 원시 샘플 스트림 (산출물 A §3). */
    val samples: SharedFlow<RadioSample> = _samples.asSharedFlow()

    // UI 즉시 표시용 최신값(원시). 폴 스트림과 별개로 최신 스냅샷 보관.
    private val _latestWifiRssi = MutableStateFlow<Int?>(null)
    val latestWifiRssi: StateFlow<Int?> = _latestWifiRssi.asStateFlow()
    private val _latestCellSummary = MutableStateFlow<CellSignal?>(null)
    val latestCellSummary: StateFlow<CellSignal?> = _latestCellSummary.asStateFlow()

    private var pollScope: CoroutineScope? = null
    // API 30에서 TelephonyCallback 타입을 필드 시그니처로 해석하지 않도록 Any로 보관한다.
    private var telephonyCallback: Any? = null

    fun start() {
        check(pollScope == null) { "SignalCollector already started; call stop() first" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        pollScope = scope
        // TelephonyCallback push 등록(권한 있을 때만) — SignalStrengthsListener
        registerTelephonyCallback()
        scope.launch { pollLoop() }
        Log.i(TAG, "started — WiFi RSSI 0.5s 폴 + 셀 3s 폴 백업(+push)")
    }

    fun stop() {
        pollScope?.cancel()
        pollScope = null
        unregisterTelephonyCallback()
        _latestWifiRssi.value = null
        _latestCellSummary.value = null
        Log.i(TAG, "stopped")
    }

    // ── WiFi RSSI + 셀 폴 루프 (MoQ wifiRssiPollLoop 이식) ──

    @Suppress("DEPRECATION")
    private suspend fun pollLoop() {
        var tick = 0
        while (currentCoroutineContext().isActive) {
            // WiFi RSSI 폴 — 핸들 살아있는 동안만
            if (wifiNetwork.value != null) {
                val info = runCatching { wifiManager.connectionInfo }.getOrNull()
                val rssi = info?.rssi
                // -127 = 미연결 sentinel; rssi >= 0 도 무효 (MoQ 방식 그대로)
                val dbm = if (rssi != null && rssi < 0 && rssi > -127) rssi else null
                if (info != null && dbm != null) {
                    _latestWifiRssi.value = dbm
                    emit(NetworkPath.WIFI, SignalKind.RSSI, dbm.toDouble())
                    Log.d(TAG, "wifi rssi=$dbm ${wifiLinkSummary(info)}")
                }
            } else {
                _latestWifiRssi.value = null
            }

            // 셀룰러 3 s 폴 백업 — push 콜백이 드물어도 추세 확보
            if (tick % CELL_POLL_EVERY_N_TICKS == 0) {
                if (cellularNetwork.value != null) {
                    pollCellular()
                } else {
                    _latestCellSummary.value = null
                }
            }
            tick++
            delay(WIFI_RSSI_POLL_MS)
        }
    }

    /** 셀 신호를 best-effort 로 읽어 샘플 방출(폴 백업). 권한/미지원/예외 시 조용히 n/a. */
    private fun pollCellular() {
        val tm = telephonyManager ?: return
        val ss = runCatching { readSignalStrength(tm) }.getOrNull() ?: return
        val parsed = runCatching { parseSignalStrength(ss) }.getOrNull() ?: return
        emitCellSignal(parsed, source = "poll")
    }

    /** WifiInfo 링크속도(Mbps)/주파수(MHz) 요약 (MoQ 이식, 로깅용). */
    @Suppress("DEPRECATION")
    private fun wifiLinkSummary(info: WifiInfo): String {
        fun mbps(v: Int): String = v.takeIf { it >= 0 }?.toString() ?: "n/a"
        val linkMbps = mbps(info.linkSpeed)
        val freqMhz = info.frequency.takeIf { it > 0 }?.toString() ?: "n/a"
        val (tx, rx) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mbps(info.txLinkSpeedMbps) to mbps(info.rxLinkSpeedMbps)
        } else {
            "n/a" to "n/a"
        }
        return "linkMbps=$linkMbps txMbps=$tx rxMbps=$rx freqMhz=$freqMhz"
    }

    // ── 셀룰러 push (TelephonyCallback.SignalStrengthsListener) ──

    /**
     * SignalStrengthsListener 등록. READ_PHONE_STATE 없이도 등록 자체는 가능하나(값은 시스템 정책 의존),
     * 권한 없으면 값이 비거나 n/a 로 나올 수 있다 — 어떤 경우에도 crash 금지.
     */
    private fun registerTelephonyCallback() {
        // TelephonyCallback은 API 31부터 제공된다. API 30에서는 3초 폴링만 사용한다.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        registerTelephonyCallbackApi31()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerTelephonyCallbackApi31() {
        val tm = telephonyManager ?: return
        try {
            val cb = SignalStrengthsCallback()
            tm.registerTelephonyCallback(appContext.mainExecutor, cb)
            telephonyCallback = cb
        } catch (t: Throwable) {
            // 등록 실패(권한/미지원/제조사 편차) — 3 s 폴 백업만으로 동작.
            Log.w(TAG, "telephony callback 등록 실패(폴 백업으로 대체): ${t.message}")
        }
    }

    private fun unregisterTelephonyCallback() {
        val callback = telephonyCallback
        telephonyCallback = null
        if (callback == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        unregisterTelephonyCallbackApi31(callback)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterTelephonyCallbackApi31(callback: Any) {
        val tm = telephonyManager ?: return
        val cb = callback as? TelephonyCallback ?: return
        runCatching { tm.unregisterTelephonyCallback(cb) }
    }

    /** push 콜백 — 셀 핸들이 있을 때만 방출(비활성 경로 추세는 폴이 겸함). */
    @RequiresApi(Build.VERSION_CODES.S)
    private inner class SignalStrengthsCallback :
        TelephonyCallback(),
        TelephonyCallback.SignalStrengthsListener {
        override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
            if (cellularNetwork.value == null) return
            val parsed = runCatching { parseSignalStrength(signalStrength) }.getOrNull() ?: return
            emitCellSignal(parsed, source = "push")
        }
    }

    /** READ_PHONE_STATE 가드 후 SignalStrength 조회(폴 경로). 없으면 예외 → 상위 runCatching 이 흡수. */
    @SuppressLint("MissingPermission")
    private fun readSignalStrength(tm: TelephonyManager): SignalStrength? {
        // FINE_LOCATION/READ_PHONE_STATE 미부여 시 signalStrength 가 null·제한값일 수 있음 — n/a 처리.
        return tm.signalStrength
    }

    /**
     * SignalStrength → (RSRP, SINR) best-effort 파싱 (MoQ cellularSignalSummary 방식).
     * LTE 우선, NR 있으면 NR 값으로 덮어씀(더 최신 무선). 없으면 null.
     */
    private fun parseSignalStrength(ss: SignalStrength): CellSignal? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        var rsrp: Int? = null
        var sinr: Int? = null
        var rsrq: Int? = null
        var kind = "?"
        for (css in ss.cellSignalStrengths) {
            when (css) {
                is CellSignalStrengthLte -> {
                    rsrp = css.rsrp.validOrNull()
                    rsrq = css.rsrq.validOrNull()
                    sinr = css.rssnr.validOrNull()   // LTE 는 RSSNR 을 SINR 채널로 매핑
                    kind = "LTE"
                }
                is CellSignalStrengthNr -> {
                    rsrp = css.ssRsrp.validOrNull()
                    rsrq = css.ssRsrq.validOrNull()
                    sinr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        css.ssSinr.validOrNull()
                    } else {
                        sinr
                    }
                    kind = "NR"
                }
            }
        }
        if (rsrp == null && sinr == null) return null
        return CellSignal(kind = kind, rsrpDbm = rsrp, sinrDb = sinr, rsrqDb = rsrq)
    }

    /** 파싱된 셀 신호를 최신 스냅샷 + 샘플 스트림으로 방출. */
    private fun emitCellSignal(sig: CellSignal, source: String) {
        _latestCellSummary.value = sig
        sig.rsrpDbm?.let { emit(NetworkPath.CELLULAR, SignalKind.RSRP, it.toDouble()) }
        sig.sinrDb?.let { emit(NetworkPath.CELLULAR, SignalKind.SINR, it.toDouble()) }
        Log.d(TAG, "cell($source) $sig")
    }

    private fun emit(path: NetworkPath, kind: SignalKind, value: Double) {
        val sample = RadioSample(
            ts = System.currentTimeMillis(),
            path = path,
            kind = kind,
            value = value,
        )
        _samples.tryEmit(sample)
    }

    /** 권한 없거나 미부여 여부(UI 표시용). true = 셀 메트릭이 n/a degrade 될 수 있음. */
    fun cellPermissionsGranted(): Boolean {
        val phone = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
        val loc = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return phone && loc
    }

    companion object {
        private const val TAG = "SignalCollector"
        private const val WIFI_RSSI_POLL_MS = 500L        // 산출물 A §4.1: 0.5 s
        private const val CELL_POLL_EVERY_N_TICKS = 6     // 500ms * 6 ≈ 3 s (§4.1 폴 백업)

        // CellSignalStrength 는 값 없음을 Integer.MAX_VALUE 로 표기 — 무효 처리.
        private fun Int.validOrNull(): Int? =
            if (this == Int.MAX_VALUE || this == Int.MIN_VALUE) null else this
    }
}

/**
 * 셀 신호 요약(UI 표시·최신 스냅샷). 값 없으면 null → UI 는 "n/a".
 * @param kind LTE/NR/?. @param rsrpDbm RSRP(dBm). @param sinrDb SINR(dB). @param rsrqDb RSRQ(dB).
 */
data class CellSignal(
    val kind: String,
    val rsrpDbm: Int?,
    val sinrDb: Int?,
    val rsrqDb: Int?,
)
