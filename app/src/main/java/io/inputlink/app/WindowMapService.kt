package io.inputlink.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors

/**
 * Optional, separately authorised service. Android requires the window-content
 * capability for getWindows(). Geometry alone needs no node access.
 */
class WindowMapService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private var observing = false
    private var pending = false
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var reader: AndroidWindowIcons? = null
    private var source = emptyList<LocalWindow>()
    private var decorated = emptyList<MouseWindow>()
    private var loading = false
    private var dirty = false
    private val refreshIcons = Runnable {
        dirty = true
        if (observing && reader != null) Link.reportWindows()
    }
    private val report = Runnable {
        pending = false
        if (observing) Link.reportWindows()
    }

    override fun onServiceConnected() = Link.attachLayout(this)

    internal fun watch(enabled: Boolean, icons: Boolean = false) {
        main.removeCallbacks(report)
        main.removeCallbacks(refreshIcons)
        pending = false
        val wantIcons = enabled && icons
        val changeFlags = enabled != observing || wantIcons != (reader != null)
        reader = null
        source = emptyList()
        decorated = emptyList()
        dirty = false
        if (changeFlags) {
            observing = false
            val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            val viewIds = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            try {
                val info = serviceInfo ?: return
                info.flags = if (enabled) info.flags or flag else info.flags and flag.inv()
                info.flags = if (wantIcons) info.flags or viewIds else info.flags and viewIds.inv()
                serviceInfo = info
                observing = enabled
            } catch (_: RuntimeException) {
                return
            }
        }
        if (wantIcons) reader = AndroidWindowIcons(this)
        if (observing) main.post(report)
    }

    // Never wait for a remote app's accessibility root on the input/gesture thread.
    // Coalesce changes and drop work for superseded grants or window sets.
    private fun decorate(next: List<LocalWindow>): List<MouseWindow> {
        val active = reader ?: return next.map { it.box }
        if (next != source) {
            val old = source.indices.associate { source[it].id to decorated[it] }
            source = next
            decorated = next.map { row ->
                val previous = old[row.id]
                when {
                    previous == null -> row.box
                    row.box.kind != "bar" -> row.box.copy(icon = previous.icon)
                    row.box == previous.copy(items = emptyList()) -> previous
                    else -> row.box
                }
            }
            dirty = true
        }
        if (!dirty || loading || next.isEmpty()) return decorated
        main.removeCallbacks(refreshIcons)
        dirty = false
        loading = true
        val current = decorated
        worker.execute {
            val loaded = try {
                if (reader === active) active.read(next, current) { reader === active } else null
            } catch (_: RuntimeException) { null }
            main.post {
                loading = false
                if (!observing || reader == null) return@post
                if (reader === active && source == next && loaded != null) decorated = loaded
                if (reader === active && source == next && (loaded == null || next.any { it.system && it.box.top > 0 }))
                    main.postDelayed(refreshIcons, 1500)
                Link.reportWindows()
            }
        }
        return decorated
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!observing || pending || event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        pending = main.postDelayed(report, 65)
    }

    @Suppress("DEPRECATION")
    internal fun snapshot(screen: MousePosition): List<MouseWindow> {
        if (!observing) return emptyList()
        return try {
            val list = windows
            try {
                val rect = Rect()
                val result = ArrayList<LocalWindow>()
                // Android returns the highest layer first. Paint in reverse order.
                for (window in list) {
                    val type = window.type
                    if (type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                        type != AccessibilityWindowInfo.TYPE_SYSTEM &&
                        type != AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) continue
                    window.getBoundsInScreen(rect)
                    val kind = if (type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive)
                        "active" else "window"
                    val box = MouseWindow(kind, rect.left, rect.top, rect.right, rect.bottom)
                        .clipped(screen) ?: continue
                    if (type == AccessibilityWindowInfo.TYPE_SYSTEM && !box.isEdgeBar(screen)) continue
                    val frame = if (type == AccessibilityWindowInfo.TYPE_APPLICATION) box else box.copy(kind = "bar")
                    result.add(LocalWindow(window.id, frame, type == AccessibilityWindowInfo.TYPE_SYSTEM))
                    if (result.size == MouseWindow.LIMIT) break
                }
                result.reverse()
                decorate(result)
            } finally {
                if (Build.VERSION.SDK_INT < 33) list.forEach { it.recycle() }
            }
        } catch (_: RuntimeException) {
            decorate(emptyList())
        }
    }

    override fun onInterrupt() {
        main.removeCallbacks(report)
        if (observing) main.post(report)
    }

    private fun detach() {
        watch(false)
        Link.detachLayout(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        worker.shutdownNow()
        super.onDestroy()
    }
}
