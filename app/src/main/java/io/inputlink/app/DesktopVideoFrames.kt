package io.inputlink.app

import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.roundToInt

/** The overlay and the decoder use the same receiver pixel grid, even for downscaled video. */
internal fun desktopVideoBounds(area: MouseBounds, point: MousePosition?): MouseBounds? {
    if (point?.valid != true || area.width <= 0 || area.height <= 0) return null
    val frame = MouseMapFrame(area.width, area.height, point.width, point.height)
    val left = frame.left.roundToInt()
    val top = frame.top.roundToInt()
    val width = frame.right.roundToInt() - left
    val height = frame.bottom.roundToInt() - top
    if (width <= 0 || height <= 0) return null
    return MouseBounds(area.x + left, area.y + top, width, height)
}

/** No P frame is useful once its predecessor is missing. Reject the stream instead of skipping. */
internal class DesktopVideoFrames(private val generation: Long) {
    class Packet(val seq: Int, val bytes: ByteArray)
    private val pending = ArrayDeque<Packet>()
    private var last = 0
    private var closed = false

    @Synchronized fun offer(id: Long, seq: Int, bytes: ByteArray): Boolean {
        // A resolution change starts another decoder with the stream's sequence still advancing.
        if (closed || generation != id || seq < 1 || (last != 0 && seq != last + 1) ||
            bytes.size !in 1..MAX_BYTES || pending.size >= CAPACITY) return false
        pending.addLast(Packet(seq, bytes))
        last = seq
        return true
    }

    @Synchronized fun poll(): Packet? = pending.pollFirst()

    @Synchronized fun close() {
        closed = true
        pending.clear()
    }

    companion object {
        const val CAPACITY = 8
        const val MAX_BYTES = 1024 * 1024
        const val FPS = 30
        fun pts(seq: Int) = seq * 1_000_000L / FPS
        fun sequence(pts: Long) = ((pts * FPS + 500_000L) / 1_000_000L).toInt()
    }
}

/** Collect SPS and PPS preceding the first IDR. MediaCodec requires four-byte CSD prefixes. */
internal fun desktopVideoConfig(bytes: ByteArray): ByteArray? {
    val output = ByteArrayOutputStream()
    val prefix = byteArrayOf(0, 0, 0, 1)
    var start = -1
    var type = 0
    var zeros = 0
    var sps = false
    var pps = false
    for (i in bytes.indices) {
        val value = bytes[i].toInt()
        if (value == 1 && zeros >= 2) {
            if (type == 7 || type == 8) {
                val length = i - zeros - start
                if (length < 2) return null
                output.write(prefix)
                output.write(bytes, start, length)
                if (type == 7) sps = true else pps = true
            }
            start = i + 1
            if (start + 1 >= bytes.size || bytes[start] < 0) return null
            type = bytes[start].toInt() and 31
            if (type in 1..4) return null
            if (type == 5) return if (sps && pps) output.toByteArray() else null
        }
        zeros = if (value == 0) zeros + 1 else 0
    }
    return null
}
