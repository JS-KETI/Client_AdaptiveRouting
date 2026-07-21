package dev.jsketi.adaptiverouting.data.preference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPreferenceCommandsTest {
    @Test
    fun `셀 전환과 기본 복귀 명령이 고정된다`() {
        assertEquals("cmd wifi set-connected-score 0", NetworkPreferenceCommands.forceCellular())
        assertEquals("cmd wifi reset-connected-score", NetworkPreferenceCommands.restoreDefault())
    }

    @Test
    fun `failsafe는 토큰이 유지될 때만 점수를 원복한다`() {
        val command = NetworkPreferenceCommands.armFailsafe(
            "/data/user/0/dev.jsketi.adaptiverouting/files/lease",
            "0123456789abcdef0123456789abcdef",
            60_000L,
        )
        assertTrue(command.contains("sleep 60"))
        assertTrue(command.contains("cmd wifi reset-connected-score"))
        assertTrue(command.endsWith("2>&1 &"))
    }

    @Test
    fun `셸 인자 주입을 거부한다`() {
        assertThrows(IllegalArgumentException::class.java) {
            NetworkPreferenceCommands.routeTableShow("wlan0;reboot")
        }
        assertThrows(IllegalArgumentException::class.java) {
            NetworkPreferenceCommands.legacyCleanup("ncm0 && id")
        }
    }

    @Test
    fun `구형 S1 청소에는 라우팅과 NAT 체인이 포함된다`() {
        val commands = NetworkPreferenceCommands.legacyCleanup("ncm0")
        assertTrue("ip rule del pref 1000" in commands)
        assertTrue("ip rule del pref 1010" in commands)
        assertTrue(commands.any { it.contains("ADAPT_NAT") })
        assertTrue(commands.any { it.contains("PREROUTING -i ncm0") })
    }
}
