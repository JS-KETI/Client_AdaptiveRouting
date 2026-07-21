package dev.jsketi.adaptiverouting.data.preference

/** root 셸 명령 생성. 외부 문자열은 화이트리스트를 통과한 뒤에만 삽입한다. */
object NetworkPreferenceCommands {
    const val CELLULAR_WIFI_SCORE = 0
    const val NETD_TETHER_RULE_PRIORITY = 21_000

    fun forceCellular(): String = "cmd wifi set-connected-score $CELLULAR_WIFI_SCORE"
    fun restoreDefault(): String = "cmd wifi reset-connected-score"
    fun wifiHelp(): String = "cmd wifi help"
    fun ipRuleShow(): String = "ip rule show"
    fun linkShow(): String = "ip -o link show"
    fun commandExists(binary: String): String {
        require(binary.matches(Regex("[a-z0-9_.-]{1,32}"))) { "허용되지 않은 바이너리: '$binary'" }
        return "command -v $binary"
    }

    fun routeTableShow(table: String): String {
        val safe = requireTable(table)
        return "ip route show table $safe"
    }

    /**
     * 프로세스와 독립된 root 작업. lease 토큰이 만료 시점까지 그대로면 WiFi scorer를 원복한다.
     * 토큰·경로는 앱 내부 생성값만 받고 엄격히 제한한다.
     */
    fun armFailsafe(leaseFile: String, token: String, leaseMs: Long): String {
        val path = requirePath(leaseFile)
        require(token.matches(Regex("[a-f0-9]{32}"))) { "허용되지 않은 lease 토큰" }
        require(leaseMs in 10_000L..600_000L) { "lease 범위 밖: $leaseMs" }
        val seconds = (leaseMs + 999L) / 1_000L
        return "nohup sh -c 'sleep $seconds; [ \"\$(cat $path 2>/dev/null)\" = \"$token\" ] && " +
            "cmd wifi reset-connected-score' >/dev/null 2>&1 &"
    }

    /** 구형 S1 구현의 앱 소유 규칙·체인을 제거한다. 실패는 호출부에서 멱등 청소로 취급한다. */
    fun legacyCleanup(tetherIface: String?): List<String> {
        val commands = mutableListOf(
            "ip rule del pref 1000",
            "ip rule del pref 1010",
            "ip -6 rule del pref 1000",
            "ip route flush table 900",
            "iptables -t nat -D POSTROUTING -j ADAPT_NAT",
            "iptables -t nat -F ADAPT_NAT",
            "iptables -t nat -X ADAPT_NAT",
            "iptables -D FORWARD -j ADAPT_FWD",
            "iptables -F ADAPT_FWD",
            "iptables -X ADAPT_FWD",
            "iptables -t mangle -D FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --set-mss 1240",
            "iptables -t mangle -D FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --set-mss 1360",
            "iptables -t mangle -D FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu",
        )
        if (tetherIface != null) {
            val tether = requireIface(tetherIface)
            commands += "iptables -t nat -D PREROUTING -i $tether -p udp --dport 53 -j DNAT --to-destination 8.8.8.8"
            commands += "iptables -t nat -D PREROUTING -i $tether -p tcp --dport 53 -j DNAT --to-destination 8.8.8.8"
            commands += "ip6tables -D FORWARD -i $tether -j DROP"
        }
        return commands
    }

    fun requireIface(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_.-]{1,32}"))) { "허용되지 않은 iface: '$value'" }
        return value
    }

    fun requireTable(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_.-]{1,32}"))) { "허용되지 않은 table: '$value'" }
        return value
    }

    private fun requirePath(value: String): String {
        require(value.matches(Regex("/[A-Za-z0-9_./-]{1,240}")) && ".." !in value) {
            "허용되지 않은 경로"
        }
        return value
    }
}
