package dev.jsketi.adaptiverouting.data.bonding.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §22: BondDeliveryReportPayload가 immutable value 타입임을 고정한다 — bitmap
 * 방어 복사, contentEquals 기반 값 동등성, decode→encode round-trip의 객체 동등성.
 */
class BondDeliveryReportPayloadTest {

    private fun payload(bitmap: ByteArray): BondDeliveryReportPayload = BondDeliveryReportPayload(
        direction = BondReportDirection.UPLINK_DELIVERY,
        observedLeg = BondReportLeg.WIFI,
        statusFlags = 0,
        healthEpoch = 5uL,
        observedGeneration = 2uL,
        observedProbeId = 9uL,
        largestDeliveredDataId = 1_000uL,
        deliveryBitmap = bitmap,
        receiverTimestampUs = 2_000uL,
    )

    @Test
    fun `value equality uses bitmap content not reference`() {
        val a = payload(ByteArray(16).also { it[0] = 0x0F })
        val b = payload(ByteArray(16).also { it[0] = 0x0F })
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())

        val c = payload(ByteArray(16).also { it[0] = 0x10 })
        assertNotEquals(a, c)
    }

    @Test
    fun `constructor defensively copies the bitmap`() {
        val source = ByteArray(16).also { it[0] = 0x01 }
        val p = payload(source)
        // 원본을 변경해도 payload는 불변이어야 한다.
        source[0] = 0x7F
        assertEquals(0x01.toByte(), p.deliveryBitmap[0])
    }

    @Test
    fun `accessor returns a copy so callers cannot mutate internal state`() {
        val p = payload(ByteArray(16).also { it[0] = 0x01 })
        val view = p.deliveryBitmap
        view[0] = 0x55
        // getter가 복사본을 돌려주므로 내부 상태는 그대로.
        assertEquals(0x01.toByte(), p.deliveryBitmap[0])
    }

    @Test
    fun `encode does not mutate the payload and round trips to an equal object`() {
        val original = payload(ByteArray(16).also { it[0] = 0x03 })
        val wire = BondDeliveryReportCodec.encode(original)
        // encode 후에도 원본 불변.
        assertEquals(0x03.toByte(), original.deliveryBitmap[0])
        val decoded = BondDeliveryReportCodec.decode(wire)
        // decode→encode round-trip의 객체 값 동등성.
        assertEquals(original, decoded)
        assertArrayEquals(BondDeliveryReportCodec.encode(decoded), wire)
    }

    @Test
    fun `copy preserves value semantics`() {
        val base = payload(ByteArray(16).also { it[0] = 0x01 })
        val same = base.copy()
        assertEquals(base, same)
        val changed = base.copy(largestDeliveredDataId = 2_000uL)
        assertNotEquals(base, changed)
        // copy가 bitmap을 공유·노출하지 않는다.
        val copyView = same.deliveryBitmap
        copyView[0] = 0x22
        assertTrue(base == same)
        assertFalse(copyView.contentEquals(same.deliveryBitmap))
    }
}
