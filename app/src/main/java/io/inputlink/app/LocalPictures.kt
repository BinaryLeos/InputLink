package io.inputlink.app

// Only caller-supplied pictures. Never cache a URI or resolve a picture by
// appearance, position or filename. A picker may renew the lease of the same
// authenticated device and field, which must still echo the exact transfer ID.
internal class LocalPictures<T : Any>(private val budget: Long, private val bytes: (T) -> Int) {
    private class Entry<T>(val value: T, val expires: Long)
    private val items = linkedMapOf<String, Entry<T>>()
    private var scope: Pair<String, String>? = null
    val nextExpiry get() = items.values.firstOrNull()?.expires
    operator fun get(id: String) = items[id]?.value
    fun expiry(id: String) = items[id]?.expires

    fun clear() {
        scope = null
        items.clear()
    }

    fun bind(peer: String?, field: String?) {
        val next = if (peer.isNullOrBlank() || field.isNullOrBlank()) null else peer to field
        if (next != scope) clear()
        scope = next
    }

    fun expire(now: Long) {
        items.values.removeAll { it.expires <= now }
    }

    fun add(id: String, image: T, now: Long) {
        if (scope == null || bytes(image) > budget) return
        expire(now)
        items.remove(id)
        items[id] = Entry(image, now + 180_000L)
        while (items.size > MAX_IMAGES || items.values.sumOf { bytes(it.value).toLong() } > budget)
            items.remove(items.keys.first())
    }
}
