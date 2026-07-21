package dev.jsketi.adaptiverouting.data.tether

import dev.jsketi.adaptiverouting.data.preference.NetworkPreferenceCommands

/**
 * 테더(PC) 인터페이스·PC IP 판정 — **순수 함수** (산출물 A §8·§7.4-5b, Phase 4).
 *
 * 안드로이드 의존성 0 — [TetherDetectTest] 가 결정론적으로 검증한다. 시스템 iface 열거·`ip neigh` 실행은
 * [TetherController] 가 담당하고, 여기서는 "어느 iface 가 테더인가"·"이웃 출력에서 PC IP 는 무엇인가"의
 * 순수 판정만 한다.
 *
 * ## 테더 iface 식별
 * USB-이더넷/RNDIS 테더는 eth·usb·rndis·ncm 접두사로 나타난다(§8). wlan·rmnet·ccmni·lo·dummy 등 업스트림·
 * 루프백은 제외한다. admin UP이면서 carrier LOWER_UP인 테더 iface 중 이름 오름차순 첫 번째를 택한다(결정론).
 */
object TetherDetect {

    /** 테더 iface 이름 접두사(§8 — USB 이더넷/RNDIS/NCM). 업스트림(wlan/rmnet)·lo 는 제외. */
    private val TETHER_PREFIXES = listOf("eth", "usb", "rndis", "ncm")

    /** iface 열거 항목(순수 — NetworkInterface 등에서 채워 주입). */
    data class Iface(
        val name: String,
        val up: Boolean,
        /** 실제 link carrier. Java fallback처럼 알 수 없는 호출자는 기존 [up] 값을 기본 사용한다. */
        val carrier: Boolean = up,
    )

    /** 이름이 테더 후보인가(접두사 매칭). */
    fun isTetherName(name: String): Boolean = TETHER_PREFIXES.any { name.startsWith(it) }

    /**
     * UP + carrier 인 테더 iface 중 이름 오름차순 첫 번째를 택한다(§8). 없으면 null.
     * 이름은 [NetworkPreferenceCommands.requireIface] 를 통과하는 것만(이후 검증 명령에 삽입되므로).
     */
    fun pickTether(ifaces: List<Iface>): String? =
        ifaces.asSequence()
            .filter {
                it.up && it.carrier && isTetherName(it.name) &&
                    runCatching { NetworkPreferenceCommands.requireIface(it.name) }.isSuccess
            }
            .map { it.name }
            .minOrNull()

    /**
     * `ip -o link show` 출력을 [Iface] 목록으로 파싱(§8 — root 셸 기반 테더 감지).
     *
     * Android 11+ 는 `NetworkInterface`(자바 API)로 앱이 소유하지 않은 테더 IF 를 못 본다 —
     * 실기기(Pixel 8a·Android 16)에서 USB-C 테더 `ncm0` 가 감지 안 돼 스캐폴딩이 설치되지 않은 버그의
     * 원인. root 셸의 `ip -o link show` 는 모든 IF 를 보여주므로 이 파서로 대체한다.
     *
     * 형식(예): `23: ncm0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 ... state UP ...`.
     * `<플래그>`의 `UP`은 admin 상태, `LOWER_UP`은 실제 carrier로 분리한다. 이름은 `<idx>: <name>:`에서
     * 취하고 `@vlan` 접미는 제거한다. admin-UP만인 gadget IF는 PC 연결로 오인하지 않는다.
     */
    fun parseIpLink(output: String): List<Iface> {
        val re = Regex("""^\d+:\s+([^:@\s]+)(?:@\S+)?:\s+<([^>]*)>""")
        return output.lineSequence()
            .map { it.trim() }
            .mapNotNull { line ->
                val m = re.find(line) ?: return@mapNotNull null
                val name = m.groupValues[1]
                val flags = m.groupValues[2].split(',').map { it.trim() }.toSet()
                Iface(
                    name = name,
                    up = "UP" in flags,
                    carrier = "LOWER_UP" in flags,
                )
            }
            .toList()
    }

    /**
     * `ip neigh show dev <t>` 출력에서 첫 IPv4 이웃(PC IP) 추출(§7.4-5b, best-effort).
     * 예: `192.168.42.129 lladdr 00:11:.. REACHABLE`.
     * FAILED/INCOMPLETE 상태 줄은 IP 는 있으나 도달불가 — 우선순위 낮추되, 여기서는 첫 유효 IPv4 를
     * best-effort 로 반환한다(호출부가 VERIFY(b) 실패 시 롤백하므로 과오탐은 안전측). 없으면 null.
     */
    fun parseNeighIpv4(output: String): String? =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains("FAILED") && !it.contains("INCOMPLETE") }
            .mapNotNull { line ->
                line.split(Regex("\\s+")).firstOrNull()?.takeIf(::isIpv4)
            }
            .firstOrNull()

    private fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }
}
