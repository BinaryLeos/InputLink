package io.inputlink.app

import java.nio.ByteBuffer
import java.util.Base64

/** Fixed-size, straight-alpha ARGB. No image codec or sender-controlled dimensions. */
internal class MouseIcon private constructor(private val bytes: ByteArray) {
    val key = LanWire.fingerprint(bytes)

    fun pixels() = IntArray(SIDE * SIDE).also { ByteBuffer.wrap(bytes).asIntBuffer().get(it) }
    fun encode(): String = Base64.getEncoder().encodeToString(bytes)

    override fun equals(other: Any?) = other is MouseIcon && key == other.key
    override fun hashCode() = key.hashCode()

    companion object {
        const val SIDE = 32
        private const val BYTES = SIDE * SIDE * 4

        fun fromPixels(pixels: IntArray): MouseIcon {
            require(pixels.size == SIDE * SIDE)
            val raw = ByteBuffer.allocate(BYTES)
            raw.asIntBuffer().put(pixels)
            return MouseIcon(raw.array())
        }

        fun decode(payload: String): MouseIcon? {
            if (payload.length != (BYTES + 2) / 3 * 4) return null
            val bytes = try {
                Base64.getDecoder().decode(payload)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (bytes.size != BYTES || Base64.getEncoder().encodeToString(bytes) != payload) return null
            return MouseIcon(bytes)
        }
    }
}

internal data class MouseBarItem(
    val left: Int, val top: Int, val right: Int, val bottom: Int, val icon: MouseIcon
) {
    fun inside(bar: MouseWindow) = bar.kind == "bar" && left >= bar.left && top >= bar.top &&
        left < right && top < bottom && right <= bar.right && bottom <= bar.bottom

    companion object { const val LIMIT = 64 }
}

/** Only the immediately previous, accepted layout can supply omitted icon bytes. */
internal fun List<MouseWindow>.icons(): Map<String, MouseIcon> = buildMap {
    for (box in this@icons) {
        box.icon?.let { put(it.key, it) }
        for (item in box.items) put(item.icon.key, item.icon)
    }
}

internal fun List<MouseWindow>.newIcons(previous: List<MouseWindow>): List<String> {
    val known = previous.icons()
    return icons().values.filterNot { it.key in known }.map { it.encode() }
}
