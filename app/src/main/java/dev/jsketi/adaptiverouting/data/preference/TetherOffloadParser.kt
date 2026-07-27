package dev.jsketi.adaptiverouting.data.preference

object TetherOffloadParser {
    enum class BpfState { ENABLED, DISABLED, UNKNOWN }

    fun bpfState(dump: String): BpfState {
        val match = Regex("""\b(?:mIsBpfEnabled|enableBpfOffload)\s*:\s*(true|false)\b""")
            .find(dump)
            ?.groupValues
            ?.get(1)
        return when (match) {
            "true" -> BpfState.ENABLED
            "false" -> BpfState.DISABLED
            else -> BpfState.UNKNOWN
        }
    }

    fun hardwareOffloadDisabled(output: String): Boolean =
        output.lineSequence().firstOrNull()?.trim() == "1"
}
