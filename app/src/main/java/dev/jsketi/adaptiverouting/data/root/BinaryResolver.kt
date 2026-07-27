package dev.jsketi.adaptiverouting.data.root

import dev.jsketi.adaptiverouting.data.preference.NetworkPreferenceCommands
import dev.jsketi.adaptiverouting.data.preference.PreferenceCapabilities

/** Tether-only policy routing에 필요한 root `ip` surface를 점검한다. */
object BinaryResolver {
    suspend fun resolve(shell: RootShell): PreferenceCapabilities {
        val ip = shell.exec(NetworkPreferenceCommands.commandExists("ip")).ok
        return PreferenceCapabilities(ipRuleInspection = ip)
    }
}
