package dev.jsketi.adaptiverouting.data.bonding.protocol

/**
 * Bounded packet/fragment deduplication bitmap.
 *
 * One instance belongs to exactly one `(session_epoch, direction)` pair. Call
 * [reset] when that key changes; reconnecting the same logical session must not
 * reset it. Public operations are synchronized, so scheduler and receive loops
 * may safely share an instance.
 */
class SlidingDedupWindow(
    val windowSize: Int = DEFAULT_WINDOW_SIZE,
) {
    enum class Observation {
        NEW,
        DUPLICATE,
        TOO_OLD,
    }

    private val fragmentMasks: IntArray
    private var initialized = false
    private var highestPacketId = 0uL

    init {
        require(windowSize in MIN_WINDOW_SIZE..MAX_WINDOW_SIZE) {
            "windowSize must be in $MIN_WINDOW_SIZE..$MAX_WINDOW_SIZE"
        }
        fragmentMasks = IntArray(windowSize)
    }

    @Synchronized
    fun observe(packetId: ULong, fragIndex: Int): Observation {
        require(fragIndex in 0 until BondDatagramCodec.MAX_FRAGMENT_COUNT) {
            "fragIndex must be in 0 until ${BondDatagramCodec.MAX_FRAGMENT_COUNT}"
        }

        if (!initialized) {
            initialized = true
            highestPacketId = packetId
            return mark(packetId, fragIndex)
        }

        if (packetId > highestPacketId) {
            advanceTo(packetId)
        } else {
            val distance = highestPacketId - packetId
            if (distance >= windowSize.toULong()) return Observation.TOO_OLD
        }
        return mark(packetId, fragIndex)
    }

    @Synchronized
    fun reset() {
        fragmentMasks.fill(0)
        initialized = false
        highestPacketId = 0uL
    }

    private fun advanceTo(packetId: ULong) {
        val delta = packetId - highestPacketId
        if (delta >= windowSize.toULong()) {
            fragmentMasks.fill(0)
        } else {
            var step = 1uL
            while (step <= delta) {
                fragmentMasks[slot(highestPacketId + step)] = 0
                step++
            }
        }
        highestPacketId = packetId
    }

    private fun mark(packetId: ULong, fragIndex: Int): Observation {
        val slot = slot(packetId)
        val bit = 1 shl fragIndex
        if (fragmentMasks[slot] and bit != 0) return Observation.DUPLICATE
        fragmentMasks[slot] = fragmentMasks[slot] or bit
        return Observation.NEW
    }

    private fun slot(packetId: ULong): Int = (packetId % windowSize.toULong()).toInt()

    companion object {
        const val DEFAULT_WINDOW_SIZE: Int = 8_192
        const val MIN_WINDOW_SIZE: Int = 4_096
        const val MAX_WINDOW_SIZE: Int = 16_384
    }
}
