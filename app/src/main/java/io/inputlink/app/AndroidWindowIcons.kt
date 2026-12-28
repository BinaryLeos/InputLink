package io.inputlink.app

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Local matching data. Window IDs, package names and launcher labels never enter the wire model. */
internal data class LocalWindow(val id: Int, val box: MouseWindow, val system: Boolean)

@Suppress("DEPRECATION")
internal class AndroidWindowIcons(private val service: WindowMapService) {
    private val packages = service.packageManager
    private val home by lazy {
        packages.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }
    // Resolve only unambiguous launcher shortcuts. Never query all installed packages.
    private val shortcuts by lazy {
        packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .groupBy { it.loadLabel(packages).toString() }
    }
    private val cache = android.util.LruCache<String, MouseIcon>(48)

    private fun icon(key: String, load: () -> Drawable): MouseIcon {
        cache.get(key)?.let { return it }
        val side = MouseIcon.SIDE
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        try {
            val drawable = load().mutate()
            val w = drawable.intrinsicWidth.coerceAtLeast(1)
            val h = drawable.intrinsicHeight.coerceAtLeast(1)
            val scale = side.toFloat() / maxOf(w, h)
            val dx = (side - (w * scale).toInt()) / 2
            val dy = (side - (h * scale).toInt()) / 2
            drawable.setBounds(dx, dy, side - dx, side - dy)
            drawable.draw(Canvas(bitmap))
            val pixels = IntArray(side * side)
            bitmap.getPixels(pixels, 0, side, 0, 0, side, side)
            return MouseIcon.fromPixels(pixels).also { cache.put(key, it) }
        } finally {
            bitmap.recycle()
        }
    }

    private inline fun <T> AccessibilityNodeInfo.useNode(block: (AccessibilityNodeInfo) -> T): T =
        try { block(this) } finally { if (Build.VERSION.SDK_INT < 33) recycle() }

    // Only the default launcher's actual taskbar, never arbitrary app buttons or notification areas.
    private fun taskbar(root: AccessibilityNodeInfo, owner: String, box: MouseWindow,
                        limit: Int, live: () -> Boolean): List<MouseBarItem> {
        if (owner != home || limit == 0 || !live()) return emptyList()
        val bars = root.findAccessibilityNodeInfosByViewId("$owner:id/taskbar_view")
        try {
            val bar = bars.singleOrNull()?.takeIf { it.isVisibleToUser } ?: return emptyList()
            val result = ArrayList<MouseBarItem>()
            for (i in 0 until minOf(bar.childCount, MouseBarItem.LIMIT + 8)) {
                if (!live() || result.size == limit) break
                bar.getChild(i)?.useNode { button ->
                    if (!button.isVisibleToUser || !button.isClickable || !button.isLongClickable ||
                        button.packageName?.toString() != owner || button.className != "android.widget.TextView")
                        return@useNode
                    val bounds = Rect().also { button.getBoundsInScreen(it) }
                    if (bounds.isEmpty || bounds.left < box.left || bounds.right > box.right ||
                        bounds.top < box.top || bounds.bottom > box.bottom) return@useNode
                    val description = button.contentDescription?.toString() ?: return@useNode
                    val app = shortcuts[description]?.singleOrNull() ?: return@useNode
                    if (!live()) return@useNode
                    val image = icon(app.activityInfo.packageName + "/" + app.activityInfo.name) {
                        app.loadIcon(packages)
                    }
                    result.add(MouseBarItem(bounds.left, bounds.top, bounds.right, bounds.bottom, image))
                }
            }
            return result
        } finally {
            if (Build.VERSION.SDK_INT < 33) bars.forEach { it.recycle() }
        }
    }

    fun read(local: List<LocalWindow>, current: List<MouseWindow>, live: () -> Boolean): List<MouseWindow> {
        val list = service.windows
        try {
            val byId = list.associateBy { it.id }
            var remaining = MouseBarItem.LIMIT
            return local.mapIndexed { index, row ->
                val box = row.box
                // A taskbar refresh doesn't require another query to an unchanged app.
                if (current[index].icon != null) return@mapIndexed current[index]
                if (!live() || box.kind == "bar" && !row.system) return@mapIndexed box
                val window = byId[row.id] ?: return@mapIndexed box
                try {
                    val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                    root?.useNode { node ->
                        val owner = node.packageName?.toString() ?: return@useNode box
                        if (!live() || node.windowId != row.id) return@useNode box
                        when {
                            row.system -> {
                                val items = taskbar(node, owner, box, remaining, live)
                                remaining -= items.size
                                box.copy(items = items)
                            }
                            mouseAppAllowed(owner, service.packageName) ->
                                box.copy(icon = icon(owner) { packages.getApplicationIcon(owner) })
                            else -> box
                        }
                    } ?: box
                } catch (_: PackageManager.NameNotFoundException) {
                    box
                } catch (_: RuntimeException) {
                    box
                }
            }
        } finally {
            if (Build.VERSION.SDK_INT < 33) list.forEach { it.recycle() }
        }
    }
}
