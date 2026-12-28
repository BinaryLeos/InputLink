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

/**
 * Optional, separately authorised service. Android requires the window-content
 * capability for getWindows(). Never request a node, title or screenshot.
 */
class WindowMapService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private var observing = false
    private var pending = false
    private val report = Runnable {
        pending = false
        if (observing) Link.reportWindows()
    }

    override fun onServiceConnected() = Link.attachLayout(this)

    internal fun watch(enabled: Boolean) {
        main.removeCallbacks(report)
        pending = false
        if (enabled != observing) {
            observing = false
            val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            try {
                val info = serviceInfo ?: return
                info.flags = if (enabled) info.flags or flag else info.flags and flag.inv()
                serviceInfo = info
                observing = enabled
            } catch (_: RuntimeException) {
                return
            }
        }
        if (observing) main.post(report)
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
                val result = ArrayList<MouseWindow>()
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
                    result.add(if (type == AccessibilityWindowInfo.TYPE_APPLICATION) box else box.copy(kind = "bar"))
                    if (result.size == MouseWindow.LIMIT) break
                }
                result.reverse()
                result
            } finally {
                if (Build.VERSION.SDK_INT < 33) list.forEach { it.recycle() }
            }
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    override fun onInterrupt() {
        main.removeCallbacks(report)
        if (observing) main.post(report)
    }

    private fun detach() {
        observing = false
        main.removeCallbacks(report)
        Link.detachLayout(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }
}
