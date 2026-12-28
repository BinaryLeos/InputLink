package io.inputlink.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.math.abs

/** Only negotiated Android peers may use the two reserved words on the video socket. */
internal object DesktopRecovery {
    const val TIMEOUT_MS = 10_000L
    const val STALE_MS = 1200L
    const val BARRIER = 0
    const val RESUME = -1

    fun supported(platform: String?, state: String) = platform == "android" && state == "readySync"
}

/** Count only uninterrupted display time towards replenishing the three retries. */
internal class DesktopProgress {
    private var since = -1L
    private var last = -1L
    val started get() = last >= 0

    fun stableAtDisplay(now: Long): Boolean {
        if (!started || now - last >= DesktopRecovery.STALE_MS) since = now
        last = now
        return now - since >= 10_000
    }
}

/** A single authenticated video subscription, independent of the control connection. */
internal object DesktopStream {
    interface Sink {
        fun start(generation: Long, width: Int, height: Int, resilient: Boolean)
        fun frame(generation: Long, seq: Int, bytes: ByteArray): Boolean
        fun clear()
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val network = Executors.newSingleThreadExecutor()
    private val replies = Executors.newSingleThreadExecutor()
    private var supported = false
    var allowed = false
        private set
    private var hinted = false
    private var target: Target? = null
    @Volatile private var stream: Channel? = null
    private var serial = 0L
    private var retries = 0
    private val retry = Runnable { request() }
    private val deadline = Runnable { stream?.let { interrupted(it) } }

    private data class Target(val sink: Sink, val ticket: String, val width: Int, val height: Int)

    fun access(granted: Boolean) {
        if (supported && granted == allowed) return
        supported = true
        allowed = granted
        hinted = false
        cancel()
        retries = 0
        request()
    }

    fun reset() {
        supported = false
        allowed = false
        hinted = false
        hide()
    }

    fun hide() {
        target = null
        cancel()
        retries = 0
    }

    fun attach(sink: Sink, ticket: String, point: MousePosition) {
        val next = Target(sink, ticket, point.width, point.height)
        if (target == next) return
        hide()
        target = next
        request()
    }

    fun detach(sink: Sink) {
        if (target?.sink === sink) hide()
    }

    private fun request() {
        val next = target ?: return
        if (stream != null || !supported || Link.mouseTicket != next.ticket) return
        if (!allowed) {
            if (!hinted) Link.desktopHint("要查看实时桌面，请在接收端点「允许共享」")
            hinted = true
            return
        }
        val channel = Channel(next)
        stream = channel
        if (Link.requestDesktop(next.ticket, channel.token, true, retries > 0)) {
            main.postDelayed(deadline, 4500)
        } else hide()
    }

    private fun cancel() {
        main.removeCallbacks(retry)
        main.removeCallbacks(deadline)
        val old = stream ?: return
        stream = null
        old.target.sink.clear()
        old.close()
        Link.requestDesktop(old.target.ticket, old.token, false, false)
    }

    private fun interrupted(channel: Channel) {
        if (channel !== stream) return
        cancel()
        if (retries < 3) {
            main.postDelayed(retry, 400L shl retries++)
        } else Link.desktopHint("实时画面暂不可用，已恢复窗口轮廓")
    }

    fun status(id: String, token: String, state: String) {
        val channel = stream ?: return
        if (token != channel.token || id != channel.target.ticket) return
        when (state) {
            "ready", "readySync" -> {
                if (channel.started || !allowed || Link.mouseTicket != id) return
                channel.resilient = DesktopRecovery.supported(Link.keyPlatform, state)
                if (state != "ready" && !channel.resilient) return
                val connect = Link.desktopChannel() ?: return hide()
                channel.started = true
                main.removeCallbacks(deadline)
                main.postDelayed(deadline, 6500)
                network.execute { channel.receive(connect) }
            }
            "other" -> {
                cancel()
                Link.desktopHint("当前显示器未获共享授权，继续使用窗口轮廓")
            }
            "ended", "gone" -> interrupted(channel)
        }
    }

    fun failed(generation: Long) {
        stream?.takeIf { it.generation == generation }?.let { interrupted(it) }
    }

    fun refresh(generation: Long) {
        val channel = stream ?: return
        if (!channel.resilient || channel.generation != generation || channel.waiting) return
        channel.waiting = true
        // Serialize with ACKs. Do not retire an undisplayed frame just to free the window.
        replies.execute { channel.signal(generation, DesktopRecovery.BARRIER) }
    }

    fun rendered(generation: Long, seq: Int) {
        val channel = stream ?: return
        if (channel.generation != generation) return
        if (!channel.progress.started) main.removeCallbacks(deadline)
        if (channel.progress.stableAtDisplay(SystemClock.elapsedRealtime())) retries = 0
        replies.execute { channel.ack(generation, seq) }
    }

    // The channel owns its socket. No old reader, timeout or ACK can touch a new one.
    private class Channel(val target: Target) {
        val token = UUID.randomUUID().toString().replace("-", "")
        private val raw = Socket()
        private var output: DataOutputStream? = null
        private var acknowledged = 0
        var started = false
        var resilient = false
        @Volatile var waiting = false
        val progress = DesktopProgress()
        @Volatile var generation = 0L

        fun close() { runCatching { raw.close() } }

        fun ack(epoch: Long, seq: Int) {
            if (stream !== this || epoch != generation || seq <= acknowledged || waiting) return
            try {
                output?.writeInt(seq)
                acknowledged = seq
            } catch (_: Exception) { close() }
        }

        fun signal(epoch: Long, value: Int) {
            if (stream !== this || epoch != generation || !waiting) return
            try {
                checkNotNull(output).writeInt(value)
            } catch (_: Exception) { close() }
        }

        private fun start(width: Int, height: Int, fresh: Boolean): Boolean {
            val done = CountDownLatch(1)
            var startedGeneration = 0L
            main.post {
                try {
                    if (stream === this && allowed && Link.mouseTicket == target.ticket &&
                        (!waiting || fresh)) {
                        waiting = false
                        generation = ++serial
                        target.sink.start(generation, width, height, resilient)
                        startedGeneration = generation
                    }
                } finally { done.countDown() }
            }
            check(done.await(2, TimeUnit.SECONDS) && stream === this)
            if (startedGeneration == 0L && waiting && !fresh) return false
            check(startedGeneration != 0L && generation == startedGeneration)
            return true
        }

        fun receive(connect: (Socket) -> SSLSocket) {
            try {
                if (stream !== this) return
                connect(raw).use { tls ->
                    val out = DataOutputStream(tls.outputStream)
                    output = out
                    out.writeBytes("ILV1" + token)
                    out.flush()
                    if (resilient) tls.soTimeout = DesktopRecovery.TIMEOUT_MS.toInt()
                    val input = DataInputStream(BufferedInputStream(tls.inputStream))
                    var last = 0
                    var previous = 0
                    var fresh = false
                    while (stream === this) {
                        val seq = input.readInt()
                        if (seq == DesktopRecovery.BARRIER) {
                            // All pre-stall bytes have now drained. Only now may the sender
                            // capture a new IDR, even when only the downstream path was stuck.
                            check(resilient && waiting && !fresh)
                            fresh = true
                            val epoch = generation
                            replies.execute { signal(epoch, DesktopRecovery.RESUME) }
                            continue
                        }
                        val width = input.readInt()
                        val height = input.readInt()
                        val length = input.readInt()
                        require(DesktopHeader.valid(last, seq, width, height, length, target.width, target.height))
                        val bytes = ByteArray(length)
                        input.readFully(bytes)
                        if (stream !== this) break
                        last = seq
                        if (waiting && !fresh) continue
                        if (fresh || previous != width * 1024 + height) {
                            if (!start(width, height, fresh)) continue
                            fresh = false
                            previous = width * 1024 + height
                        }
                        check(target.sink.frame(generation, seq, bytes))
                    }
                }
            } catch (_: Exception) {
                // A media failure leaves mouse and keyboard control connected.
            } finally {
                close()
                main.post { interrupted(this) }
            }
        }
    }
}

internal object DesktopHeader {
    fun valid(last: Int, seq: Int, width: Int, height: Int, size: Int, columns: Int, rows: Int): Boolean {
        if (seq <= 0 || seq != last + 1 || width !in 64..960 || height !in 64..960 ||
            width % 2 != 0 || height % 2 != 0 || size !in 5..1_048_576 || columns <= 0 || rows <= 0)
            return false
        return abs(width.toLong() * rows - height.toLong() * columns) <= columns.toLong() + rows
    }
}
