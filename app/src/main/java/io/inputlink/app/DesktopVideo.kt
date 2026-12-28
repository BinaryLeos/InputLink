package io.inputlink.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.widget.FrameLayout

/** Deadlines are relative to decoder startup or the last frame actually shown. */
internal class DesktopPresentation(private val androidSource: Boolean, start: Long, val resilient: Boolean = false) {
    private companion object {
        const val STALE_MS = DesktopRecovery.STALE_MS
        const val TIMEOUT_MS = 3000L
    }

    var displayed = 0
        private set
    var deadline = start + TIMEOUT_MS
        private set
    var covered = false
        private set
    private var staleThrough = 0
    private var retries = 0

    fun checkTime(now: Long, received: Int): Boolean {
        if (now < deadline) return true
        // The negotiated path requires a new decoder after the barrier. No picture
        // on the old texture, including a late latch, may remove the cover.
        val cutoff = deadline - STALE_MS + if (resilient) DesktopRecovery.TIMEOUT_MS else TIMEOUT_MS
        if (!androidSource || displayed == 0 || covered || now >= cutoff) return false
        staleThrough = if (resilient) Int.MAX_VALUE else received
        covered = true
        deadline = cutoff
        return true
    }

    fun updated() { retries = 6 }

    fun present(now: Long, seq: Int, released: Int): Boolean {
        if (now >= deadline || seq <= displayed || seq <= staleThrough || seq > released) return false
        displayed = seq
        covered = false
        deadline = now + STALE_MS
        if (seq == released) retries = 0
        return true
    }

    fun recheck(): Boolean {
        if (retries == 0) return false
        retries--
        return true
    }
}

/** A passive layer below the existing touch surface and cursor. Never reuse a grant's texture. */
@SuppressLint("ViewConstructor")
internal class DesktopVideo(
    context: Context, private val map: MouseMapView, private val allowed: () -> Boolean
) : FrameLayout(context), DesktopStream.Sink {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: DesktopVideoDecoder? = null
    private lateinit var presentation: DesktopPresentation
    private val timeout = Runnable {
        active?.let { decoder ->
            val now = SystemClock.elapsedRealtime()
            if (canDisplay(decoder, now)) scheduleTimeout(now) else fail(decoder)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isSaveEnabled = false
    }

    private fun scheduleTimeout(now: Long) {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, presentation.deadline - now)
    }

    private fun canDisplay(decoder: DesktopVideoDecoder, now: Long): Boolean {
        if (!allowed() || !presentation.checkTime(now, decoder.received)) return false
        if (presentation.covered && foreground == null) {
            // Keep the texture attached so the next picture can still latch underneath.
            foreground = ColorDrawable(0xffedf4fc.toInt())
            map.videoVisible = false
            if (presentation.resilient) DesktopStream.refresh(decoder.generation)
        }
        return true
    }

    override fun start(generation: Long, width: Int, height: Int, resilient: Boolean) {
        clear()
        if (!allowed() || width !in 2..960 || height !in 2..960) {
            main.post { DesktopStream.failed(generation) }
            return
        }
        val decoder = DesktopVideoDecoder(generation, width, height) { source ->
            main.post { fail(source) }
        }
        active = decoder
        val now = SystemClock.elapsedRealtime()
        presentation = DesktopPresentation(Link.keyPlatform == "android", now, resilient)
        scheduleTimeout(now)
        val texture = TextureView(context)
        texture.isSaveEnabled = false
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            private var checking = false
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                if (active === decoder) decoder.open(surface)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (active !== decoder) return
                presentation.updated()
                acknowledge(surface)
            }

            private fun acknowledge(surface: SurfaceTexture) {
                if (active !== decoder || surface.isReleased) return
                val time = SystemClock.elapsedRealtime()
                if (!canDisplay(decoder, time)) {
                    map.videoVisible = false
                    main.post { fail(decoder) }
                    return
                }
                // RenderThread may latch after this callback, or the decoder may still
                // be returning from releaseOutputBuffer. Never ACK an inferred frame.
                val seq = DesktopVideoFrames.sequence(surface.timestamp / 1_000L)
                if (presentation.present(time, seq, decoder.released)) {
                    if (foreground != null) foreground = null
                    map.videoVisible = true
                    scheduleTimeout(time)
                    DesktopStream.rendered(generation, seq)
                }
                if (checking || !presentation.recheck()) return
                checking = true
                texture.postOnAnimation {
                    checking = false
                    acknowledge(surface)
                }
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
        foreground = null
        decoder.close()
        removeAllViews()
    }
}
