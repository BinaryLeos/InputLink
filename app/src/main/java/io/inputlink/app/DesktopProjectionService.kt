package io.inputlink.app

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The service owns one projection and display. The encoder owns each borrowed Surface. */
class DesktopProjectionService : Service() {
    private class Consent(val session: Long, val resultCode: Int, val data: Intent) {
        val token = UUID.randomUUID().toString()
    }

    private class Output(val surface: Surface?, val width: Int, val height: Int) {
        val ready = CompletableFuture<Boolean>()
    }

    companion object {
        private const val CHANNEL = "desktop-projection"
        private const val NOTICE = 126
        private const val STOP = "io.inputlink.app.STOP_DESKTOP"
        private const val FAILED = "无法开始屏幕共享，请重新授权"
        private const val LOCKED = "屏幕已关闭或锁定，共享已停止"
        private const val WRONG_REGION = "共享区域与屏幕不一致，请重新选择整个屏幕"
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private var pending: Consent? = null
        private var active: WeakReference<Capture>? = null

        fun consent(context: Context): Intent {
            val manager = checkNotNull(context.getSystemService(MediaProjectionManager::class.java))
            return if (Build.VERSION.SDK_INT >= 34)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent()
        }

        fun start(context: Context, resultCode: Int, data: Intent, session: Long) {
            if (!AndroidDesktop.accepts(session) || pending?.session == session ||
                active?.get()?.session == session) return
            if (resultCode != Activity.RESULT_OK) return AndroidDesktop.stopped(session, "未允许屏幕共享")
            stop(context)
            // Keep the one-use consent result in this process only. A delayed or restarted
            // service cannot replay it after a cancellation, disconnect or process death.
            val request = Consent(session, resultCode, data)
            pending = request
            try {
                checkNotNull(context.startForegroundService(Intent(context, DesktopProjectionService::class.java)
                    .putExtra("token", request.token)))
            } catch (_: RuntimeException) {
                pending = null
                AndroidDesktop.stopped(session, FAILED)
            }
        }

        fun stop(context: Context) {
            // A pending startForegroundService must enter foreground before Android lets us
            // stop it. Drop the grant immediately. The late command below never opens it.
            pending = null
            val capture = active?.get() ?: return
            capture.finish(null)
            context.stopService(Intent(context, DesktopProjectionService::class.java))
        }

        /** Only the encoder waits. A late main-thread job cannot install an abandoned output. */
        fun surface(session: Long, surface: Surface?, width: Int, height: Int): Boolean {
            val output = Output(surface, width, height)
            val apply = Runnable {
                val capture = active?.get()
                if (capture == null || capture.session != session ||
                    surface != null && (output.ready.isDone || !AndroidDesktop.streaming(session)))
                    output.ready.complete(false)
                else capture.bind(output)
            }
            if (Looper.myLooper() == main.looper) apply.run()
            else {
                if (!main.post(apply)) return false
                try {
                    return output.ready.get(2, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    // Timed out waiting for a live display or its first bounds callback.
                }
            }
            if (output.ready.complete(false)) main.post { active?.get()?.abandon(output) }
            return output.ready.getNow(false)
        }
    }

    private var current: Capture? = null
    private val primaryDisplay by lazy {
        checkNotNull(getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
    }
    private val windows by lazy {
        if (Build.VERSION.SDK_INT >= 30) createDisplayContext(primaryDisplay)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
            .getSystemService(WindowManager::class.java)
        else null
    }

    @Suppress("DEPRECATION")
    private fun bounds(): Point {
        if (Build.VERSION.SDK_INT < 30) return Point().also { primaryDisplay.getRealSize(it) }
        val rect = checkNotNull(windows).maximumWindowMetrics.bounds
        return Point(rect.width(), rect.height())
    }

    private fun unlocked() = primaryDisplay.state == Display.STATE_ON &&
        getSystemService(PowerManager::class.java)?.isInteractive == true &&
        getSystemService(KeyguardManager::class.java)?.let { !it.isKeyguardLocked && !it.isDeviceLocked } == true

    override fun onBind(intent: Intent) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getStringExtra("token")
        val request = pending
        when {
            intent?.action == STOP -> current?.takeIf { it.token == token }?.finish("已停止屏幕共享")
            request != null && request.token == token -> {
                pending = null
                val capture = Capture(request.session, request.token)
                current = capture
                active = WeakReference(capture)
                try {
                    promote(request.token)
                    capture.begin(request)
                } catch (_: RuntimeException) {
                    capture.finish(FAILED)
                }
            }
            token != null && current == null && pending == null -> {
                runCatching { promote(token, cancelled = true) }
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
        if (current == null && pending == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        current?.finish("屏幕共享服务已停止")
        super.onDestroy()
    }

    private fun promote(token: String, cancelled: Boolean = false) {
        val manager = checkNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "屏幕共享", NotificationManager.IMPORTANCE_LOW))
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_inputlink)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
        if (cancelled) builder.setContentTitle("已取消屏幕共享")
        else {
            val stop = PendingIntent.getService(this, 0,
                Intent(this, DesktopProjectionService::class.java).setAction(STOP).putExtra("token", token),
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.setContentTitle("已允许本次屏幕共享")
                .setContentText("对方横屏操控时可看到屏幕和通知，点此停止共享。")
                .setContentIntent(stop)
                .addAction(Notification.Action.Builder(null, "停止共享", stop).build())
            if (Build.VERSION.SDK_INT >= 31)
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTICE, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTICE, builder.build())
    }

    private inner class Capture(val session: Long, val token: String) : MediaProjection.Callback() {
        private var projection: MediaProjection? = null
        private var virtual: VirtualDisplay? = null
        private var output: Output? = null
        private var confirmed: Point? = null
        private var visible = false
        private val off = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = finish(LOCKED)
        }
        private val guard = object : Runnable {
            override fun run() {
                if (current === this@Capture && valid()) main.postDelayed(this, 500)
            }
        }

        private fun valid(): Boolean {
            if (!AndroidDesktop.accepts(session)) finish("连接已失效，屏幕共享已停止")
            else if (!unlocked()) finish(LOCKED)
            return current === this
        }

        fun begin(request: Consent) {
            if (!valid()) return
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(off, filter, RECEIVER_NOT_EXPORTED)
            else registerReceiver(off, filter)
            val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
            val source = checkNotNull(manager.getMediaProjection(request.resultCode, request.data))
            projection = source
            source.registerCallback(this, main)
            val screen = bounds()
            // Consume the grant exactly once. A display without a surface has no output.
            virtual = checkNotNull(source.createVirtualDisplay("InputLink", screen.x, screen.y,
                resources.configuration.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, object : VirtualDisplay.Callback() {
                    override fun onStopped() = finish("系统已停止屏幕共享")
                }, main))
            main.postDelayed(guard, 500)
            AndroidDesktop.granted(session)
        }

        override fun onStop() = finish("系统已停止屏幕共享")

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (current !== this) return
            visible = isVisible
            if (!isVisible && output != null) finish(WRONG_REGION)
            else confirmOutput()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (current !== this) return
            val size = Point(width, height)
            val screen = bounds()
            if (size == screen) {
                confirmed = size
                confirmOutput()
            } else if (size != confirmed && !(width == screen.y && height == screen.x)) {
                finish(WRONG_REGION)
            }
        }

        private fun confirmOutput() {
            val next = output ?: return
            if (next.ready.isDone || !valid()) return
            if (!AndroidDesktop.streaming(session)) return detach()
            if (Build.VERSION.SDK_INT < 34 || visible && confirmed == bounds()) next.ready.complete(true)
        }

        private fun detach() {
            output?.ready?.complete(false)
            output = null
            virtual?.surface = null
        }

        fun bind(next: Output) {
            try {
                detach()
                val sink = next.surface
                if (sink == null) {
                    next.ready.complete(true)
                    return
                }
                if (!valid() || !AndroidDesktop.streaming(session) || !sink.isValid || next.ready.isDone) return
                val screen = bounds()
                if (!DesktopHeader.valid(0, 1, next.width, next.height, 5, screen.x, screen.y)) return
                val target = checkNotNull(virtual)
                target.resize(next.width, next.height, resources.configuration.densityDpi)
                output = next
                target.surface = sink
                // The system reports the captured region only after attaching the first surface.
                // Never let the encoder send that picture before the full-display check.
                confirmOutput()
            } catch (_: RuntimeException) {
                finish(FAILED)
            } finally {
                if (output !== next) next.ready.complete(false)
            }
        }

        fun abandon(next: Output) {
            if (output === next) finish("未能确认共享区域，请重新授权")
        }

        fun finish(reason: String?) {
            if (current !== this) return
            current = null
            if (active?.get() === this) active = null
            main.removeCallbacks(guard)
            runCatching { unregisterReceiver(off) }
            runCatching { detach() }
            runCatching { virtual?.release() }
            virtual = null
            runCatching { projection?.unregisterCallback(this) }
            runCatching { projection?.stop() }
            projection = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (reason != null) {
                stopSelf()
                AndroidDesktop.stopped(session, reason)
            }
        }
    }
}
