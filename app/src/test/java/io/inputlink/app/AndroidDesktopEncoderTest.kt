package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class AndroidDesktopEncoderTest {
    private val sps = byteArrayOf(0x67, 0x42, 0, 0x1e, 0, 0, 3, 1)
    private val pps = byteArrayOf(0x68, 11, 12)
    private val idr = byteArrayOf(0x65, 0x12, 0x34)
    private val p = byteArrayOf(0x41, 0x32, 0x54)
    private fun nal(bytes: ByteArray) = byteArrayOf(0, 0, 0, 1) + bytes
    private fun sized(bytes: ByteArray) = byteArrayOf(0, 0, 0, bytes.size.toByte()) + bytes

    @Test fun separateCodecConfigurationAndMultipleSlicesStartWithIndependentIdr() {
        val avc = DesktopAvc()
        assertNull(avc.accept(nal(sps), config = true))
        assertNull(avc.accept(pps, config = true))
        assertNull(avc.accept(nal(p)))
        val slices = byteArrayOf(0, 0, 1) + idr + nal(idr)
        val first = avc.accept(slices)!!
        assertArrayEquals(nal(sps) + nal(pps) + slices, first)
        assertArrayEquals(nal(sps) + nal(pps), desktopVideoConfig(first))
        assertArrayEquals(nal(p), avc.accept(nal(p)))
        assertArrayEquals(first, avc.accept(slices))
    }

    @Test fun acceptsInBandHeadersAndLengthPrefixedFragmentsWithoutSendingConfigOnlyPackets() {
        val avc = DesktopAvc()
        val unit = nal(sps) + nal(pps) + nal(idr)
        assertArrayEquals(unit, avc.accept(unit))
        val other = DesktopAvc()
        val config = sized(sps) + sized(pps)
        assertNull(other.accept(config, config = true))
        val packet = sized(idr)
        assertNull(other.accept(packet.copyOfRange(0, 2), partial = true))
        assertArrayEquals(unit, other.accept(packet.copyOfRange(2, packet.size)))
        assertArrayEquals(nal(p), other.accept(sized(p)))
    }

    @Test fun reconfigurationCannotBorrowOldParameterSetsOrIncompleteFrames() {
        val old = DesktopAvc()
        assertNull(old.accept(nal(sps) + nal(pps), config = true))
        assertNull(old.accept(nal(p), partial = true))
        assertThrows(IllegalStateException::class.java) { DesktopAvc().accept(nal(idr)) }
        assertThrows(IllegalArgumentException::class.java) { DesktopAvc().accept(byteArrayOf(0, 0, 0, 12, 0x65)) }
        assertThrows(IllegalArgumentException::class.java) { DesktopAvc().accept(byteArrayOf(0, 0, 1)) }
        val limited = DesktopAvc()
        assertNull(limited.accept(ByteArray(DesktopVideoFrames.MAX_BYTES), partial = true))
        assertThrows(IllegalArgumentException::class.java) { limited.accept(nal(idr)) }
    }
}
