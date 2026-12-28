package io.inputlink.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** One parameter-set cache per encoder. Never forward a partial picture or a config-only buffer. */
internal class DesktopAvc {
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var started = false
    private var pieces: ByteArrayOutputStream? = null
    private val prefix = byteArrayOf(0, 0, 0, 1)

    fun accept(bytes: ByteArray, partial: Boolean = false, config: Boolean = false): ByteArray? {
        val fragments = pieces
        require(bytes.size <= DesktopVideoFrames.MAX_BYTES - (fragments?.size() ?: 0))
        if (partial) {
            (fragments ?: ByteArrayOutputStream().also { pieces = it }).write(bytes)
            return null
        }
        pieces = null
        val data = fragments?.run { write(bytes); toByteArray() } ?: bytes
        if (data.isEmpty()) return null
        val unit = annexB(data, config)
        var picture = false
        var idr = false
        var inlineSps = false
        var inlinePps = false
        var start = 0
        while (start < unit.size) {
            val header = start + if (unit[start + 2] == 1.toByte()) 3 else 4
            require(header < unit.size && unit[header] >= 0)
            var end = header + 1
            while (end < unit.size && !prefixAt(unit, end)) ++end
            when (unit[header].toInt() and 31) {
                7 -> {
                    sps = prefix + unit.copyOfRange(header, end)
                    inlineSps = !picture
                }
                8 -> {
                    pps = prefix + unit.copyOfRange(header, end)
                    inlinePps = !picture
                }
                5 -> { picture = true; idr = true }
                in 1..4 -> picture = true
            }
            start = end
        }
        if (!picture || !started && !idr) return null
        if (!idr) return unit
        val result = if (inlineSps && inlinePps) unit else {
            val sequence = checkNotNull(sps)
            val parameters = checkNotNull(pps)
            require(sequence.size + parameters.size + unit.size <= DesktopVideoFrames.MAX_BYTES)
            sequence + parameters + unit
        }
        if (!started) {
            check(desktopVideoConfig(result) != null)
            started = true
        }
        return result
    }

    private fun prefixAt(bytes: ByteArray, i: Int): Boolean =
        i + 3 <= bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() &&
            (bytes[i + 2] == 1.toByte() || i + 4 <= bytes.size &&
                bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte())

    private fun annexB(data: ByteArray, config: Boolean): ByteArray {
        if (prefixAt(data, 0)) return data
        // Also accept separate unprefixed SPS/PPS and four-byte length-prefixed AVC.
        if (config && (data[0].toInt() and 31) in 7..8) {
            require(data.size + prefix.size <= DesktopVideoFrames.MAX_BYTES)
            return prefix + data
        }
        val buffer = ByteBuffer.wrap(data)
        while (buffer.hasRemaining()) {
            require(buffer.remaining() >= 4)
            val size = buffer.int
            require(size in 1..buffer.remaining())
            prefix.copyInto(data, buffer.position() - 4)
            buffer.position(buffer.position() + size)
        }
        return data
    }
}

/** Synchronous Surface encoder. Only its owner thread configures, drains or releases the codec. */
internal class AndroidDesktopEncoder private constructor(
    private val codec: MediaCodec, val surface: Surface
) : AutoCloseable {
    private val info = MediaCodec.BufferInfo()
    private val avc = DesktopAvc()

    private fun ByteBuffer.bytes(): ByteArray {
        require(remaining() <= DesktopVideoFrames.MAX_BYTES)
        return ByteArray(remaining()).also { get(it) }
    }

    fun next(): ByteArray? {
        val index = codec.dequeueOutputBuffer(info, 12_000L)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val format = codec.outputFormat
            for (key in listOf("csd-0", "csd-1")) {
                val bytes = format.getByteBuffer(key)?.duplicate()?.bytes() ?: continue
                avc.accept(bytes, config = true)
            }
        }
        if (index < 0) return null
        try {
            check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0)
            if (info.size == 0) return null
            val buffer = checkNotNull(codec.getOutputBuffer(index))
            buffer.limit(info.offset + info.size)
            buffer.position(info.offset)
            return avc.accept(buffer.bytes(), info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0,
                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0)
        } finally {
            codec.releaseOutputBuffer(index, false)
        }
    }

    fun requestSync() {
        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    fun bitrate(value: Int) {
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, value) })
        } catch (_: RuntimeException) {
            // Some codecs only accept bitrate at configure time. Resolution fallback still works.
        }
    }

    override fun close() {
        try { codec.release() } finally { surface.release() }
    }

    companion object {
        fun open(size: DesktopSendFormat): AndroidDesktopEncoder {
            val mime = MediaFormat.MIMETYPE_VIDEO_AVC
            val options = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && mime in it.supportedTypes }
                .sortedByDescending { Build.VERSION.SDK_INT >= 29 && it.isHardwareAccelerated }
            for (info in options) {
                val caps = try { info.getCapabilitiesForType(mime) } catch (_: RuntimeException) { continue }
                val color = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                if (color !in caps.colorFormats) continue
                // Some software implementations reject an explicit profile or bitrate mode.
                for (preferred in listOf(true, false)) {
                    val format = MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
                        setInteger(MediaFormat.KEY_FRAME_RATE, DesktopVideoFrames.FPS)
                        setInteger(MediaFormat.KEY_BIT_RATE, size.bitrate)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        // New content still runs at 30 fps. Space idle repeats so the codec
                        // doesn't spend its repeat budget in a short burst of identical frames.
                        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
                        if (Build.VERSION.SDK_INT >= 29) {
                            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, DesktopVideoFrames.FPS.toFloat())
                            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        }
                        if (preferred) {
                            // MediaFormat requires a level whenever a video profile is specified.
                            // At 30 fps level 3 handles 1620 macroblocks, 3.1 handles 3600.
                            val blocks = ((size.width + 15) / 16) * ((size.height + 15) / 16)
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                            setInteger(MediaFormat.KEY_LEVEL, if (blocks <= 1620)
                                MediaCodecInfo.CodecProfileLevel.AVCLevel3 else MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                            setInteger(MediaFormat.KEY_LATENCY, 1)
                            val cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                            if (caps.encoderCapabilities?.isBitrateModeSupported(cbr) == true)
                                setInteger(MediaFormat.KEY_BITRATE_MODE, cbr)
                        }
                    }
                    var codec: MediaCodec? = null
                    var target: Surface? = null
                    try {
                        codec = MediaCodec.createByCodecName(info.name)
                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        target = codec.createInputSurface()
                        codec.start()
                        return AndroidDesktopEncoder(codec, target)
                    } catch (_: Exception) {
                        try { codec?.release() } finally { target?.release() }
                    }
                }
            }
            error("No compatible AVC Surface encoder")
        }
    }
}
