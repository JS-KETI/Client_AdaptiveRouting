package dev.jsketi.adaptiverouting.data.root

import android.net.LinkProperties

/**
 * Switcher 가 필요로 하는 경로 링크 정보의 **순수 데이터 뷰** (산출물 A §7.2·§7.4).
 *
 * `android.net.LinkProperties` 는 안드로이드 타입이라 순수 테스트가 어렵다. Switcher 는 iface명과
 * default 경로 게이트웨이만 필요하므로, 그 둘만 담은 [LinkInfo] 로 좁혀 Switcher 를 안드로이드 무관하게
 * 유닛 테스트한다(페이크 공급자 주입). LinkProperties → LinkInfo 변환은 [from] 이 담당(서비스 배선에서만 사용).
 *
 * @param iface   interfaceName(예: wlan0·rmnet_data0·ccmni0 — 기기 편차, §7.2 하드코딩 금지).
 * @param gateway default 경로의 게이트웨이 IPv4(WiFi). 셀 P2P 는 null(via 없음, §7.4-3).
 */
data class LinkInfo(
    val iface: String,
    val gateway: String?,
) {
    companion object {
        /**
         * LinkProperties → LinkInfo (산출물 A §7.2 — interfaceName·routes[].gateway 동적 취득, 하드코딩 금지).
         *
         * 게이트웨이: default(0.0.0.0/0) RouteInfo 의 gateway 중 **IPv4** 를 취한다(§7.5 v4 전용 운용).
         * default 경로에 게이트웨이가 없으면(P2P 셀) null. interfaceName 이 없으면 전체 null(측정 불가).
         */
        fun from(lp: LinkProperties?): LinkInfo? {
            val iface = lp?.interfaceName ?: return null
            // default RouteInfo 의 IPv4 게이트웨이만(§7.5 — v6 는 초기 미지원). hasGateway 로 P2P 구분.
            val gw = lp.routes
                .firstOrNull { it.isDefaultRoute && it.hasGateway() && it.gateway is java.net.Inet4Address }
                ?.gateway
                ?.hostAddress
            return LinkInfo(iface = iface, gateway = gw)
        }
    }
}
