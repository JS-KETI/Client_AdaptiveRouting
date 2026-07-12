package dev.jsketi.adaptiverouting.data.tether

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.NetworkInterface

/**
 * 테더(PC) 인터페이스 감시기 (산출물 A §8, Phase 4).
 *
 * 주기적으로 시스템 iface 를 열거해 UP 인 테더(eth·usb·rndis·ncm 접두사) 를 찾고 [tetherIface] 로 노출한다.
 * [RootRouteSwitcher] 가 이 값을 받아 NAT/pref1000 스캐폴딩을 설치/제거한다(§7.3). PC IP 는 VERIFY(b)용으로
 * best-effort 취득([pcIpResolver] 주입 — 보통 root 셸의 `ip neigh` 백엔드). 판정 로직은 [TetherDetect](순수).
 *
 * iface 열거는 기본 [NetworkInterface](root 불요·셸 경합 없음). 테스트는 [enumerate] 를 주입해 결정론화한다.
 *
 * @param pollMs        폴 주기(기본 2s — 테더는 이벤트가 드물고 PC 착탈은 느림).
 * @param enumerate     iface 열거자(기본 시스템 NetworkInterface). 테스트 주입용.
 * @param pcIpResolver  테더 iface → PC IP 취득(best-effort, null 가능). null 이면 pcIp 항상 null(VERIFY(b) 생략).
 */
class TetherController(
    private val pollMs: Long = 2_000L,
    private val enumerate: () -> List<TetherDetect.Iface> = ::enumerateSystemIfaces,
    private val pcIpResolver: (suspend (String) -> String?)? = null,
) {
    private val _tetherIface = MutableStateFlow<String?>(null)
    /** 현재 테더(PC) iface(null=PC 미연결). RootRouteSwitcher.tetherIfaceFor 로 공급. */
    val tetherIface: StateFlow<String?> = _tetherIface.asStateFlow()

    private val _pcIp = MutableStateFlow<String?>(null)
    /** best-effort PC 테더 IP(VERIFY(b)용, null=미상). */
    val pcIp: StateFlow<String?> = _pcIp.asStateFlow()

    private var scope: CoroutineScope? = null

    fun start() {
        check(scope == null) { "TetherController already started; call stop() first" }
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch { pollLoop() }
        Log.i(TAG, "started — 테더 iface 감시(${pollMs}ms 주기)")
    }

    fun stop() {
        scope?.cancel()
        scope = null
        _tetherIface.value = null
        _pcIp.value = null
        Log.i(TAG, "stopped")
    }

    private suspend fun pollLoop() {
        while (currentCoroutineContext().isActive) {
            val ifaces = runCatching { enumerate() }.getOrDefault(emptyList())
            val tether = TetherDetect.pickTether(ifaces)
            if (tether != _tetherIface.value) {
                _tetherIface.value = tether
                Log.i(TAG, "테더 iface 변화 → ${tether ?: "없음"}")
                if (tether == null) _pcIp.value = null
            }
            // PC IP best-effort — 테더 있을 때만, 리졸버가 주입됐을 때만.
            if (tether != null) {
                val resolver = pcIpResolver
                if (resolver != null) {
                    val ip = runCatching { resolver(tether) }.getOrNull()
                    if (ip != _pcIp.value) _pcIp.value = ip
                }
            }
            delay(pollMs)
        }
    }

    companion object {
        private const val TAG = "TetherController"

        /** 시스템 iface 열거(기본). 예외 시 빈 목록(감지 실패 = 테더 없음으로 degrade). */
        private fun enumerateSystemIfaces(): List<TetherDetect.Iface> =
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map {
                    TetherDetect.Iface(name = it.name, up = runCatching { it.isUp }.getOrDefault(false))
                }
            }.getOrDefault(emptyList())
    }
}
