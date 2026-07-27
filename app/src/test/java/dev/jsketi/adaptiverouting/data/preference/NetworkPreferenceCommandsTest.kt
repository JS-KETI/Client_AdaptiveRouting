package dev.jsketi.adaptiverouting.data.preference

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPreferenceCommandsTest {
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
