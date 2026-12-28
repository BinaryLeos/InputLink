package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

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

    @Test fun negotiatedTimeoutStillBoundsColdAndWarmWindowsAndResyncKeepsSequence() {
        val window = DesktopSendWindow(false, resilient = true)
        window.beginFormat()
        repeat(5) { window.publish(it * 33L) }
        assertFalse(window.canSend(DesktopRecovery.TIMEOUT_MS, 0))
        assertThrows(IllegalStateException::class.java) { window.canSend(DesktopRecovery.TIMEOUT_MS + 1, 0) }
        assertThrows(IllegalStateException::class.java) { window.publish(11_000) }
        window.resync(11_000)
        window.beginFormat()
        assertTrue(window.low)
        assertEquals(450_000, window.bitrate(800_000))
        repeat(5) { assertEquals(it + 6, window.publish(11_100 + it * 33L)) }
        assertFalse(window.canSend(11_300, 5)) // Late ACK from the discarded format.
        assertTrue(window.canSend(11_320, 6))
        assertEquals(11, window.publish(11_320))
        assertFalse(window.canSend(11_133 + DesktopRecovery.TIMEOUT_MS, 6))
        assertThrows(IllegalStateException::class.java) {
            window.canSend(11_134 + DesktopRecovery.TIMEOUT_MS, 6)
        }
    }

    // Keep generating at the source cadence while earlier frames are still in flight.
    private class Feed(low: Boolean = false) {
        val window = DesktopSendWindow(low)
        private val pending = ArrayDeque<Pair<Int, Long>>()
        private var ack = 0
        var now = 0L
        var switches = 0
        val bitrate get() = window.bitrate(if (window.low) 800_000 else 1_800_000)

        init { window.beginFormat() }

        fun run(ticks: Int, delay: Long, period: Long = 33) {
            repeat(ticks) {
                while (pending.isNotEmpty() && pending.first().second <= now) {
                    val (seq, receivedAt) = pending.removeFirst()
                    val previous = window.low
                    ack = seq
                    window.canSend(now, ack, receivedAt)
                    if (window.low != previous) {
                        switches++
                        window.beginFormat()
                    }
                }
                if (window.canSend(now, ack)) {
                    val arrival = maxOf(now + delay, pending.peekLast()?.second ?: 0L)
                    pending.addLast(window.publish(now) to arrival)
                }
                now += period
            }
        }
    }

    @Test fun idleRepeatsAndShortMotionBurstsDoNotCauseQualitySwitches() {
        val feed = Feed()
        repeat(30) {
            feed.run(12, 165, 200)
            feed.run(5, 140)
            feed.run(12, 50)
        }
        assertEquals(0, feed.switches)
        assertEquals(1_800_000, feed.bitrate)
    }

    @Test fun motionReducesBitrateBeforeResolutionThenProbesHighAfterEightHealthySeconds() {
        val feed = Feed()
        feed.run(60, 50)
        feed.run(18, 135)
        assertFalse(feed.window.low)
        assertEquals(1_200_000, feed.bitrate)
        feed.run(300, 135)
        assertTrue(feed.window.low)
        assertEquals(800_000, feed.bitrate)
        feed.run(190, 50)
        feed.now += 1000 // Feedback gap invalidates the earlier good samples.
        feed.run(120, 50)
        feed.run(1, 125)
        feed.run(119, 50)
        assertTrue(feed.window.low)
        feed.run(12, 50)
        assertFalse(feed.window.low)
        assertEquals(1_200_000, feed.bitrate)
        feed.run(18, 165) // A cold decoder after the upgrade must not undo it.
        feed.run(110, 50)
        assertEquals(1_800_000, feed.bitrate)
        assertEquals(2, feed.switches)
    }

    @Test fun sustainedSevereCongestionCutsLowRateWithoutAnotherRebuild() {
        val feed = Feed(low = true)
        feed.run(420, 280)
        assertEquals(450_000, feed.bitrate)
        feed.run(42, 50)
        assertEquals(450_000, feed.bitrate)
        feed.run(36, 50)
        assertEquals(800_000, feed.bitrate)
        assertEquals(0, feed.switches)
    }

    @Test fun resyncCannotPromoteTheNewEncoderUsingEarlierHealthyFeedback() {
        val feed = Feed(low = true)
        feed.run(264, 45)
        assertTrue(feed.window.low)
        val sent = feed.window.sent
        feed.window.resync(feed.now)
        feed.window.beginFormat()
        feed.run(60, 45)
        assertTrue(feed.window.sent > sent)
        assertEquals(450_000, feed.bitrate)
        feed.run(60, 45)
        assertEquals(800_000, feed.bitrate)
        assertEquals(0, feed.switches)
    }

    @Test fun firstActualDisplayStartsCooldownEvenWhenCodecStartupWasSlow() {
        val feed = Feed()
        feed.now = 6000
        feed.run(31, 140)
        assertEquals(1_800_000, feed.bitrate)
        assertEquals(0, feed.switches)
        feed.run(36, 140)
        assertEquals(800_000, feed.bitrate)
        assertEquals(1, feed.switches)
    }
}
