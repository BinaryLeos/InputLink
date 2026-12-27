package io.inputlink.app

// The desktop sends a bounded slice of verified images and the size of the
// whole strip. Missing cells can only request scrolling, never a view/removal.
internal data class StripSlot(val id: String, val total: Int, val index: Int) {
    override fun toString() = "StripSlot"
}

internal class StripPage private constructor(val id: String, val total: Int, val indices: List<Int>) {
    fun slot(i: Int) = StripSlot(id, total, indices[i])
    fun row(index: Int) = indices.indexOf(index)
    fun canRequest(slot: StripSlot) = slot.id == id && slot.total == total &&
        slot.index in 0 until total && slot.index !in indices

    // A fling can overshoot and spring back. Its last pixel of motion is
    // frequently in the opposite direction to the actual gesture.
    fun afterDrag(start: Int, end: Int, width: Int, stride: Int): StripSlot? {
        if (stride <= 0 || width <= 0) return null
        val limit = (total * stride - width).coerceAtLeast(0)
        val x = end.coerceIn(0, limit)
        val origin = start.coerceIn(0, limit)
        if (x == origin) return null
        val first = (x + stride / 2) / stride
        val last = (x + width - stride / 2) / stride
        return missing(first, last, x > origin)
    }

    // Only fetch a missing card in the direction of the gesture. Never fill
    // both ends on each refresh: a narrow PC could keep flipping pages.
    fun missing(first: Int, last: Int, right: Boolean): StripSlot? {
        val range = first.coerceAtLeast(0)..last.coerceAtMost(total - 1)
        val index = if (right) range.lastOrNull { it !in indices }
            else range.firstOrNull { it !in indices }
        return index?.let { StripSlot(id, total, it) }
    }

    companion object {
        private val token = Regex("[0-9a-f]{32}")
        fun parse(id: Any?, total: Any?, indices: List<Any?>): StripPage? {
            if (id !is String || !token.matches(id) || total !is Int || total !in 0..64 ||
                indices.size > MAX_IMAGES || indices.size > total) return null
            val positions = indices.map { it as? Int ?: return null }
            if (positions.any { it !in 0 until total } || positions.zipWithNext().any { (a, b) -> a >= b })
                return null
            return StripPage(id, total, positions)
        }
    }
}

// Only the matching, completed image transfer gets a provisional disk entry.
// An unrelated fileResult or a recycled position never grants display access.
internal fun sentPictureId(marked: Boolean, transfer: String, digest: String, echo: Any?, key: Any?): String? =
    (key as? String)?.takeIf {
        marked && transferId.matches(transfer) && digest == echo && contentHash.matches(digest) && contentHash.matches(it)
    }
