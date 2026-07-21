package dev.jsketi.adaptiverouting.data.root

import dev.jsketi.adaptiverouting.data.preference.NetworkPreferenceCommands
import dev.jsketi.adaptiverouting.data.preference.PreferenceCapabilities

/**
 * 기본망 선호 실행 surface 점검.
 *
 * `cmd wifi help`에 두 score 명령이 실제 노출되는지 확인해 OEM/OTA 비호환을 시작 시 탐지한다. `ip`는 전환
 * 자체가 아니라 테더 upstream(pref 21000) 검증에만 필요하다.
 */
object BinaryResolver {
    suspend fun resolve(shell: RootShell): PreferenceCapabilities {
        val cmd = shell.exec(NetworkPreferenceCommands.commandExists("cmd")).ok
        val help = if (cmd) shell.exec(NetworkPreferenceCommands.wifiHelp()) else ShellResult("", 1)
        val scoreControl = help.ok &&
            help.stdout.contains("set-connected-score") &&
            help.stdout.contains("reset-connected-score")
        val ip = shell.exec(NetworkPreferenceCommands.commandExists("ip")).ok
        return PreferenceCapabilities(
            wifiScoreControl = scoreControl,
            ipRuleInspection = ip,
        )
    }
}
