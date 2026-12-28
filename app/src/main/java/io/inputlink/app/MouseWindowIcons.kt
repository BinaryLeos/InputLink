package io.inputlink.app

internal data class MouseIconSpot(val icon: MouseIcon, val left: Float, val top: Float, val size: Float) {
    val right get() = left + size
    val bottom get() = top + size
}

internal fun MouseDesktop.iconSpots(index: Int, density: Float): List<MouseIconSpot> {
    val window = source[index]
    val box = layers[index]
    if (window.kind == "bar") return window.items.mapNotNull { item ->
        val button = map.projectButton(item)
        val size = minOf(22f * density, minOf(button.width, button.height) * .9f)
        if (size < 1f) null else MouseIconSpot(item.icon, (button.left + button.right - size) / 2,
            (button.top + button.bottom - size) / 2, size)
    }
    val icon = window.icon ?: return emptyList()
    val covered = layers.subList(index + 1, layers.size).filter {
        it.left < box.right && it.right > box.left && it.top < box.bottom && it.bottom > box.top
    }.sortedBy { it.left }
    val extent = minOf(box.width, box.height)
    val minimum = maxOf(6f, 5f * density)
    var size = (extent * .21f).coerceIn(10f * density, 20f * density).coerceAtLeast(minimum)
    while (true) {
        val margin = minOf(size * .2f, extent * .09f)
        val spot = nearestSpot(icon, box, covered, size, margin)
        if (spot != null) return listOf(spot)
        if (size == minimum) return emptyList()
        size = maxOf(size * .75f, minimum)
    }
}

// The closest available square starts at the top inset or just below an obstruction.
// At each such height, walk the higher windows from left to right to find the first gap.
private fun nearestSpot(icon: MouseIcon, box: MouseWindowBox, covered: List<MouseWindowBox>,
                        size: Float, margin: Float): MouseIconSpot? {
    val startX = box.left + margin
    val startY = box.top + margin
    val maxX = box.right - margin - size
    val maxY = box.bottom - margin - size
    if (startX > maxX || startY > maxY) return null
    var result: MouseIconSpot? = null
    var best = Float.POSITIVE_INFINITY
    val gap = margin / 2
    for (i in -1 until covered.size) {
        val y = if (i < 0) startY else covered[i].bottom + gap
        val dy = y - startY
        if (y < startY || y > maxY || dy * dy >= best) continue
        var x = startX
        for (other in covered) {
            if (other.left >= x + size + gap || x > maxX) break
            if (other.top < y + size + gap && other.bottom + gap > y) x = maxOf(x, other.right + gap)
        }
        if (x > maxX) continue
        val dx = x - startX
        val distance = dx * dx + dy * dy
        if (distance >= best) continue
        result = MouseIconSpot(icon, x, y, size)
        if (distance == 0f) return result
        best = distance
    }
    return result
}

/** Transparent pixels carry no visual weight. Give light glyphs a slate backing. */
internal fun mouseIconPlate(pixels: IntArray): Int {
    var weight = 0
    var brightness = 0L
    for (color in pixels) {
        val alpha = color ushr 24
        weight += alpha
        brightness += alpha * (3 * (color ushr 16 and 255) + 6 * (color ushr 8 and 255) + (color and 255))
    }
    return when {
        weight == 0 -> 0
        brightness > 1780L * weight && weight < 240 * pixels.size -> 0xff405a7b.toInt()
        else -> 0xfffcfdff.toInt()
    }
}

/** Share one decoded image between its windows and taskbar buttons, only while visible. */
internal class MouseIconPool<T : Any>(private val decode: (MouseIcon) -> T) {
    private var current = emptyMap<String, T>()

    fun prepare(layers: List<List<MouseIconSpot>>, reset: Boolean = false): Map<String, T> {
        val next = mutableMapOf<String, T>()
        for (spots in layers) for (spot in spots) {
            val icon = spot.icon
            next.getOrPut(icon.key) { if (reset) decode(icon) else current[icon.key] ?: decode(icon) }
        }
        current = next
        return next
    }
}
