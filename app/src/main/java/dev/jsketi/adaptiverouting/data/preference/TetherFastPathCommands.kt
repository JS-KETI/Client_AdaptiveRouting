package dev.jsketi.adaptiverouting.data.preference

/** Pure, guarded command generation for the short-lived tether fast path. */
object TetherFastPathCommands {
    const val ACTIVE_TABLE = 900
    const val CAPTURE_RULE_PRIORITY = 20_900
    const val NAT_CHAIN = "AR_FAST_NAT"
    const val FORWARD_CHAIN = "AR_FAST_FWD"
    const val MSS_CHAIN = "AR_FAST_MSS"
    const val IPV6_CHAIN = "AR_FAST_V6"
    const val CELLULAR_MSS = 1240

    fun dumpsysTethering(): String = "dumpsys tethering"
    fun hardwareOffloadSetting(): String = "settings get global tether_offload_disabled"
    fun ruleShow(): String = "ip rule show"
    fun activeRouteShow(): String = "ip route show table $ACTIVE_TABLE"
    fun activeRouteFlush(): String = "ip route flush table $ACTIVE_TABLE"

    fun routeReplace(upstream: TetherUpstream): String {
        val iface = NetworkPreferenceCommands.requireIface(upstream.iface)
        val gateway = upstream.ipv4Gateway
        return if (gateway == null) {
            "ip route replace default dev $iface table $ACTIVE_TABLE"
        } else {
            "ip route replace default via ${requireIpv4(gateway)} dev $iface onlink table $ACTIVE_TABLE"
        }
    }

    fun captureRuleAdd(tetherIface: String): String {
        val tether = NetworkPreferenceCommands.requireIface(tetherIface)
        return "ip rule add pref $CAPTURE_RULE_PRIORITY iif $tether lookup $ACTIVE_TABLE"
    }

    fun captureRuleDelete(tetherIface: String): String {
        val tether = NetworkPreferenceCommands.requireIface(tetherIface)
        return "ip rule del pref $CAPTURE_RULE_PRIORITY iif $tether lookup $ACTIVE_TABLE"
    }

    fun natCreate(): String = "iptables -w 2 -t nat -N $NAT_CHAIN"
    fun natFlush(): String = "iptables -w 2 -t nat -F $NAT_CHAIN"
    fun natDelete(): String = "iptables -w 2 -t nat -X $NAT_CHAIN"
    fun natLink(): String = "iptables -w 2 -t nat -I POSTROUTING 1 -j $NAT_CHAIN"
    fun natUnlink(): String = "iptables -w 2 -t nat -D POSTROUTING -j $NAT_CHAIN"
    fun natMasquerade(upstreamIface: String): String =
        "iptables -w 2 -t nat -A $NAT_CHAIN -o ${NetworkPreferenceCommands.requireIface(upstreamIface)} -j MASQUERADE"

    fun forwardCreate(): String = "iptables -w 2 -N $FORWARD_CHAIN"
    fun forwardFlush(): String = "iptables -w 2 -F $FORWARD_CHAIN"
    fun forwardDelete(): String = "iptables -w 2 -X $FORWARD_CHAIN"
    fun forwardLink(): String = "iptables -w 2 -I FORWARD 1 -j $FORWARD_CHAIN"
    fun forwardUnlink(): String = "iptables -w 2 -D FORWARD -j $FORWARD_CHAIN"
    fun forwardOut(tetherIface: String, upstreamIface: String): String {
        val tether = NetworkPreferenceCommands.requireIface(tetherIface)
        val upstream = NetworkPreferenceCommands.requireIface(upstreamIface)
        return "iptables -w 2 -A $FORWARD_CHAIN -i $tether -o $upstream " +
            "-m conntrack --ctstate NEW,ESTABLISHED,RELATED -j ACCEPT"
    }
    fun forwardBack(tetherIface: String, upstreamIface: String): String {
        val tether = NetworkPreferenceCommands.requireIface(tetherIface)
        val upstream = NetworkPreferenceCommands.requireIface(upstreamIface)
        return "iptables -w 2 -A $FORWARD_CHAIN -i $upstream -o $tether " +
            "-m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT"
    }

    fun mssCreate(): String = "iptables -w 2 -t mangle -N $MSS_CHAIN"
    fun mssFlush(): String = "iptables -w 2 -t mangle -F $MSS_CHAIN"
    fun mssDelete(): String = "iptables -w 2 -t mangle -X $MSS_CHAIN"
    fun mssLink(): String = "iptables -w 2 -t mangle -I FORWARD 1 -j $MSS_CHAIN"
    fun mssUnlink(): String = "iptables -w 2 -t mangle -D FORWARD -j $MSS_CHAIN"
    fun mssClamp(cellularIface: String): String =
        "iptables -w 2 -t mangle -A $MSS_CHAIN -o " +
            "${NetworkPreferenceCommands.requireIface(cellularIface)} -p tcp " +
            "--tcp-flags SYN,RST SYN -j TCPMSS --set-mss $CELLULAR_MSS"

    fun ipv6Create(): String = "ip6tables -w 2 -N $IPV6_CHAIN"
    fun ipv6Flush(): String = "ip6tables -w 2 -F $IPV6_CHAIN"
    fun ipv6Delete(): String = "ip6tables -w 2 -X $IPV6_CHAIN"
    fun ipv6Link(): String = "ip6tables -w 2 -I FORWARD 1 -j $IPV6_CHAIN"
    fun ipv6Unlink(): String = "ip6tables -w 2 -D FORWARD -j $IPV6_CHAIN"
    fun ipv6Reject(tetherIface: String): String =
        "ip6tables -w 2 -A $IPV6_CHAIN -i ${NetworkPreferenceCommands.requireIface(tetherIface)} -j REJECT"

    fun armFailsafe(
        leasePath: String,
        token: String,
        leaseMs: Long,
        tetherIface: String,
    ): String {
        val path = requirePath(leasePath)
        require(token.matches(Regex("[a-f0-9]{32}"))) { "invalid fast-path lease token" }
        require(leaseMs in 5_000L..120_000L) { "fast-path lease out of range: $leaseMs" }
        val seconds = (leaseMs + 999L) / 1_000L
        val ruleDelete = captureRuleDelete(tetherIface)
        return "nohup sh -c 'sleep $seconds; " +
            "if [ \"\$(cat $path 2>/dev/null)\" = \"$token\" ]; then " +
            "$ruleDelete; ${natUnlink()}; ${forwardUnlink()}; ${mssUnlink()}; ${ipv6Unlink()}; fi' " +
            ">/dev/null 2>&1 &"
    }

    private fun requireIpv4(value: String): String {
        val parts = value.split('.')
        require(parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 &&
                part.all(Char::isDigit) && part.toInt() in 0..255
        }) { "invalid IPv4 gateway" }
        return value
    }

    private fun requirePath(value: String): String {
        require(value.matches(Regex("/[A-Za-z0-9_./-]{1,240}")) && ".." !in value) {
            "invalid fast-path lease path"
        }
        return value
    }
}
