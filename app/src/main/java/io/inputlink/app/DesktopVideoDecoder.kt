package io.inputlink.app

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.util.ArrayDeque

/** One codec and one output surface per grant. All codec calls stay on the same worker. */
internal class DesktopVideoDecoder(
    val generation: Long, private val width: Int, private val height: Int,
    private val onFailure: (DesktopVideoDecoder) -> Unit
) : MediaCodec.Callback() {
    private val frames = DesktopVideoFrames(generation)
    private val thread = HandlerThread("desktop-decoder").apply { start() }
    private val worker = Handler(thread.looper)
    private val inputs = ArrayDeque<Int>()
    private var first: DesktopVideoFrames.Packet? = null
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var submitted = 0
    private var broken = false
    @Volatile private var stopped = false
    @Volatile var released = 0
        private set
    @Volatile var received = 0
        private set

    fun frame(id: Long, seq: Int, bytes: ByteArray): Boolean {
        if (!frames.offer(id, seq, bytes)) return false
        received = seq
        return worker.post { guarded { feed() } }
    }

    fun open(texture: SurfaceTexture) {
        worker.post {
            guarded {
                check(surface == null && !texture.isReleased)
                val output = Surface(texture)
                surface = output
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                format.setInteger(MediaFormat.KEY_FRAME_RATE, DesktopVideoFrames.FPS)
                val decoder = selectDecoder(format)
                codec = decoder
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, DesktopVideoFrames.MAX_BYTES)
                decoder.setCallback(this, worker)
                decoder.configure(format, output, null, 0)
                decoder.start()
            }
        }
    }

    private fun selectDecoder(format: MediaFormat): MediaCodec {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        if (Build.VERSION.SDK_INT < 29) return MediaCodec.createDecoderByType(mime)
        // Preserve platform order for equal choices, including software-only emulators.
        var name: String? = null
        var best = -1
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (info.isEncoder || info.isAlias || mime !in info.supportedTypes) continue
            val caps = info.getCapabilitiesForType(mime)
            if (!caps.isFormatSupported(format)) continue
            val low = Build.VERSION.SDK_INT >= 30 &&
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            val score = (if (info.isHardwareAccelerated) 2 else 0) + (if (low) 1 else 0)
            if (score > best) {
                name = info.name
                best = score
                if (best == 3) break
            }
        }
        if (Build.VERSION.SDK_INT >= 30 && (best == 1 || best == 3))
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        return if (name == null) MediaCodec.createDecoderByType(mime) else MediaCodec.createByCodecName(name)
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = guarded {
        inputs.addLast(index)
        feed()
    }

    private fun feed() {
        val decoder = codec ?: return
        while (!stopped && inputs.isNotEmpty()) {
            val packet = first ?: frames.poll() ?: return
            val config = submitted == 0 && first == null
            first = if (config) packet else null
            val bytes = if (config) checkNotNull(desktopVideoConfig(packet.bytes)) else packet.bytes
            val index = inputs.removeFirst()
            val input = checkNotNull(decoder.getInputBuffer(index))
            input.clear()
            input.put(bytes)
            if (config) {
                decoder.queueInputBuffer(index, 0, bytes.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            } else {
                val flags = if (submitted == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                decoder.queueInputBuffer(index, 0, bytes.size, DesktopVideoFrames.pts(packet.seq), flags)
                submitted = packet.seq
            }
        }
    }

    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = guarded {
        // Some decoders report macroblock-aligned dimensions with an inclusive crop.
        fun visibleSize(key: String, low: String, high: String): Int =
            if (format.containsKey(low) && format.containsKey(high))
                format.getInteger(high) - format.getInteger(low) + 1 else format.getInteger(key)
        check(visibleSize(MediaFormat.KEY_WIDTH, "crop-left", "crop-right") == width &&
            visibleSize(MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom") == height)
    }

    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guarded {
        check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0)
        val seq = DesktopVideoFrames.sequence(info.presentationTimeUs)
        val display = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && seq > released && seq <= submitted
        codec.releaseOutputBuffer(index, display)
        if (display) released = seq
    }

    override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) = fail()

    private fun fail() {
        if (stopped || broken) return
        broken = true
        frames.close()
        onFailure(this)
    }

    private inline fun guarded(block: () -> Unit) {
        if (stopped || broken) return
        try {
            block()
        } catch (_: Exception) {
            fail()
        }
    }

    fun close() {
        if (stopped) return
        stopped = true
        frames.close()
        worker.post {
            first = null
            inputs.clear()
            try { codec?.release() } catch (_: RuntimeException) {}
            surface?.release()
            thread.quit()
        }
    }
}
