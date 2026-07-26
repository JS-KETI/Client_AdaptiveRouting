package dev.jsketi.adaptiverouting.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * WiFi·셀룰러 핸들 warm 보유기 (산출물 A §3 NetworkWarmKeeper — MoQ NetworkManagerImpl 이식(핸들 부분)).
 *
 * MoQ 원본에서 **핸들 확보·race 보호·onLost stale 가드만** 이식하고,
 * `selectPath`·`bindProcessToNetwork`·`bindDatagramSocket`은 이식하지 않는다(지침 §1, 산출물 A §3 재사용 매핑 —
 * 시스템 전체 전환은 Phase 3 Switcher가 대체). 단 프로브 소켓의 `Network.bindSocket`은 PathProber가 직접 쓴다.
 *
 * 두 개의 `requestNetwork` 로 WiFi·셀룰러 핸들을 동시 warm 상태로 잡고,
 * `registerDefaultNetworkCallback` 로 OS 기본 송신 경로(osDefaultPath)를 추적한다.
 *
 * 라이프사이클: start()/stop() 은 서비스 onCreate/onDestroy 에서 호출(동시 호출 미가정 — MoQ와 동일).
 *
 * 안전성(MoQ 원본 그대로):
 *  - start() 도중 셀룰러/기본 콜백 등록 실패 시 이미 등록된 콜백을 롤백(race 보호).
 *  - stop() 의 unregister 는 IllegalArgumentException 을 swallow(race 보호).
 *  - onLost 는 저장된 Network 와 동일할 때만 null 리셋(replacement-after-loss 보호).
 */
class NetworkWarmKeeper(
    context: Context,
) {
    private val connectivityManager: ConnectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _wifiNetwork = MutableStateFlow<Network?>(null)
    /** WiFi warm 핸들. */
    val wifiNetwork: StateFlow<Network?> = _wifiNetwork.asStateFlow()

    private val _cellularNetwork = MutableStateFlow<Network?>(null)
    /** 셀룰러 warm 핸들. */
    val cellularNetwork: StateFlow<Network?> = _cellularNetwork.asStateFlow()

    private val _osDefaultPath = MutableStateFlow<NetworkPath?>(null)
    /** OS 기본 송신 경로(상태바와 동일). WiFi/셀 외 transport(VPN 등)면 마지막 값 유지. */
    val osDefaultPath: StateFlow<NetworkPath?> = _osDefaultPath.asStateFlow()

    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var observedDefaultNetwork: Network? = null

    fun start() {
        check(wifiCallback == null && cellularCallback == null) {
            "NetworkWarmKeeper already started; call stop() before reusing"
        }

        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cellularRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        // WiFi 콜백 등록 (MoQ 이식 — 핸들 확보)
        val wifi = wifiNetworkCallback()
        connectivityManager.requestNetwork(wifiRequest, wifi)
        wifiCallback = wifi

        // 셀룰러 콜백 등록 — 실패 시 WiFi 콜백 롤백(MoQ race 보호)
        try {
            val cellular = cellularNetworkCallback()
            connectivityManager.requestNetwork(cellularRequest, cellular)
            cellularCallback = cellular
        } catch (t: Throwable) {
            runCatching { connectivityManager.unregisterNetworkCallback(wifi) }
            wifiCallback = null
            throw t
        }

        // 기본망 콜백 — 실패 시 앞선 두 콜백 롤백(MoQ race 보호)
        try {
            val default = defaultNetworkCallback()
            connectivityManager.registerDefaultNetworkCallback(default)
            defaultCallback = default
        } catch (t: Throwable) {
            runCatching { connectivityManager.unregisterNetworkCallback(wifi) }
            cellularCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
            wifiCallback = null
            cellularCallback = null
            throw t
        }
        Log.i(TAG, "started — warm 핸들 요청(WiFi·셀룰러) + 기본망 구독")
    }

    fun stop() {
        // unregister 는 IllegalArgumentException swallow (MoQ race 보호)
        wifiCallback?.let { safeUnregister(it, "wifi") }
        cellularCallback?.let { safeUnregister(it, "cellular") }
        defaultCallback?.let { safeUnregister(it, "default") }
        wifiCallback = null
        cellularCallback = null
        defaultCallback = null
        observedDefaultNetwork = null
        _wifiNetwork.value = null
        _cellularNetwork.value = null
        _osDefaultPath.value = null
        Log.i(TAG, "stopped — 콜백 해제·핸들 정리")
    }

    /**
     * 경로별 LinkProperties (iface명·gateway·DNS) 동적 취득 (산출물 A §3, §7.2 — Switcher 입력 대비).
     * 하드코딩 금지: interfaceName·routes[].gateway·dnsServers 를 기기 무관하게 얻는다.
     * 핸들 없으면 null.
     */
    fun linkPropsFor(path: NetworkPath): LinkProperties? {
        val network = networkFor(path) ?: return null
        return runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()
    }

    /** 경로 → 현재 핸들. */
    fun networkFor(path: NetworkPath): Network? = when (path) {
        NetworkPath.WIFI -> _wifiNetwork.value
        NetworkPath.CELLULAR -> _cellularNetwork.value
    }

    private fun safeUnregister(cb: ConnectivityManager.NetworkCallback, label: String) {
        try {
            connectivityManager.unregisterNetworkCallback(cb)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "$label callback already unregistered: ${e.message}")
        }
    }

    /**
     * WiFi 전용 콜백. 핸들만 추적한다(신호 세기는 SignalCollector 담당 — 관심사 분리, MoQ에서는 한 클래스였음).
     * onLost 의 stale 가드는 MoQ 원본 그대로(replacement-after-loss 보호).
     */
    private fun wifiNetworkCallback(): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "WIFI onAvailable: $network")
                _wifiNetwork.value = network
            }

            override fun onLost(network: Network) {
                val current = _wifiNetwork.value
                if (current == network) {
                    Log.w(TAG, "WIFI onLost (active): $network")
                    _wifiNetwork.value = null
                } else {
                    Log.d(TAG, "WIFI onLost (stale, ignored): current=$current lost=$network")
                }
            }
        }

    /**
     * 셀룰러 전용 콜백. WiFi 와 동일한 race 보호(stale 가드) 적용. 품질 로깅은 SignalCollector 담당.
     */
    private fun cellularNetworkCallback(): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "CELLULAR onAvailable: $network")
                _cellularNetwork.value = network
            }

            override fun onLost(network: Network) {
                val current = _cellularNetwork.value
                if (current == network) {
                    Log.w(TAG, "CELLULAR onLost (active): $network")
                    _cellularNetwork.value = null
                } else {
                    Log.d(TAG, "CELLULAR onLost (stale, ignored): current=$current lost=$network")
                }
            }
        }

    /**
     * OS 기본 네트워크의 transport 를 osDefaultPath 로 반영 (MoQ activePath 이식).
     * 사용자가 WiFi 를 끄면 기본망이 셀룰러로 바뀌고 이 콜백이 갱신한다.
     * WiFi/셀 외(VPN·Ethernet)면 마지막 값 유지.
     */
    private fun defaultNetworkCallback(): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                val path = when {
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                        NetworkPath.WIFI
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                        NetworkPath.CELLULAR
                    else -> null
                }
                if (path == null) {
                    if (observedDefaultNetwork == network) {
                        observedDefaultNetwork = null
                        _osDefaultPath.value = null
                    }
                    return
                }
                observedDefaultNetwork = network
                if (_osDefaultPath.value != path) {
                    _osDefaultPath.value = path
                    Log.i(TAG, "osDefaultPath → $path network=$network")
                }
            }

            override fun onLost(network: Network) {
                if (observedDefaultNetwork == network) {
                    observedDefaultNetwork = null
                    _osDefaultPath.value = null
                    Log.i(TAG, "default onLost (current): $network")
                } else {
                    Log.d(TAG, "default onLost (stale, ignored): current=$observedDefaultNetwork lost=$network")
                }
            }
        }

    companion object {
        private const val TAG = "NetworkWarmKeeper"
    }
}
