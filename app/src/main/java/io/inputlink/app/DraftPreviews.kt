package io.inputlink.app

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64

internal const val MAX_IMAGES = 8
private const val MAX_IMAGE_BYTES = 128 * 1024
private const val MAX_TOTAL_BYTES = 512 * 1024
private const val MAX_PIXELS = 2_500_000

internal data class PreviewTicket(
    val lease: String, val id: String, val epoch: String, val revision: Long,
    val pinnedScope: String? = null, val peer: String = ""
) {
    fun matches(subscription: Any?, target: Any?, document: Any?, index: Any?): Boolean =
        subscription == lease && target == id && document == epoch && revision >= 0 &&
            (index == revision || index is Int && index.toLong() == revision)

    fun sameTarget(other: PreviewTicket?) = other != null && peer == other.peer &&
        lease == other.lease && id == other.id && pinnedScope == other.pinnedScope

    // A negotiated Codex strip is independent of the draft's caret and text.
    // Its scope changes whenever the receiver loses the verified composer.
    fun acceptsPreview(subscription: Any?, target: Any?, document: Any?, index: Any?,
                       pinned: Any?, scope: Any?): Boolean {
        if (pinnedScope == null)
            return (pinned == null || pinned == false) && scope == null && matches(subscription, target, document, index)
        return pinned == true && scope == pinnedScope && imageId.matches(pinnedScope) &&
            subscription == lease && target == id && document is String && document.length in 1..64 &&
            (index is Int && index >= 0 || index is Long && index >= 0)
    }

    fun acceptsDecoded(other: PreviewTicket?) = this == other || pinnedScope != null && sameTarget(other)
}

// Keep frame contents out of toString(), diagnostics and persistent storage.
internal data class ImageAccess(
    val id: String = "", val canRemove: Boolean = false, val canPreview: Boolean = false,
    val transfer: String = ""
) {
    fun allows(remove: Boolean, pinned: Boolean) =
        id.isNotEmpty() && if (remove) pinned && canRemove else canPreview
}

internal class PreviewSource(val position: Int, val data: String, val access: ImageAccess = ImageAccess())

private val imageId = Regex("[0-9a-f]{32}")
private val transferId = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

internal fun pinnedScope(value: Any?, mixed: Boolean): String? =
    (value as? String)?.takeIf { !mixed && imageId.matches(it) }

internal fun JSONObject.previewSources(): List<PreviewSource>? {
    val rows = optJSONArray("images") ?: return null
    if (rows.length() > MAX_IMAGES) return null
    return List(rows.length()) { index ->
        val item = rows.optJSONObject(index) ?: return null
        val pos = item.opt("pos") as? Int ?: return null
        val access = ImageAccess(item.opt("imageId") as? String ?: "",
            pos == -1 && item.opt("canRemove") == true, item.opt("canPreview") == true,
            item.opt("transfer") as? String ?: "")
        PreviewSource(pos, item.opt("data") as? String ?: return null, access)
    }
}

private fun validSources(rows: List<PreviewSource>, text: String, mixed: Boolean): Boolean {
    if (rows.size > MAX_IMAGES) return false
    val positions = mutableSetOf<Int>()
    val ids = mutableSetOf<String>()
    val transfers = mutableSetOf<String>()
    var bytes = 0
    for (row in rows) {
        val access = row.access
        if (access.id.isNotEmpty() && (!imageId.matches(access.id) || !ids.add(access.id))) return false
        if (access.transfer.isNotEmpty() &&
            (!transferId.matches(access.transfer) || !transfers.add(access.transfer))) return false
        if (mixed) {
            if (text.getOrNull(row.position) != PICTURE || !positions.add(row.position)) return false
        } else if (row.position != -1) return false
        val data = row.data
        if (data.length % 4 != 0) return false
        val size = data.length / 4 * 3 - when {
            data.endsWith("==") -> 2
            data.endsWith("=") -> 1
            else -> 0
        }
        if (size !in 5..MAX_IMAGE_BYTES) return false
        bytes += size
        if (bytes > MAX_TOTAL_BYTES) return false
    }
    return true
}

internal fun previewPixels(width: Int, height: Int, remaining: Int): Int {
    require(width in 1..768 && height in 1..768 && width * height <= remaining)
    return width * height
}

internal class PreviewImage<T>(val bitmap: T, val width: Int, val height: Int)

internal fun decodePreview(bytes: ByteArray, remaining: Int): PreviewImage<Bitmap> {
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        require(info.mimeType == "image/jpeg" && !info.isAnimated)
        previewPixels(info.size.width, info.size.height, remaining)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    return PreviewImage(bitmap, bitmap.width, bitmap.height)
}

// Main-thread state. One decode may run and only the latest snapshot can wait.
// The decoding thread never touches the editor, connection or current draft.
internal class DraftPreviews<T : Any>(
    private val current: () -> PreviewTicket?,
    private val submit: (() -> Unit) -> Unit,
    private val post: (() -> Unit) -> Unit,
    private val decode: (ByteArray, Int) -> PreviewImage<T>,
    private val changed: () -> Unit,
    private val detailBudget: Long = 0,
    private val bytes: (T) -> Int = { 0 }
) {
    private class Item<T>(val pos: Int, val data: String, val image: PreviewImage<T>, val access: ImageAccess)
    private class Job(val stamp: Long, val ticket: PreviewTicket, val rows: List<PreviewSource>) {
        fun matches(next: PreviewTicket, sources: List<PreviewSource>) =
            ticket.acceptsDecoded(next) && rows.size == sources.size && rows.indices.all {
                rows[it].position == sources[it].position && rows[it].data == sources[it].data &&
                    rows[it].access == sources[it].access
            }
    }
    private class Detail<T>(val ticket: PreviewTicket, val thumbnail: PreviewImage<T>, val transfer: String,
                            var bitmap: T?, val cost: Int, val jpeg: ByteArray?) {
        // A temporary loss of the desktop viewer button does not replace
        // the picture. Still require permission when opening the cache.
        fun matches(item: Item<T>) = item.image === thumbnail && item.access.transfer == transfer
        val size get() = (jpeg?.size ?: 0).toLong() + if (bitmap == null) 0 else cost
    }
    // Only explicitly opened desktop details live here. Never key by position,
    // filename or visual similarity, and never recycle bitmaps owned by a View.
    private val details = LinkedHashMap<String, Detail<T>>(MAX_IMAGES, .75f, true)
    private var items = emptyList<Item<T>>()
        set(value) {
            field = value
            details.entries.removeAll { (id, detail) ->
                value.none { it.access.id == id && detail.matches(it) }
            }
        }
    private var running: Job? = null
    private var pending: Job? = null
    @Volatile private var stamp = 0L

    val pinned get() = items.filter { it.pos == -1 }.map { it.image.bitmap }
    fun inline(position: Int): T? = items.firstOrNull { it.pos >= 0 && it.pos == position }?.image?.bitmap
    private fun item(position: Int?, index: Int): Item<T>? {
        if (position == null) return items.getOrNull(index)?.takeIf { it.pos == -1 }
        return items.firstOrNull { it.pos >= 0 && it.pos == position }
    }

    fun access(position: Int?, index: Int): ImageAccess? = item(position, index)?.access

    fun remember(op: ImageRequest, bitmap: T, jpeg: ByteArray? = null) {
        val source = item(op.position, op.index) ?: return
        if (op.remove || !op.valid(current(), source.access)) return
        val cost = bytes(bitmap)
        if (cost <= 0 || (jpeg?.size ?: cost) > detailBudget) return
        details[op.imageId] = Detail(op.ticket, source.image, source.access.transfer, bitmap, cost, jpeg)
        // Keep the validated wire JPEG when two large decoded images would
        // evict each other. Shed cold bitmaps before dropping any JPEG.
        var total = details.values.sumOf { it.size }
        for (detail in details.values) {
            if (total <= detailBudget) break
            if (detail.jpeg != null && detail.bitmap != null) {
                detail.bitmap = null
                total -= detail.cost
            }
        }
        while (details.size > MAX_IMAGES || details.values.sumOf { it.size } > detailBudget)
            details.remove(details.keys.first())
    }

    private fun cached(position: Int?, index: Int): Detail<T>? {
        val source = item(position, index) ?: return null
        if (!source.access.canPreview) return null
        val found = details[source.access.id] ?: return null
        return found.takeIf { it.ticket.sameTarget(current()) && it.matches(source) }
    }

    fun detail(position: Int?, index: Int) = cached(position, index)?.bitmap
    fun encoded(position: Int?, index: Int) = cached(position, index)?.jpeg
    fun trimBitmaps() {
        for (detail in details.values) if (detail.jpeg != null) detail.bitmap = null
    }

    fun forgetDetail(id: String) { details.remove(id) }
    fun clearDetails() = details.clear()

    // The connection owner clears everything on a target/lease change. Within
    // one target a selection change can renew the epoch. Never carry pixels
    // across a different text or a reassigned object at the same UTF-16 offset.
    fun canKeep(before: Mirror?, after: Mirror, renewed: Boolean,
                previous: MixedDraft?, next: MixedDraft?): Boolean {
        if (before?.text != after.text || renewed && before == after || (previous == null) != (next == null))
            return false
        if (next == null) return true
        return next.objects.all { (position, id) ->
            val old = previous?.objects?.get(position)
            val shown = access(position, -1)?.transfer
            (old == null || old == id) && (shown.isNullOrEmpty() || shown == id)
        }
    }

    private fun invalidate() {
        stamp++
        pending = null
    }

    fun clear() {
        invalidate()
        items = emptyList()
    }

    fun after(patch: Patch) {
        // Typing in the editor cannot change a scoped pinned strip. Canceling
        // here would starve its decoder while the user keeps typing.
        if (current()?.pinnedScope != null) return
        invalidate()
        if (items.isEmpty() || patch.start == patch.end && patch.text.isEmpty()) return
        val shift = patch.text.length - (patch.end - patch.start)
        items = items.mapNotNull {
            when {
                it.pos < patch.start -> it // Includes pinned images, outside the text.
                it.pos < patch.end -> null
                else -> Item(it.pos + shift, it.data, it.image, it.access)
            }
        }
    }

    fun receive(ticket: PreviewTicket, text: String, mixed: Boolean, rows: List<PreviewSource>?) {
        if (ticket != current() || ticket.pinnedScope != null && mixed) return
        if (rows.isNullOrEmpty() || !validSources(rows, text, mixed)) {
            invalidate()
            if (items.isNotEmpty()) {
                items = emptyList()
                changed()
            }
            return
        }
        val latest = pending ?: running
        if (latest?.stamp == stamp && latest.matches(ticket, rows)) return
        invalidate()
        if (rows.size == items.size && rows.indices.all {
                rows[it].position == items[it].pos && rows[it].data == items[it].data &&
                    rows[it].access == items[it].access
            }) return
        val job = Job(stamp, ticket, rows)
        if (running != null) pending = job else start(job)
    }

    private fun start(job: Job) {
        running = job
        val previous = items
        submit {
            val next = runCatching { load(job, previous) }.getOrDefault(emptyList())
            post {
                running = null
                if (job.stamp == stamp && job.ticket.acceptsDecoded(current())) {
                    items = next
                    changed()
                }
                pending?.let {
                    pending = null
                    if (it.ticket.acceptsDecoded(current())) start(it)
                }
            }
        }
    }

    private fun load(job: Job, previous: List<Item<T>>): List<Item<T>> {
        var remaining = MAX_PIXELS
        val result = ArrayList<Item<T>>(job.rows.size)
        for (row in job.rows) {
            if (stamp != job.stamp) return emptyList()
            val cached = previous.firstOrNull { it.data == row.data } ?: result.firstOrNull { it.data == row.data }
            val image = cached?.image ?: run {
                val bytes = Base64.getDecoder().decode(row.data)
                require(bytes.size in 5..MAX_IMAGE_BYTES && Base64.getEncoder().encodeToString(bytes) == row.data)
                require(bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() &&
                    bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte())
                decode(bytes, remaining)
            }
            remaining -= previewPixels(image.width, image.height, remaining)
            result.add(Item(row.position, row.data, image, row.access))
        }
        return result
    }
}
