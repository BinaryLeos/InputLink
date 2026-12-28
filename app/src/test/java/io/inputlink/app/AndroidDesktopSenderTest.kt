package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class AndroidDesktopSenderTest {
    @Test fun missedStaticRefreshRetriesBeforeLegacyViewerTimesOut() {
        val refresh = DesktopRefresh(false, 0)
        assertFalse(refresh.needsRefresh(649))
        assertTrue(refresh.needsRefresh(650))
        refresh.requested(690)
        assertFalse(refresh.needsRefresh(889))
        assertTrue(refresh.needsRefresh(890))
        refresh.requested(930)
        assertTrue(refresh.needsRefresh(1130))
        refresh.picture(1150)
        assertFalse(refresh.needsRefresh(1799))
        assertTrue(refresh.needsRefresh(1800))
        refresh.requested(3710)
        assertThrows(IllegalStateException::class.java) { refresh.needsRefresh(3750) }
    }

    @Test fun longIdleRunAndRepeatedMissesKeepOneFormatAndOneSequence() {
        val start = Int.MAX_VALUE.toLong() - 500
        val refresh = DesktopRefresh(false, start)
        val window = DesktopSendWindow(false)
        window.beginFormat()
        var time = start
        repeat(12_000) { index ->
            val last = time
            time += 655
            assertTrue(refresh.needsRefresh(time))
            refresh.requested(time + 40)
            if (index % 3 == 0) {
                time += 245
                assertTrue(refresh.needsRefresh(time))
                refresh.requested(time + 40)
            }
            time += 80
            assertTrue(time - last < 1200)
            refresh.picture(time)
            assertEquals(index + 1, window.publish(time))
            // A delayed drain must not turn an already received ACK into network congestion.
            assertTrue(window.canSend(time + 180, index + 1, time + 40))
            assertFalse(window.low)
        }
        val low = DesktopRefresh(true, time)
        assertFalse(low.needsRefresh(time + 249))
        assertTrue(low.needsRefresh(time + 250))
    }

    @Test fun formatsFitOriginalDisplayAndMatchTheReceivingDecoder() {
        assertEquals(DesktopSendFormat(960, 540, 1_800_000), DesktopSendFormat.fit(1920, 1080, false))
        assertEquals(DesktopSendFormat(640, 400, 800_000), DesktopSendFormat.fit(1920, 1200, true))
        assertEquals(DesktopSendFormat(540, 960, 1_800_000), DesktopSendFormat.fit(1080, 1920, false))
        assertEquals(DesktopSendFormat(960, 402, 1_800_000), DesktopSendFormat.fit(2560, 1072, false))
        for ((w, h) in listOf(1080 to 2340, 900 to 1600, 1440 to 3120, 1920 to 1200, 721 to 1601, 480 to 480)) {
            for (low in listOf(false, true)) {
                val format = DesktopSendFormat.fit(w, h, low)
                assertTrue(DesktopHeader.valid(0, 1, format.width, format.height, 5000, w, h))
            }
        }
        assertThrows(IllegalArgumentException::class.java) { DesktopSendFormat.fit(65536, 65, false) }
    }

    @Test fun outstandingPicturesAreBoundedEvenWithLostAcksAndDecoderChanges() {
        val window = DesktopSendWindow(false)
        window.beginFormat()
        repeat(5) { assertEquals(it + 1, window.publish(it * 33L)) }
        assertFalse(window.canSend(3000, 0))
        assertThrows(IllegalStateException::class.java) { window.canSend(3001, 0) }
        assertThrows(IllegalStateException::class.java) { window.publish(3002) }
        assertThrows(IllegalArgumentException::class.java) { window.canSend(3002, 6) }
        assertTrue(window.canSend(3003, 3))
        window.beginFormat()
        repeat(5) { assertEquals(it + 6, window.publish(3100 + it * 33L)) }
        assertFalse(window.canSend(5600, 5)) // Late old-format ACK leaves the new decoder its full grace period.
        assertTrue(window.canSend(5700, 9))
        repeat(4) { window.publish(5800 + it * 33L) }
        assertThrows(IllegalStateException::class.java) { window.canSend(6000, 9) }
    }

    @Test fun latencyAdjustsBitrateOnlyAfterEnoughDisplayFeedback() {
        val window = DesktopSendWindow(false)
        var time = 0L
        fun feedback(latency: Long) {
            val seq = window.publish(time)
            time += latency
            assertTrue(window.canSend(time, seq))
        }
        repeat(6) { feedback(180) } // startup
        repeat(3) { feedback(120) }
        assertFalse(window.low)
        feedback(120)
        assertTrue(window.low)
        window.beginFormat()
        repeat(140) { feedback(50) }
        assertTrue(window.low)
        time += 1000 // a gap resets the recovery interval
        repeat(159) { feedback(if (it == 12) 115 else 50) }
        assertTrue(window.low)
        repeat(4) { feedback(50) }
        assertFalse(window.low)
        repeat(4) { feedback(120) }
        assertFalse(window.low)
    }
}
