package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.domain.model.NetworkPath

/** `ip rule`/route 출력의 전환 검증용 순수 파서. */
object NetworkPreferenceParsers {
    data class TetherRule(val priority: Int, val inputIface: String, val lookup: String)

    fun parseTetherRules(output: String): List<TetherRule> {
        val prefix = Regex("""^\s*(\d+):""")
        val iif = Regex("""\biif\s+(\S+)""")
        val lookup = Regex("""\b(?:lookup|table)\s+(\S+)""")
        return output.lineSequence().mapNotNull { line ->
            val priority = prefix.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val input = iif.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
            val table = lookup.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
            if (runCatching { NetworkPreferenceCommands.requireIface(input) }.isFailure ||
                runCatching { NetworkPreferenceCommands.requireTable(table) }.isFailure
            ) return@mapNotNull null
            TetherRule(priority, input, table)
        }.toList()
    }

    fun tetherLookup(output: String, tetherIface: String): String? =
        parseTetherRules(output).firstOrNull {
            it.priority == NetworkPreferenceCommands.NETD_TETHER_RULE_PRIORITY && it.inputIface == tetherIface
        }?.lookup

    /** 이름 테이블(`wlan0`)과 숫자 테이블 양쪽을 지원하기 위한 route table 확인. */
    fun routeTableUsesIface(output: String, targetIface: String): Boolean {
        val dev = Regex("""(?:^|\s)dev\s+([A-Za-z0-9_.-]+)(?:\s|$)""")
        return output.lineSequence().any { line -> dev.find(line)?.groupValues?.get(1) == targetIface }
    }

    /** 테더가 별도 cellular DUN iface를 쓸 수 있으므로 정확한 이름과 transport 계열을 함께 판정한다. */
    fun interfaceMatchesPath(iface: String, target: NetworkPath, targetIface: String): Boolean {
        if (iface == targetIface) return true
        val lower = iface.lowercase()
        return when (target) {
            NetworkPath.WIFI -> lower.startsWith("wlan") || lower.startsWith("wifi")
            NetworkPath.CELLULAR -> CELLULAR_PREFIXES.any(lower::startsWith)
        }
    }

    fun routeTableUsesPath(output: String, target: NetworkPath, targetIface: String): Boolean {
        val dev = Regex("""(?:^|\s)dev\s+([A-Za-z0-9_.-]+)(?:\s|$)""")
        return output.lineSequence().any { line ->
            val iface = dev.find(line)?.groupValues?.get(1) ?: return@any false
            interfaceMatchesPath(iface, target, targetIface)
        }
    }

    private val CELLULAR_PREFIXES = listOf("rmnet", "ccmni", "ccemni", "pdp", "wwan", "v4-rmnet")
}
