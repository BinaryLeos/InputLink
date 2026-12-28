package io.inputlink.app

import android.os.SystemClock
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.math.round

internal data class DesktopSendFormat(val width: Int, val height: Int, val bitrate: Int) {
    companion object {
        fun fit(width: Int, height: Int, low: Boolean): DesktopSendFormat {
            require(width in 64..131072 && height in 64..131072)
            val limit = if (low) 640.0 else 960.0
            val scale = minOf(1.0, limit / maxOf(width, height))
            fun side(n: Int) = 2 * round(n * scale / 2).toInt()
            val w = side(width)
            val h = side(height)
            require(DesktopHeader.valid(0, 1, w, h, 5, width, height))
            return DesktopSendFormat(w, h, if (low) 800_000 else 1_800_000)
        }
    }
}

/** Five unconfirmed frames at most. Send and ACK timestamps share one local monotonic clock. */
internal class DesktopSendWindow(low: Boolean, val resilient: Boolean = false) {
    var low = low
        private set
    @Volatile var sent = 0
        private set
    private var formatStart = 0
    private var confirmed = 0
    private val time = LongArray(8)
    private var sampleAfter = 1200L
    private var reduced = false
    private var slowSince = 0L
    private var windowStart = 0L
    private var lastSample = 0L
    private var slow = 0
    private var samples = 0
    private var healthy = 0

    fun beginFormat() {
        // Replacing the decoder loses ACKs for old-resolution frames, but not sequence numbering.
        formatStart = sent
        confirmed = sent
        slow = 0
        samples = 0
    }

    fun resync(now: Long) {
        low = true
        reduced = true
        sampleAfter = now + 1000
        slow = 0
        samples = 0
    }

    fun bitrate(normal: Int): Int =
        if (reduced) minOf(normal, if (low) 450_000 else 1_200_000) else normal

    fun canSend(now: Long, ack: Int, receivedAt: Long = now): Boolean {
        require(ack in 0..sent)
        if (ack > confirmed) {
            // The first new-format display can come well after the switch decision.
            if (confirmed == formatStart) sampleAfter = maxOf(sampleAfter, receivedAt + 1000)
            val sentAt = time[ack % time.size]
            // Idle repeats are ~200 ms apart. Their decoder delay alone is a poor
            // congestion signal unless multiple pictures actually accumulate.
            val busy = sent - confirmed >= 3 || sentAt - time[(ack - 1) % time.size] <= 150
            confirmed = ack
            // Codec drain and display rebinding can block the producer after an ACK arrived.
            if (receivedAt >= sampleAfter) observe(receivedAt, receivedAt - sentAt, busy)
        }
        if (sent - confirmed < 5) return true
        val timeout = when {
            resilient -> DesktopRecovery.TIMEOUT_MS
            confirmed == formatStart -> 3000L
            else -> 1250L
        }
        check(now - time[(confirmed + 1) % time.size] <= timeout)
        return false
    }

    fun publish(now: Long): Int {
        check(sent < Int.MAX_VALUE && sent - confirmed < 5)
        val next = sent + 1
        time[next % time.size] = now
        sent = next
        return next
    }

    private fun observe(now: Long, latency: Long, busy: Boolean) {
        if (now - lastSample > 350) samples = 0
        if (now - lastSample > 1000 || !busy) slow = 0
        lastSample = now
        // Try a cheaper encode in place before rebuilding both codecs. Require
        // sustained pressure: one burst of queued ACKs must not change resolution.
        val threshold = if (low) 220L else 110L
        if (busy && latency >= threshold) {
            if (slow == 0) slowSince = now
            slow = minOf(4, slow + 1)
        } else slow = maxOf(0, slow - 1)
        if (slow >= 4) {
            samples = 0
            if (now - slowSince >= 200) reduced = true
            if (!low && now - slowSince >= 800) {
                low = true
                reduced = false
            }
            return
        }
        if (!low && !reduced) return
        // A gap or sustained poor feedback starts a new recovery interval. Do
        // not make a healed link wait for the end of an earlier bad interval.
        if (samples == 0) {
            windowStart = now
            healthy = 0
        }
        samples++
        if (latency <= 90) healthy++
        if (samples - healthy > maxOf(1, samples / 10)) {
            samples = 0
            return
        }
        if (healthy * 10 < samples * 9 || latency >= 110) return
        if (now - windowStart >= 2000) reduced = false
        if (low && now - windowStart >= 8000) {
            low = false
            // Probe the larger picture at a lower bitrate before returning to full rate.
            reduced = true
            samples = 0
        }
    }
}

/** A static desktop may stop producing buffers even with KEY_REPEAT_PREVIOUS_FRAME_AFTER. */
internal class DesktopRefresh(private val low: Boolean, start: Long) {
    private val interval = if (low) 250L else 650L
    private var lastPicture = start
    private var due = start + interval

    fun picture(now: Long) {
        lastPicture = now
        due = now + interval
    }

    fun needsRefresh(now: Long): Boolean {
        check(now - lastPicture < 2600)
        return now >= due
    }

    fun requested(now: Long) {
        // A detach + attach can be coalesced into one display traversal. Give a missed
        // refresh another chance within even the 1.6.1 viewer's 1200 ms display budget.
        due = now + 200
    }
}

/** One request, one drain marker and one reply per recovery, all scoped to one TLS socket. */
internal class DesktopBarrier(private val enabled: Boolean) {
    private enum class State { RUNNING, REQUESTED, DRAINING, RESUMED }
    @Volatile private var state = State.RUNNING
    private var through = 0
    val requested get() = state == State.REQUESTED
    val resumed get() = state == State.RESUMED

    fun receive(value: Int, sent: Int) {
        check(enabled)
        state = when (value) {
            DesktopRecovery.BARRIER -> {
                check(state == State.RUNNING && sent > through)
                State.REQUESTED
            }
            DesktopRecovery.RESUME -> {
                check(state == State.DRAINING)
                State.RESUMED
            }
            else -> error("Invalid video control")
        }
    }

    fun draining(sent: Int) {
        check(requested)
        through = sent
        state = State.DRAINING
    }

    fun restart() {
        check(resumed)
        state = State.RUNNING
    }
}

internal class AndroidDesktopSender(
    private val width: Int, private val height: Int, private val low: Boolean, private val resilient: Boolean
) {
    fun run(socket: SSLSocket, active: () -> Boolean, surface: (Surface?, Int, Int) -> Boolean) {
        if (!active()) return
        socket.tcpNoDelay = true
        socket.sendBufferSize = 64 * 1024
        socket.soTimeout = 150
        val output = DataOutputStream(BufferedOutputStream(socket.outputStream))
        val window = DesktopSendWindow(low, resilient)
        val start = SystemClock.elapsedRealtime()
        val acks = Acks(socket, window, active, start)
        fun now() = SystemClock.elapsedRealtime() - start
        fun live() = !acks.done && active()
        thread(name = "desktop-acks", isDaemon = true) { acks.read() }
        try {
            while (live()) {
                if (acks.barrier.requested) {
                    // Never abandon a partial write. The marker follows every byte from
                    // the previous encoder. Leave the projection detached until the reply.
                    acks.writingSince = SystemClock.elapsedRealtime()
                    try {
                        acks.barrier.draining(window.sent)
                        output.writeInt(DesktopRecovery.BARRIER)
                        output.flush()
                        while (live() && !acks.barrier.resumed) Thread.sleep(8)
                        if (!live()) return
                        acks.barrier.restart()
                        window.resync(now())
                    } finally {
                        acks.writingSince = Long.MAX_VALUE
                    }
                }
                val level = window.low
                val size = DesktopSendFormat.fit(width, height, level)
                var bitrate = window.bitrate(size.bitrate)
                val encoder = AndroidDesktopEncoder.open(size.copy(bitrate = bitrate))
                try {
                    if (!live() || !surface(encoder.surface, size.width, size.height)) return
                    window.beginFormat()
                    val refresh = DesktopRefresh(level, now())
                    var next = 0L
                    while (live() && !acks.barrier.requested) {
                        val ack = acks.latest
                        val time = now()
                        if (!window.canSend(time, ack.seq, ack.receivedAt)) {
                            // Waiting for display feedback is not a failure of the encoder.
                            refresh.picture(time)
                            Thread.sleep(4)
                            continue
                        }
                        if (time < next) {
                            Thread.sleep(4)
                            continue
                        }
                        if (window.low != level) break
                        val desired = window.bitrate(size.bitrate)
                        if (desired != bitrate) {
                            encoder.bitrate(desired)
                            bitrate = desired
                        }
                        val picture = encoder.next()
                        if (!live()) return
                        if (acks.barrier.requested) break
                        if (picture == null) {
                            if (refresh.needsRefresh(now())) {
                                if (!surface(null, size.width, size.height) || !live()) return
                                encoder.requestSync()
                                // Keep the detach visible across a display refresh. Only the
                                // video worker waits, never the control or UI thread.
                                Thread.sleep(34)
                                if (!live() || !surface(encoder.surface, size.width, size.height)) return
                                refresh.requested(now())
                            }
                            continue
                        }
                        require(picture.size in 5..DesktopVideoFrames.MAX_BYTES)
                        val lastPicture = now()
                        refresh.picture(lastPicture)
                        next = maxOf(next + 1000L / DesktopVideoFrames.FPS, lastPicture + 16)
                        if (!live()) return
                        acks.writingSince = SystemClock.elapsedRealtime()
                        try {
                            output.writeInt(window.publish(lastPicture))
                            output.writeInt(size.width)
                            output.writeInt(size.height)
                            output.writeInt(picture.size)
                            output.write(picture)
                            output.flush()
                            if (now() - lastPicture > 200) refresh.picture(now())
                        } finally {
                            acks.writingSince = Long.MAX_VALUE
                        }
                    }
                } finally {
                    try { surface(null, size.width, size.height) } finally { encoder.close() }
                }
            }
        } finally {
            acks.done = true
        }
    }

    private data class Ack(val seq: Int, val receivedAt: Long)

    // SSLSocket has no public write timeout. Its independent ACK reader also cuts off
    // a blocked video write on revocation or timeout. The caller owns normal socket close.
    private class Acks(
        val socket: SSLSocket, val window: DesktopSendWindow, val active: () -> Boolean, val start: Long
    ) {
        @Volatile var done = false
        @Volatile var latest = Ack(0, 0)
        @Volatile var writingSince = Long.MAX_VALUE
        val barrier = DesktopBarrier(window.resilient)

        fun read() {
            try {
                val input = socket.inputStream
                val bytes = ByteArray(4)
                val value = ByteBuffer.wrap(bytes)
                var offset = 0
                val limit = if (window.resilient) DesktopRecovery.TIMEOUT_MS else 1250L
                while (!done && active() && SystemClock.elapsedRealtime() - writingSince <= limit) {
                    val n = try { input.read(bytes, offset, bytes.size - offset) }
                    catch (_: SocketTimeoutException) { continue }
                    if (n <= 0) break
                    offset += n
                    if (offset != 4) continue
                    val seq = value.getInt(0)
                    offset = 0
                    if (seq <= 0) {
                        barrier.receive(seq, window.sent)
                        continue
                    }
                    if (seq <= latest.seq || seq > window.sent) break
                    latest = Ack(seq, SystemClock.elapsedRealtime() - start)
                }
            } catch (_: Exception) {
                // Stop just this media stream.
            } finally {
                val close = !done
                done = true
                if (close) runCatching { socket.close() }
            }
        }
    }
}
