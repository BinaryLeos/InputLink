package io.inputlink.app

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.roundToInt

/** The service has no window tree access. Window identity stays on this device. */
class MouseReceiver : AccessibilityService() {
    private val manager by lazy { getSystemService(WindowManager::class.java)!! }
    private val touch by lazy { MouseTouch(this) }
    private val cursor by lazy { Cursor(this) }
    private val size = Point()
    private var params: WindowManager.LayoutParams? = null
    private val foreground by lazy { MouseForeground(packageName) }
    private var connected = false
    private var selected = false
    private var px = -1
    private var py = -1
    internal val position: MousePosition?
        get() = if (params == null) null else MousePosition(size.x, size.y, px, py)

    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF || intent.action == Intent.ACTION_INPUT_METHOD_CHANGED)
                foreground.clear()
            checkKeyboard()
            Link.refreshMouse(interrupt = true)
        }
    }

    private fun checkKeyboard() {
        selected = Settings.Secure.getString(contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith("$packageName/") == true
    }

    override fun onServiceConnected() {
        if (connected) return
        connected = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_INPUT_METHOD_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(changes, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(changes, filter)
        checkKeyboard()
        Link.attachMouse(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!connected || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val app = event.packageName?.toString().orEmpty()
        val imeClass = if (app == packageName) Link.imeWindowClass else null
        val sourceClass = if (imeClass != null) event.className?.toString() else null
        if (!foreground.window(app, event.windowId, sourceClass, imeClass)) return
        checkKeyboard()
        Link.refreshMouse(interrupt = true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!connected) return
        deactivate()
        size.set(0, 0)
        Link.refreshMouse(interrupt = true)
    }

    override fun onInterrupt() {
        foreground.clear()
        Link.refreshMouse(interrupt = true)
    }

    private fun detach() {
        if (!connected) return
        connected = false
        unregisterReceiver(changes)
        Link.detachMouse(this)
        foreground.clear()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    @SuppressLint("RtlHardcoded") // Touch coordinates always start at the physical top left.
    @Suppress("DEPRECATION") // Android 9 and 10 have no WindowMetrics.
    internal fun activate(imeVisible: Boolean): Boolean {
        if (!connected || !selected || !foreground.allowsMouse(imeVisible) ||
            getSystemService(PowerManager::class.java)?.isInteractive != true ||
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return false
        if (params != null) return true
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = manager.maximumWindowMetrics.bounds
            size.set(bounds.width(), bounds.height())
        } else manager.defaultDisplay.getRealSize(size)
        if (size.x < 2 || size.y < 2) return false
        if (px !in 0 until size.x || py !in 0 until size.y) {
            px = size.x / 2
            py = size.y / 2
        }
        val side = (36 * resources.displayMetrics.density).roundToInt()
        val layout = WindowManager.LayoutParams(side, side,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        }
        placeCursor(layout)
        return try {
            manager.addView(cursor, layout)
            params = layout
            true
        } catch (_: RuntimeException) { false }
    }

    private fun placeCursor(layout: WindowManager.LayoutParams) {
        // Turn the arrow inward at the far edges, keeping the hot pixel fixed.
        val tip = (2 * resources.displayMetrics.density).roundToInt()
        val flipX = px + layout.width - tip > size.x
        val flipY = py + layout.height - tip > size.y
        cursor.scaleX = if (flipX) -1f else 1f
        cursor.scaleY = if (flipY) -1f else 1f
        layout.x = px - if (flipX) layout.width - 1 - tip else tip
        layout.y = py - if (flipY) layout.height - 1 - tip else tip
    }

    internal fun cancel() {
        touch.cancel()
        cursor.isPressed = false
    }

    internal fun deactivate() {
        if (params == null) return
        params = null
        cancel()
        runCatching { manager.removeViewImmediate(cursor) }
    }

    internal fun applyMouse(kind: String, dx: Int, dy: Int) {
        val layout = params ?: return
        if (kind == "move" || kind == "position") {
            px = (if (kind == "position") dx else px + dx).coerceIn(0, size.x - 1)
            py = (if (kind == "position") dy else py + dy).coerceIn(0, size.y - 1)
            placeCursor(layout)
            try {
                manager.updateViewLayout(cursor, layout)
            } catch (_: RuntimeException) {
                onInterrupt()
                return
            }
            // Absolute positioning only moves our overlay. Never inject a touch.
            if (kind == "position") return
        }
        if (kind.endsWith("Down")) cursor.isPressed = true
        if (kind.endsWith("Up") || kind == "release") cursor.isPressed = false
        touch.accept(kind, px, py, if (kind == "wheel") dy else 0, size.x, size.y)
    }

    private class Cursor(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
        private val arrow = Path().apply {
            moveTo(2f, 2f)
            lineTo(24f, 17f)
            lineTo(15f, 18f)
            lineTo(21f, 29f)
            lineTo(16f, 32f)
            lineTo(10f, 21f)
            lineTo(3f, 28f)
            close()
        }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            canvas.scale(d, d)
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.5f
            canvas.drawPath(arrow, paint)
            paint.style = Paint.Style.FILL
            paint.color = if (isPressed) 0xff007868.toInt() else 0xff1055bf.toInt()
            canvas.drawPath(arrow, paint)
        }
    }
}
