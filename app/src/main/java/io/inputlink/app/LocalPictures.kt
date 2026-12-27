package io.inputlink.app

// Only bytes supplied by this phone. The transfer UUID identifies a particular
// insertion. A matching hash permits sharing memory, never sharing authority.
internal class LocalPictures<T : Any>(private val budget: Long, private val bytes: (T) -> Int) {
    private class Entry<T>(
        val value: T, val digest: String, val verified: Boolean, var ticket: PreviewTicket,
        var composer: String? = null, var slot: String? = null, var seen: Boolean = false,
        var sourceId: String? = null, var diskId: String = "", var confirmed: Boolean = false
    )
    private val items = LinkedHashMap<String, Entry<T>>(MAX_IMAGES, .75f, true)
    private var scope: Pair<String, String>? = null

    fun clear(keepField: Boolean = false) {
        if (keepField) items.values.removeAll { it.verified } else {
            scope = null
            items.clear()
        }
    }

    // Unconfirmed transfers and legacy hints never cross an ordinary blur.
    // Confirmed originals stay private to their own composer and foreground
    // subscription. Even identical pixels in a second editor grant no access.
    fun bind(peer: String?, field: String?) {
        val next = if (peer.isNullOrBlank() || field.isNullOrBlank()) null else peer to field
        if (next != scope) items.values.removeAll {
            !it.verified || !it.seen || peer != null && it.ticket.peer != peer
        }
        scope = next
    }

    fun add(ticket: PreviewTicket, id: String, image: T, digest: String, echo: Any?): Boolean {
        if (scope?.first != ticket.peer || !transferId.matches(id) || id in items ||
            !contentHash.matches(digest) || bytes(image).toLong() !in 1L..budget ||
            echo != null && (echo != digest || ticket.pinnedScope == null)) return false
        val value = items.values.firstOrNull { it.digest == digest }?.value ?: image
        items[id] = Entry(value, digest, echo != null, ticket)
        while (items.size > MAX_IMAGES || items.values.distinctBy { it.digest }.sumOf { bytes(it.value).toLong() } > budget)
            items.remove(items.keys.first())
        return true
    }

    fun oversized(ticket: PreviewTicket, id: String, image: T) =
        scope?.first == ticket.peer && id !in items && bytes(image) > budget

    // Apply withdrawals before any asynchronous thumbnail decode. An upload
    // is not attached until this exact UUID is present in an authorized row.
    fun frame(ticket: PreviewTicket, composer: String?, rows: List<PreviewSource>, partial: Boolean) {
        items.entries.removeAll { (id, item) ->
            if (item.ticket.peer != ticket.peer) return@removeAll true
            if (item.verified && item.seen && item.composer != composer) return@removeAll false
            if (item.verified && !item.seen && !item.ticket.sameTarget(ticket)) return@removeAll true
            if (item.verified && item.ticket.lease != ticket.lease) return@removeAll true
            val row = rows.firstOrNull { it.access.transfer == id }?.access
            if (item.sourceId != null || row?.sourceId != null) {
                // A matching upload receipt binds the phone's bytes once.
                // Later scans can omit the receipt and rebuild every button.
                // Only the authenticated source in this composer may reuse it.
                if (!item.verified || composer == null ||
                    row != null && row.contentSha256.isNotEmpty() && row.contentSha256 != item.digest)
                    return@removeAll true
                if (!item.seen) {
                    if (row?.sourceId.isNullOrEmpty() || row.contentSha256 != item.digest) return@removeAll false
                    item.sourceId = row.sourceId
                    item.composer = composer
                    item.seen = true
                }
                if (item.sourceId == null || !row?.sourceId.isNullOrEmpty() && row.sourceId != item.sourceId)
                    return@removeAll true
                val present = rows.filter { it.access.sourceId == item.sourceId }
                if (present.isEmpty()) return@removeAll !partial
                if (present.any {
                        it.access.contentSha256.isNotEmpty() && it.access.contentSha256 != item.digest ||
                        item.diskId.isNotEmpty() && it.access.diskId.isNotEmpty() && item.diskId != it.access.diskId
                    })
                    return@removeAll true
                item.ticket = ticket
                return@removeAll false
            }
            if (row == null) {
                if (!item.seen) return@removeAll false
                val replacement = rows.firstOrNull { item.slot != null && it.access.slotId == item.slot }
                // A transient repaint can suppress a verified echo. Keep
                // the reference hidden until the full binding reappears.
                return@removeAll if (replacement != null) replacement.access.transfer.isNotEmpty() else !partial
            }
            val slot = row.slotId.ifEmpty { null }
            // A provisional strip can expose the surviving transfer on a
            // recycled button, or only its legacy hint. Neither can bind
            // another slot or prove the original has disappeared. Keep the
            // existing binding hidden: lookup still requires its exact slot,
            // digest and ticket. A conflicting digest or replacement wins.
            if (partial && item.verified && item.seen && slot != null &&
                (row.contentSha256.isEmpty() || slot != item.slot && row.contentSha256 == item.digest) &&
                rows.none { it.access.slotId == item.slot && it.access.transfer.isNotEmpty() &&
                    it.access.transfer != id }) return@removeAll false
            if (item.verified && (row.contentSha256 != item.digest || composer == null || slot == null) ||
                !item.verified && row.contentSha256.isNotEmpty() ||
                item.seen && (slot != item.slot || item.composer != composer)) return@removeAll true
            item.slot = slot
            item.composer = composer
            item.seen = true
            item.ticket = ticket
            false
        }
    }

    fun observeMixed(hints: Collection<String>) {
        items.entries.removeAll { (id, item) ->
            if (item.verified) return@removeAll false
            if (id in hints) item.seen = true
            item.seen && id !in hints
        }
    }

    // Only a decoded row may confirm the upload. A later scan can supply
    // the missing disk key, without repeating the transfer fields. Never
    // infer a transfer from the order, the thumbnail or a conflicting key.
    fun save(ticket: PreviewTicket, composer: String, row: ImageAccess, disk: PictureArchive<T>) {
        if (row.sourceId.isNullOrEmpty() || row.diskConflict || ticket.peer != scope?.first) return
        for ((transfer, entry) in items) {
            if (!entry.verified || !entry.seen || entry.composer != composer || !entry.ticket.sameTarget(ticket) ||
                entry.sourceId != row.sourceId || row.transfer.isNotEmpty() && row.transfer != transfer ||
                row.contentSha256.isNotEmpty() && row.contentSha256 != entry.digest) continue
            if (row.transfer == transfer && row.contentSha256 == entry.digest) entry.confirmed = true
            if (!entry.confirmed || row.diskId.isEmpty()) continue
            if (entry.diskId.isNotEmpty() && entry.diskId != row.diskId) continue
            entry.diskId = row.diskId
            disk.sent(ticket.peer, row.diskId, entry.digest, transfer, entry.value)
            return
        }
    }

    fun lookup(ticket: PreviewTicket, composer: String?, row: ImageAccess?, inline: String? = null): T? {
        if (row?.sourceId != null) {
            if (!row.cacheable || inline != null || composer == null || ticket.peer != scope?.first) return null
            val id = items.entries.firstOrNull { (transfer, entry) ->
                (!row.diskConflict || row.transfer == transfer && row.contentSha256 == entry.digest) &&
                entry.verified && entry.seen && entry.sourceId == row.sourceId && entry.composer == composer &&
                    entry.ticket.sameTarget(ticket) && (row.contentSha256.isEmpty() || row.contentSha256 == entry.digest)
            }?.key ?: return null
            return items[id]?.value
        }
        val id = row?.transfer?.takeIf { it.isNotEmpty() } ?: inline ?: return null
        if (inline != null && id != inline) return null
        val entry = items[id] ?: return null
        if (entry.sourceId != null || ticket.peer != entry.ticket.peer || ticket.peer != scope?.first) return null
        if (!entry.verified) return entry.value.takeIf { row?.contentSha256.isNullOrEmpty() }
        if (row == null || !row.canPreview || inline != null || !entry.seen ||
            !entry.ticket.sameTarget(ticket) || entry.composer != composer ||
            entry.slot != row.slotId || entry.digest != row.contentSha256) return null
        return entry.value
    }

    fun forget(composer: String?, row: ImageAccess) {
        items.entries.removeAll { (id, item) ->
            if (row.sourceId != null || item.sourceId != null)
                !row.sourceId.isNullOrEmpty() && item.sourceId == row.sourceId && item.composer == composer
            else if (item.seen && item.slot != null)
                item.composer == composer && item.slot == row.slotId
            else id == row.transfer
        }
    }

    fun discard(id: String) { items.remove(id) }

    fun retainSlots(composer: String?, keep: (String?) -> Boolean) {
        items.values.removeAll { it.seen && it.sourceId == null && it.composer == composer && !keep(it.slot) }
    }

    fun park(ticket: PreviewTicket, composer: String): Boolean {
        items.values.removeAll { it.verified && (!it.seen || it.composer != composer || !it.ticket.sameTarget(ticket)) }
        return hasVerified()
    }

    fun hasVerified() = items.values.any { it.verified && it.seen }
    fun resume(ticket: PreviewTicket) {
        for (item in items.values) if (item.verified) item.ticket = ticket
    }
}
