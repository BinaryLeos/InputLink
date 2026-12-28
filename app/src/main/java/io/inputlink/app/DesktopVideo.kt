package io.inputlink.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.widget.FrameLayout

/** A passive layer below the existing touch surface and cursor. Never reuse a grant's texture. */
@SuppressLint("ViewConstructor")
internal class DesktopVideo(
    context: Context, private val map: MouseMapView, private val allowed: () -> Boolean
) : FrameLayout(context), DesktopStream.Sink {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: DesktopVideoDecoder? = null
    private var displayed = 0
    private var expires = 0L
    private val timeout = Runnable { active?.let { fail(it) } }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isSaveEnabled = false
    }

    private fun expectPicture(delay: Long) {
        expires = SystemClock.elapsedRealtime() + delay
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, delay)
    }

    override fun start(generation: Long, width: Int, height: Int) {
        clear()
        if (!allowed() || width !in 2..960 || height !in 2..960) {
            main.post { DesktopStream.failed(generation) }
            return
        }
        val decoder = DesktopVideoDecoder(generation, width, height) { source ->
            main.post { fail(source) }
        }
        active = decoder
        expectPicture(3000)
        val texture = TextureView(context)
        texture.isSaveEnabled = false
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            private var checking = false
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                if (active === decoder) decoder.open(surface)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                acknowledge(surface)
                // Some Android renderers notify the UI before RenderThread has latched
                // the new image. During decoder startup five outputs can coalesce into
                // this one callback with timestamp 0, exhausting the sender's ACK window.
                if (checking || active !== decoder || displayed > 0 && displayed >= decoder.released) return
                checking = true
                texture.postOnAnimation {
                    checking = false
                    if (active === decoder && !surface.isReleased) acknowledge(surface)
                }
            }

            private fun acknowledge(surface: SurfaceTexture) {
                if (active !== decoder) return
                // A stalled UI or device sleep can defer the posted timeout past this draw.
                if (!allowed() || SystemClock.elapsedRealtime() >= expires) {
                    map.videoVisible = false
                    main.post { fail(decoder) }
                    return
                }
                // The texture can coalesce several codec outputs into a single display refresh.
                // MediaCodec uses the frame presentation time as the texture timestamp.
                // A later frame may already have been submitted to the surface.
                val seq = DesktopVideoFrames.sequence(surface.timestamp / 1_000L)
                if (seq <= displayed || seq > decoder.released) return
                displayed = seq
                map.videoVisible = true
                expectPicture(1200)
                DesktopStream.rendered(generation, seq)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                if (active === decoder) {
                    map.videoVisible = false
                    main.post { fail(decoder) }
                }
                return true
            }
        }
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun frame(generation: Long, seq: Int, bytes: ByteArray) =
        active?.frame(generation, seq, bytes) == true

    private fun fail(decoder: DesktopVideoDecoder) {
        if (active !== decoder) return
        clear()
        DesktopStream.failed(decoder.generation)
    }

    override fun clear() {
        val decoder = active ?: return
        active = null
        main.removeCallbacks(timeout)
        map.videoVisible = false
        displayed = 0
        decoder.close()
        removeAllViews()
    }
}
