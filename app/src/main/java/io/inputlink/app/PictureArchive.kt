package io.inputlink.app

// Main-thread index for this app run, shared by successive editor sessions.
// The serial worker owns the encrypted files. Neither a transient strip nor
// any lease/slot/action ID is an index into those files.
internal class PictureArchive<T : Any>(
    open: () -> PictureStore,
    private val io: (() -> Unit) -> Unit,
    private val post: (() -> Unit) -> Unit,
    private val encode: (T) -> ByteArray,
    private val decode: (PictureStore.Payload) -> T?
) {
    private val files by lazy(LazyThreadSafetyMode.NONE) { open() }
    private data class Key(val peer: String, val id: String)
    private class Saved(val original: Boolean, val digest: String)
    private val entries = mutableMapOf<Key, Saved>()
    private val blocked = mutableSetOf<Key>()

    init { clear() }

    fun clear() {
        entries.clear()
        blocked.clear()
        io { runCatching { files.clear() } }
    }

    fun forget(peer: String) {
        entries.keys.removeAll { it.peer == peer }
        blocked.removeAll { it.peer == peer }
        io { runCatching { files.forget(peer) } }
    }

    private fun block(key: Key) {
        if (!blocked.add(key)) return
        entries.remove(key)
        io { runCatching { files.block(key.peer, key.id) } }
    }

    fun blocked(peer: String, id: String) = id.isNotEmpty() && Key(peer, id) in blocked

    fun available(peer: String, access: ImageAccess) = key(peer, access)?.let(entries::containsKey) == true

    // Observe even when no viewer is open. Remember ambiguous truncated
    // sources across new connections, until exit or explicitly unpairing.
    fun observe(peer: String, rows: List<PreviewSource>) {
        if (!contentHash.matches(peer)) return
        val sources = mutableMapOf<String, String>()
        for (row in rows) {
            val a = row.access
            if (a.diskId.isEmpty()) continue
            val key = Key(peer, a.diskId)
            val previous = sources.put(key.id, a.sourceId ?: continue)
            if (a.diskConflict || previous != null && previous != a.sourceId ||
                conflicts(key, a.contentSha256)) block(key)
        }
    }

    private fun conflicts(key: Key, digest: String): Boolean {
        val saved = entries[key]?.digest ?: return false
        return saved.isNotEmpty() && digest.isNotEmpty() && saved != digest
    }

    private fun key(peer: String, access: ImageAccess): Key? {
        if (!contentHash.matches(peer) || access.sourceId.isNullOrEmpty() ||
            !contentHash.matches(access.diskId) || access.diskConflict) return null
        val key = Key(peer, access.diskId)
        if (conflicts(key, access.contentSha256)) block(key)
        return key.takeUnless { it in blocked }
    }

    // A validated paste receipt can precede the first visible strip, or
    // describe a card currently clipped by the desktop. Only stage pixels.
    // Restore still requires a fresh source and action on the visible strip.
    fun sent(peer: String, diskId: String, digest: String, transfer: String, image: T) {
        if (!contentHash.matches(peer) || !contentHash.matches(diskId) ||
            !contentHash.matches(digest) || !transferId.matches(transfer)) return
        val key = Key(peer, diskId)
        if (conflicts(key, digest)) block(key)
        if (key !in blocked) save(key, digest, true) { encode(image) }
    }

    fun upload(peer: String, a: ImageAccess, image: T) {
        if (!a.sourceId.isNullOrEmpty() && !a.diskConflict)
            sent(peer, a.diskId, a.contentSha256, a.transfer, image)
    }

    fun desktop(peer: String, a: ImageAccess, jpeg: ByteArray) {
        save(key(peer, a) ?: return, a.contentSha256, false) { jpeg }
    }

    private fun save(key: Key, digest: String, original: Boolean, bytes: () -> ByteArray) {
        val prior = entries[key]
        if (prior != null && (prior.original || !original)) return
        val token = Saved(original, digest)
        // Publish a pending entry immediately. A rapid reconnect queues its
        // read behind this write, without a second desktop viewer request.
        entries[key] = token
        io {
            val saved = runCatching {
                files.write(key.peer, key.id, PictureStore.Payload(bytes(), original, token.digest))
            }.getOrDefault(false)
            if (!saved) post {
                if (entries[key] === token) {
                    if (prior != null) entries[key] = prior else entries.remove(key)
                }
            }
        }
    }

    fun restore(peer: String, a: ImageAccess, done: (T?) -> Unit): Boolean {
        val key = key(peer, a) ?: return false
        val token = entries[key] ?: return false
        io {
            var lost = false
            val result = runCatching {
                val data = files.read(peer, key.id)
                lost = data == null && !files.has(peer, key.id)
                data?.takeIf {
                    it.original == token.original && it.digest == token.digest
                }?.let(decode)
            }.getOrNull()
            post {
                // Losing one read to transient I/O or decoder pressure must
                // not hide an otherwise authenticated file on the next open.
                val current = entries[key] === token
                if (current && lost) entries.remove(key)
                done(result.takeIf { current })
            }
        }
        return true
    }
}
