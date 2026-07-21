package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPreferenceParsersTest {
    @Test
    fun `netd 21000 테더 규칙의 lookup을 찾는다`() {
        val output = """
            0: from all lookup local
            21000: from all iif ncm0 lookup rmnet1
            23000: from all fwmark 0x0/0xffff lookup wlan0
        """.trimIndent()
        assertEquals("rmnet1", NetworkPreferenceParsers.tetherLookup(output, "ncm0"))
        assertNull(NetworkPreferenceParsers.tetherLookup(output, "usb0"))
    }

    @Test
    fun `다른 우선순위의 iif 규칙은 netd 검증으로 인정하지 않는다`() {
        val output = "1000: from all iif ncm0 lookup 900"
        assertNull(NetworkPreferenceParsers.tetherLookup(output, "ncm0"))
    }

    @Test
    fun `숫자 테이블 route에서 목표 iface를 확인한다`() {
        assertTrue(NetworkPreferenceParsers.routeTableUsesIface("default dev rmnet1 scope link", "rmnet1"))
        assertFalse(NetworkPreferenceParsers.routeTableUsesIface("default via 1.2.3.4 dev wlan0", "rmnet1"))
    }

    @Test
    fun `테더 전용 cellular DUN iface도 같은 경로로 인정한다`() {
        assertTrue(
            NetworkPreferenceParsers.interfaceMatchesPath(
                "rmnet_data2", NetworkPath.CELLULAR, "rmnet_data0",
            ),
        )
        assertFalse(
            NetworkPreferenceParsers.interfaceMatchesPath(
                "wlan0", NetworkPath.CELLULAR, "rmnet_data0",
            ),
        )
    }
}
