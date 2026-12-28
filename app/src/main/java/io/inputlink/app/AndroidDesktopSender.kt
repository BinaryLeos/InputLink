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

/** Same display-ACK policy and startup allowance as the Windows sender. Times are local milliseconds. */
internal class DesktopSendWindow(low: Boolean) {
    var low = low
        private set
    @Volatile var sent = 0
        private set
    private var formatStart = 0
    private var confirmed = 0
    private val time = LongArray(8)
    private var changed = 0L
    private var windowStart = 0L
    private var lastSample = 0L
    private var slow = 0
    private var samples = 0
    private var healthy = 0

    fun beginFormat() {
        // Replacing the decoder loses ACKs for old-resolution frames, but not sequence numbering.
        formatStart = sent
        confirmed = sent
    }

    fun canSend(now: Long, ack: Int, receivedAt: Long = now): Boolean {
        require(ack in 0..sent)
        if (ack > confirmed) {
            confirmed = ack
            // Codec drain and display rebinding can block the producer after an ACK arrived.
            observe(receivedAt, receivedAt - time[ack % time.size])
        }
        if (sent - confirmed < 5) return true
        val timeout = if (confirmed == formatStart) 3000L else 1250L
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

    private fun observe(now: Long, latency: Long) {
        if (now < 1200 || now - changed < 1000) return
        if (low) {
            if (samples == 0 || now - lastSample > 350) {
                windowStart = now
                samples = 0
                healthy = 0
            }
            lastSample = now
            samples++
            if (latency <= 90) healthy++
            if (now - windowStart < 8000) return
            val recovered = healthy * 10 >= samples * 9 && latency < 110
            samples = 0
            if (!recovered) return
        } else {
            slow = if (latency >= 110) slow + 1 else maxOf(0, slow - 1)
            if (slow < 4) return
        }
        low = !low
        changed = now
        slow = 0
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

internal class AndroidDesktopSender(private val width: Int, private val height: Int, private val low: Boolean) {
    fun run(socket: SSLSocket, active: () -> Boolean, surface: (Surface?, Int, Int) -> Boolean) {
        if (!active()) return
        socket.tcpNoDelay = true
        socket.sendBufferSize = 64 * 1024
        socket.soTimeout = 150
        val output = DataOutputStream(BufferedOutputStream(socket.outputStream))
        val window = DesktopSendWindow(low)
        val start = SystemClock.elapsedRealtime()
        val acks = Acks(socket, window, active, start)
        fun now() = SystemClock.elapsedRealtime() - start
        fun live() = !acks.done && active()
        thread(name = "desktop-acks", isDaemon = true) { acks.read() }
        try {
            while (live()) {
                val level = window.low
                val size = DesktopSendFormat.fit(width, height, level)
                val encoder = AndroidDesktopEncoder.open(size)
                try {
                    if (!live() || !surface(encoder.surface, size.width, size.height)) return
                    window.beginFormat()
                    val refresh = DesktopRefresh(level, now())
                    var next = 0L
                    while (live()) {
                        val ack = acks.latest
                        val time = now()
                        if (!window.canSend(time, ack.seq, ack.receivedAt) || time < next) {
                            Thread.sleep(4)
                            continue
                        }
                        if (window.low != level) break
                        val picture = encoder.next()
                        if (!live()) return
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

        fun read() {
            try {
                val input = socket.inputStream
                val bytes = ByteArray(4)
                val value = ByteBuffer.wrap(bytes)
                var offset = 0
                while (!done && active() && SystemClock.elapsedRealtime() - writingSince <= 1250) {
                    val n = try { input.read(bytes, offset, bytes.size - offset) }
                    catch (_: SocketTimeoutException) { continue }
                    if (n <= 0) break
                    offset += n
                    if (offset != 4) continue
                    val seq = value.getInt(0)
                    if (seq <= latest.seq || seq > window.sent) break
                    latest = Ack(seq, SystemClock.elapsedRealtime() - start)
                    offset = 0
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
