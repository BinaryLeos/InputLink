package io.inputlink.app

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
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

// Keep the action ticket, source metadata and draft out of storage and diagnostics.
internal data class ImageAccess(
    val id: String = "", val canRemove: Boolean = false, val canPreview: Boolean = false,
    val transfer: String = "", val detailId: String = "", val slotId: String = "",
    val renderId: String = "", val contentSha256: String = "",
    // null: legacy receiver. Empty: a source-aware receiver could not
    // identify this occurrence. Never fall back to a recycled button.
    val sourceId: String? = null,
    val diskId: String = "", val diskConflict: Boolean = false,
    val strip: StripSlot? = null
) {
    override fun toString() = "ImageAccess"
    val cacheId get() = sourceId ?: renderId.ifEmpty { detailId.ifEmpty { id } }
    val cacheable get() = sourceId != ""
    fun compatibleSource(other: ImageAccess) =
        sourceId == other.sourceId && diskId == other.diskId && diskConflict == other.diskConflict &&
        (!diskConflict || id == other.id) && (cacheable || this === other) &&
        (other.transfer.isEmpty() || transfer.isEmpty() || transfer == other.transfer) &&
        (contentSha256.isEmpty() || other.contentSha256.isEmpty() || contentSha256 == other.contentSha256)
    fun sameRender(other: ImageAccess, sharedSource: Boolean = false) = compatibleSource(other) &&
        (!sharedSource || id == other.id) &&
        (sourceId != null || renderId.isNotEmpty() && other.renderId == renderId &&
            slotId.isNotEmpty() && slotId == other.slotId && canPreview && other.canPreview)

    fun allows(remove: Boolean, pinned: Boolean) =
        cacheable && id.isNotEmpty() && if (remove) pinned && canRemove else canPreview
}

internal class PreviewSource(val position: Int, val data: String, val access: ImageAccess = ImageAccess())

private val imageId = Regex("[0-9a-f]{32}")
internal val transferId = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
internal val contentHash = Regex("[0-9a-f]{64}")

internal fun pinnedScope(value: Any?, mixed: Boolean): String? =
    (value as? String)?.takeIf { !mixed && imageId.matches(it) }

internal fun JSONObject.previewSources(): List<PreviewSource>? {
    val identity = opt("sourceIdentity")
    val disk = opt("diskCache")
    if (disk != null && (disk !is Boolean || disk && identity != true)) return null
    if (identity != null && (identity !is Boolean || identity && (opt("pinned") != true ||
            opt("composerId") !is String))) return null
    val rows = optJSONArray("images") ?: return null
    if (rows.length() > MAX_IMAGES) return null
    val page = if (opt("pinnedStrip") == true && disk == true) {
        StripPage.parse(opt("stripId"), opt("pinnedTotal"),
            List(rows.length()) { rows.optJSONObject(it)?.opt("stripIndex") }) ?: return null
    } else {
        if (has("stripId") || has("pinnedTotal") || has("pinnedStrip") && opt("pinnedStrip") != false) return null
        null
    }
    return List(rows.length()) { index ->
        val item = rows.optJSONObject(index) ?: return null
        val pos = item.opt("pos") as? Int ?: return null
        if (page == null && item.has("stripIndex") || page != null && pos != -1) return null
        val sourceId = when {
            identity == true -> if (item.has("sourceId")) item.opt("sourceId") as? String ?: return null else ""
            item.has("sourceId") -> return null
            else -> null
        }
        if (disk != true && (item.has("diskId") || item.has("diskConflict"))) return null
        val access = ImageAccess(item.opt("imageId") as? String ?: "",
            pos == -1 && item.opt("canRemove") == true, item.opt("canPreview") == true,
            item.opt("transfer") as? String ?: "",
            if (item.has("detailId")) item.opt("detailId") as? String ?: return null else "",
            if (item.has("slotId")) item.opt("slotId") as? String ?: return null else "",
            if (item.has("renderId")) item.opt("renderId") as? String ?: return null else "",
            if (item.has("contentSha256")) item.opt("contentSha256") as? String ?: return null else "",
            sourceId, if (item.has("diskId")) item.opt("diskId") as? String ?: return null else "",
            if (item.has("diskConflict")) item.opt("diskConflict") as? Boolean ?: return null else false,
            page?.slot(index))
        PreviewSource(pos, item.opt("data") as? String ?: return null, access)
    }
}

private fun validSources(rows: List<PreviewSource>, text: String, mixed: Boolean, resumable: Boolean): Boolean {
    if (rows.size > MAX_IMAGES) return false
    val positions = mutableSetOf<Int>()
    val ids = mutableSetOf<String>()
    val detailIds = mutableSetOf<String>()
    val slots = mutableSetOf<String>()
    val renders = mutableSetOf<String>()
    val transfers = mutableMapOf<String, ImageAccess>()
    val sourceDigests = mutableMapOf<String, String>()
    val sourceKeys = mutableMapOf<String, String>()
    val identity = rows.firstOrNull()?.access?.sourceId != null
    var bytes = 0
    for (row in rows) {
        val access = row.access
        if (access.diskId.isNotEmpty()) {
            if (mixed || access.sourceId.isNullOrEmpty() || !contentHash.matches(access.diskId)) return false
            val prior = sourceKeys.put(access.sourceId, access.diskId)
            if (prior != null && prior != access.diskId) return false
        } else if (access.diskConflict) return false
        if ((access.sourceId != null) != identity) return false
        if (identity) {
            if (!resumable || access.id.isEmpty()) return false
            val source = access.sourceId!!
            if (source.isNotEmpty()) {
                if (!contentHash.matches(source)) return false
                if (access.contentSha256.isNotEmpty()) {
                    val previous = sourceDigests.put(source, access.contentSha256)
                    if (previous != null && previous != access.contentSha256) return false
                }
            }
            // These optional legacy labels have no authority over a source.
            if (listOf(access.slotId, access.detailId, access.renderId).any { it.isNotEmpty() && !imageId.matches(it) })
                return false
        } else if (resumable) {
            if (access.id.isEmpty() || !imageId.matches(access.detailId) || !detailIds.add(access.detailId))
                return false
            if (access.slotId.isNotEmpty() && (!imageId.matches(access.slotId) || !slots.add(access.slotId)))
                return false
            if (access.renderId.isNotEmpty() && (access.slotId.isEmpty() || !imageId.matches(access.renderId) ||
                !renders.add(access.renderId))) return false
        } else if (access.detailId.isNotEmpty() || access.slotId.isNotEmpty() || access.renderId.isNotEmpty()) return false
        if (access.id.isNotEmpty() && (!imageId.matches(access.id) || !ids.add(access.id))) return false
        if (access.transfer.isNotEmpty()) {
            if (!transferId.matches(access.transfer)) return false
            val previous = transfers.put(access.transfer, access)
            if (previous != null && (access.sourceId.isNullOrEmpty() || access.sourceId != previous.sourceId ||
                access.contentSha256.isEmpty() || access.contentSha256 != previous.contentSha256)) return false
        }
        if (access.contentSha256.isNotEmpty() && (!resumable || access.transfer.isEmpty() ||
            !identity && access.slotId.isEmpty() || !contentHash.matches(access.contentSha256))) return false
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
    return slots.isEmpty() || slots.size == rows.size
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
    localBudget: Long = detailBudget,
    private val bytes: (T) -> Int = { 0 }
) {
    val originals = LocalPictures(localBudget, bytes)
    var archive: PictureArchive<T>? = null
    // A receipt proves that Windows got the bytes. Only a decoded, currently
    // displayed strip proves which instance was inserted. Never queue a tap.
    private class Awaiting<T>(val ticket: PreviewTicket, val id: String, val digest: String, val oversized: T?)
    private var awaiting: Awaiting<T>? = null
    val verifying get() = awaiting != null

    fun cancelVerification(): Boolean {
        val wait = awaiting ?: return false
        awaiting = null
        originals.discard(wait.id)
        return true
    }

    private fun checkVerification() {
        val wait = awaiting ?: return
        if (!wait.ticket.sameTarget(current())) {
            cancelVerification()
            return
        }
        if (composer == null) return
        for (index in items.indices) {
            val row = access(null, index) ?: continue
            if (row.transfer != wait.id || row.contentSha256 != wait.digest || !row.cacheable) continue
            awaiting = null
            wait.oversized?.let { archive?.upload(wait.ticket.peer, row, it) }
            return
        }
    }
    private class Item<T>(val pos: Int, val data: String, val image: PreviewImage<T>, val access: ImageAccess) {
        // Compute on the decoder thread. Keep only a fixed-size comparison
        // value with a parked JPEG, never the old thumbnail or editor view.
        val fingerprint = if (access.detailId.isEmpty() || access.sourceId != null) null else
            MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.US_ASCII))
    }
    private class Job(val stamp: Long, val ticket: PreviewTicket, val rows: List<PreviewSource>, val composer: String?) {
        fun matches(next: PreviewTicket, sources: List<PreviewSource>, nextComposer: String?) =
            composer == nextComposer && ticket.acceptsDecoded(next) && rows.size == sources.size && rows.indices.all {
                rows[it].position == sources[it].position && rows[it].data == sources[it].data &&
                    rows[it].access == sources[it].access
            }
    }
    private data class CacheKey(val composer: String?, val image: String, val rendered: Boolean)
    private class Detail<T>(var ticket: PreviewTicket, item: Item<T>,
                            var bitmap: T?, val cost: Int, var jpeg: ByteArray?, var transfer: String,
                            var digest: String = item.access.contentSha256) {
        private val source = item.access.sourceId
        private val disk = item.access.diskId
        private val conflict = item.access.diskConflict
        private val occurrence = item.access.id
        val slot = if (source == null) item.access.slotId else ""
        private val render = item.access.renderId
        private val width = item.image.width
        private val height = item.image.height
        private val fingerprint = item.fingerprint
        private val thumbnail = if (source == null && fingerprint == null) item.image else null
        fun conflicts(access: ImageAccess) = source != access.sourceId ||
            disk != access.diskId || conflict != access.diskConflict || conflict && occurrence != access.id ||
            digest.isNotEmpty() && access.contentSha256.isNotEmpty() && digest != access.contentSha256 ||
            source == null && transfer.isNotEmpty() && access.transfer.isNotEmpty() && transfer != access.transfer
        fun confirm(access: ImageAccess) {
            transfer = access.transfer
            digest = access.contentSha256
        }
        fun matches(item: Item<T>) = if (source != null) !conflicts(item.access)
        else item.access.slotId == slot && (item.access.transfer == transfer ||
            fingerprint != null && item.access.transfer.isEmpty()) && !conflicts(item.access) &&
            when {
                render.isNotEmpty() -> render == item.access.renderId &&
                    width == item.image.width && height == item.image.height
                fingerprint == null -> item.image === thumbnail
                else -> fingerprint.contentEquals(item.fingerprint)
            }
        val size get() = (jpeg?.size ?: 0).toLong() + if (bitmap == null) 0 else cost
    }
    // Only explicitly opened details live here. Never key by position,
    // filename or visual similarity, and never recycle bitmaps owned by a View.
    private val details = LinkedHashMap<CacheKey, Detail<T>>(MAX_IMAGES, .75f, true)
    private var composer: String? = null
    private class Picker(val from: PreviewTicket, val composer: String, var to: PreviewTicket? = null)
    private var picker: Picker? = null
    // Authorize against the newest strip even while the UI thread is still
    // showing the previous one. A late decoder must not resurrect a removal.
    private var activeRows: List<PreviewSource>? = null
    private var activeComposer: String? = null
    private var activePartial = false
    private fun key(access: ImageAccess) = CacheKey(composer, access.cacheId,
        access.sourceId != null || access.renderId.isNotEmpty())
    private var items = emptyList<Item<T>>()
        set(value) {
            field = value
            pinnedPage = value.firstOrNull()?.access?.strip?.let { first ->
                StripPage.parse(first.id, first.total, value.map { it.access.strip?.index })
            }
            checkVerification()
            // A complete snapshot only describes its own composer. Never
            // attach a previous action token to a new focus session.
            val ticket = current()
            if (ticket != null && composer != null) saveOriginals(ticket)
            details.entries.removeAll { (id, detail) ->
                if (id.composer != composer) return@removeAll false
                val source = value.firstOrNull { key(it.access) == id }
                // Missing pinned items are reconciled on receipt. An
                // incomplete scan must not rebind or evict a hidden item.
                if (source == null) return@removeAll composer == null
                if (ticket == null || ticket.peer != detail.ticket.peer || ticket.lease != detail.ticket.lease)
                    return@removeAll true
                if (source.access.sourceId != null && detail.digest.isEmpty() && source.access.contentSha256.isNotEmpty())
                    detail.confirm(source.access)
                if (detail.transfer.isEmpty() && source.access.transfer.isNotEmpty() && detail.slot.isNotEmpty() &&
                    detail.slot == source.access.slotId && source.access.renderId.isNotEmpty()) {
                    // A transfer may become identifiable after the detail was
                    // received. Only promote a receipt from our own upload.
                    if (originals.lookup(ticket, composer, source.access) == null)
                        return@removeAll source.access.contentSha256.isEmpty()
                    detail.confirm(source.access)
                }
                if (!detail.matches(source)) return@removeAll true
                if (composer != null) detail.ticket = ticket
                false
            }
        }
    private var running: Job? = null
    private var pending: Job? = null
    private class Read<T>(val ticket: PreviewTicket, val action: ImageAccess, val done: (T?) -> Unit) {
        var image: T? = null
    }
    private var waitingRead: Read<T>? = null
    @Volatile private var stamp = 0L

    val pinned get() = items.filter { it.pos == -1 }.map { it.image.bitmap }
    var pinnedPage: StripPage? = null
        private set
    fun inline(position: Int): T? = items.firstOrNull { it.pos >= 0 && it.pos == position }?.image?.bitmap
    private fun item(position: Int?, index: Int): Item<T>? {
        if (position == null) return items.getOrNull(index)?.takeIf { old ->
            old.pos == -1 && activeRows?.none { it.access == old.access && it.data == old.data } != true
        }
        return items.firstOrNull { it.pos >= 0 && it.pos == position }
    }

    fun access(position: Int?, index: Int): ImageAccess? = item(position, index)?.access

    fun uploaded(id: String, bitmap: T?, digest: String, echo: Any?, placed: Boolean = false) {
        val ticket = current() ?: return
        if (!placed && ticket.pinnedScope != null && echo == digest &&
            contentHash.matches(digest) && transferId.matches(id)) {
            // A single bitmap can exceed the in-memory LRU budget. Keep
            // only this pending upload until verification, expiry or blur.
            val oversized = bitmap?.takeIf { archive != null && originals.oversized(ticket, id, it) }
            awaiting = Awaiting(ticket, id, digest, oversized)
            checkVerification()
        }
        if (bitmap != null && originals.add(ticket, id, bitmap, digest, echo)) {
            // A fast receiver can publish the new strip before fileResult.
            activeRows?.let { originals.frame(ticket, activeComposer, it, partial = true) }
            saveOriginals(ticket)
            val row = items.firstOrNull { it.access.transfer == id } ?: return
            if (originals.lookup(ticket, composer, row.access) != null)
                details[key(row.access)]?.takeIf { it.transfer.isEmpty() && it.slot == row.access.slotId &&
                    it.slot.isNotEmpty() && row.access.renderId.isNotEmpty() }?.confirm(row.access)
        }
    }

    private fun saveOriginals(ticket: PreviewTicket) {
        val disk = archive ?: return
        val active = composer ?: return
        if (active != activeComposer || activeRows == null) return
        // A receipt alone does not establish a safe binding. Both delivery
        // orders must wait for a valid, fully decoded picture strip.
        for (index in items.indices) {
            val a = access(null, index) ?: continue
            originals.save(ticket, active, a, disk)
        }
    }

    // A disk entry never grants access. Check the currently authorized
    // occurrence again after the asynchronous decode, even if it moved.
    fun restore(index: Int, expected: ImageAccess, done: (T?) -> Unit): Boolean {
        val ticket = current() ?: return false
        if (ticket.pinnedScope == null || composer == null || access(null, index) != expected) return false
        val disk = archive ?: return false
        val read = Read<T>(ticket, expected, done)
        val previous = waitingRead
        waitingRead = read
        val started = disk.restore(ticket.peer, expected) restored@ { image ->
            if (waitingRead !== read) return@restored
            read.image = image
            finishRead(failed = image == null)
        }
        if (started) previous?.done?.invoke(null) else waitingRead = previous
        return started
    }

    // The disk and thumbnail decoders are independent. A same-action redraw
    // temporarily hides the old item even when the next row proves the same
    // source. Hold one result until that strip is decoded, never retry a tap.
    private fun finishRead(failed: Boolean = false) {
        val read = waitingRead ?: return
        val expected = read.action
        val row = activeRows?.singleOrNull { it.access.id == expected.id }?.access
        val valid = !failed && read.ticket.sameTarget(current()) && row != null && expected.compatibleSource(row) &&
            archive?.available(read.ticket.peer, expected) == true
        if (valid && read.image == null) return
        val ready = valid && pinnedImageIndex(expected.id, ::access) != null
        if (valid && !ready && (pending ?: running)?.stamp == stamp) return
        waitingRead = null
        read.done(read.image.takeIf { ready })
    }

    fun original(position: Int?, index: Int, inline: String? = null): T? {
        val ticket = current() ?: return null
        return originals.lookup(ticket, composer, access(position, index), inline)
    }

    fun remember(op: ImageRequest, bitmap: T, jpeg: ByteArray? = null) {
        val source = item(op.position, op.index) ?: return
        if (op.remove || !op.valid(current(), source.access)) return
        if (op.position == null && jpeg != null) archive?.desktop(op.ticket.peer, source.access, jpeg)
        store(op.ticket, source, bitmap, jpeg)
    }

    // An authenticated reply can arrive immediately before Chromium renews
    // its child window. Reserve its exact cache entry before asynchronous
    // decoding. Eviction, deletion or a session reset revokes this closure.
    fun reserve(op: ImageRequest): ((ByteArray?) -> Unit)? {
        if (op.position != null || op.remove || composer == null || detailBudget <= 0) return null
        val source = item(null, op.index) ?: return null
        if (!source.access.cacheable || !op.valid(current(), source.access)) return null
        val key = key(source.access)
        if (details.containsKey(key)) return null
        val entry = Detail<T>(op.ticket, source, null, 0, null, source.access.transfer)
        details[key] = entry
        trimCache()
        return finish@ { data ->
            if (details[key] !== entry || entry.jpeg != null) return@finish
            if (data == null || data.size > detailBudget) {
                details.remove(key)
                return@finish
            }
            entry.jpeg = data
            archive?.desktop(op.ticket.peer, source.access, data)
            trimCache()
        }
    }

    private fun store(ticket: PreviewTicket, source: Item<T>, bitmap: T, jpeg: ByteArray?) {
        if (!source.access.cacheable) return
        val cost = bytes(bitmap)
        if (cost <= 0 || (jpeg?.size ?: cost) > detailBudget) return
        val key = key(source.access)
        val prior = details[key]
        // Decoding a parked JPEG must not overwrite the original transfer
        // identity with a temporary empty hint from a refocused editor.
        val previous = prior?.takeIf { jpeg != null && it.jpeg === jpeg && it.matches(source) }
        details[key] = Detail(ticket, source, bitmap, cost, jpeg,
            previous?.transfer ?: source.access.transfer, previous?.digest ?: source.access.contentSha256)
        trimCache()
    }

    private fun trimCache() {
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
        while (details.size > MAX_IMAGES || details.values.sumOf { it.size } > detailBudget) {
            // A hover/repaint can leave two encodings of one button. Discard
            // its superseded variant before another button's only JPEG.
            val prior = details.entries.firstOrNull { (id, detail) ->
                detail.slot.isNotEmpty() && id.composer == composer &&
                    items.any { it.access.slotId == detail.slot && key(it.access) != id &&
                        details.containsKey(key(it.access)) }
            }
            details.remove(prior?.key ?: details.keys.first())
        }
    }

    private fun cached(position: Int?, index: Int): Detail<T>? {
        val source = item(position, index) ?: return null
        if (!source.access.cacheable || source.access.sourceId == null && !source.access.canPreview) return null
        val found = details[key(source.access)] ?: return null
        return found.takeIf { it.ticket.sameTarget(current()) && it.matches(source) }
    }

    fun detail(position: Int?, index: Int) = cached(position, index)?.bitmap
    fun encoded(position: Int?, index: Int) = cached(position, index)?.jpeg
    fun trimBitmaps() {
        for (detail in details.values) if (detail.jpeg != null) detail.bitmap = null
    }

    fun forgetDetail(id: String, removed: Boolean = true) {
        val access = items.firstOrNull { it.access.id == id }?.access ?: return
        if (!removed) {
            // A damaged remote JPEG says nothing about a verified upload
            // or a different rendering of the same button.
            details.remove(key(access))
            return
        }
        // Wait for the receiver to redraw the strip, but stop authorizing
        // taps and late decoder completions on this action immediately.
        activeRows = activeRows?.filterNot { it.access.id == id }
        revoke(access)
        finishRead()
    }

    private fun revoke(access: ImageAccess) {
        if (access.sourceId != null) {
            // Two actions can share one exact source. Retire its bytes only
            // when no occurrence (including a temporarily hidden one) remains.
            if (!access.cacheable || activePartial || activeRows.orEmpty().any {
                    it.access.sourceId == access.sourceId && it.access.id != access.id
                }) return
            originals.forget(composer, access)
            details.remove(key(access))
            return
        }
        originals.forget(composer, access)
        details.remove(key(access))
        if (access.slotId.isNotEmpty()) details.entries.removeAll {
            it.key.composer == composer && it.value.slot == access.slotId
        }
    }
    fun clearDetails(keepField: Boolean = false) {
        cancelVerification()
        originals.clear(keepField)
        picker = null
        details.clear()
    }

    // A round trip through the system picker is the only permitted lease
    // change. Link checks the connection, file target, nonce and expiry.
    // Keep validated bytes, not in-flight reservations or action tokens.
    fun parkPicker(ticket: PreviewTicket): Boolean {
        val active = composer
        if (active == null || current() != ticket || ticket.lease.isEmpty() ||
            ticket.pinnedScope?.let(imageId::matches) != true) {
            clear(keepField = true)
            return false
        }
        details.entries.removeAll { (key, detail) ->
            key.composer != active || !key.rendered || !ticket.sameTarget(detail.ticket) ||
                detail.jpeg == null
        }
        val retained = originals.park(ticket, active)
        detach()
        if (details.isEmpty() && !retained) return false
        picker = Picker(ticket, active)
        return true
    }

    fun resumePicker(ticket: PreviewTicket): Boolean {
        val saved = picker ?: return false
        if (saved.to != null || details.isEmpty() && !originals.hasVerified() || current() != ticket ||
            ticket.peer != saved.from.peer || ticket.lease.isEmpty() || ticket.lease == saved.from.lease ||
            ticket.pinnedScope?.let(imageId::matches) != true || ticket.pinnedScope == saved.from.pinnedScope) {
            clearDetails()
            return false
        }
        saved.to = ticket
        return true
    }

    // Within one target a selection change can renew the epoch. Never carry pixels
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

    // Detach the visible strip, including every old action token.
    fun detach() {
        cancelVerification()
        invalidate()
        composer = null
        activeRows = null
        finishRead()
        activeComposer = null
        activePartial = false
        items = emptyList()
        details.entries.removeAll { it.value.jpeg == null && it.value.cost != 0 }
        for (detail in details.values) if (detail.jpeg != null) detail.bitmap = null
    }

    fun clear(keepField: Boolean = false) {
        detach()
        clearDetails(keepField)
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

    fun receive(ticket: PreviewTicket, text: String, mixed: Boolean, rows: List<PreviewSource>?,
                composerId: Any? = null, partial: Any? = null, emptyPage: StripPage? = null) {
        if (ticket != current() || ticket.lease == picker?.from?.lease || ticket.pinnedScope != null && mixed) return
        val nextComposer = (composerId as? String)?.takeIf {
            ticket.pinnedScope != null && ticket.peer.isNotEmpty() && imageId.matches(it)
        }
        if (rows == null || composerId != null && nextComposer == null || composer != null && composer != nextComposer ||
            partial != null && (partial !is Boolean || nextComposer == null)) {
            val visible = items.isNotEmpty() || verifying || pinnedPage != null
            clear()
            if (visible) changed()
            return
        }
        if (!validSources(rows, text, mixed, nextComposer != null)) {
            val visible = items.isNotEmpty() || verifying || pinnedPage != null
            if (nextComposer != null && nextComposer == composer && rows.size <= MAX_IMAGES)
                rejectStrip(rows, partial == true)
            else clear()
            if (visible) changed()
            return
        }
        // A subsequent connection has no memory of prefix collisions seen
        // by the previous Windows process. Scope all matches for these keys
        // to a single current action in RAM; never reuse them from disk.
        val disk = archive
        if (nextComposer != null && disk != null) {
            disk.observe(ticket.peer, rows)
            if (rows.any { !it.access.diskConflict && disk.blocked(ticket.peer, it.access.diskId) }) {
                val guarded = rows.map {
                    if (!it.access.diskConflict && disk.blocked(ticket.peer, it.access.diskId))
                        PreviewSource(it.position, it.data, it.access.copy(diskConflict = true))
                    else it
                }
                return accept(ticket, mixed, guarded, nextComposer, partial == true)
            }
        }
        accept(ticket, mixed, rows, nextComposer, partial == true, emptyPage)
    }

    private fun accept(ticket: PreviewTicket, mixed: Boolean, rows: List<PreviewSource>,
                       nextComposer: String?, partial: Boolean, emptyPage: StripPage? = null) {
        picker?.let { saved ->
            // No detail is visible until a fresh strip is decoded and
            // confirms the source (or the previous receiver's binding).
            if (saved.composer != nextComposer || !ticket.sameTarget(saved.to)) clearDetails()
            else {
                picker = null
                composer = nextComposer
                originals.resume(ticket)
                for (detail in details.values) detail.ticket = ticket
            }
        }
        // A complete frame can follow an identical partial frame, or the
        // target can disappear while the decoder is busy. Revoke missing
        // entries before either frame coalescing or asynchronous work.
        activeRows = if (nextComposer != null) rows else null
        activeComposer = nextComposer
        finishRead()
        activePartial = partial || rows.any { !it.access.cacheable }
        if (!mixed) originals.frame(ticket, nextComposer, rows, activePartial)
        if (nextComposer != null) {
            details.entries.removeAll { (key, detail) ->
                if (key.composer != nextComposer) return@removeAll false
                if (rows.firstOrNull()?.access?.sourceId != null) {
                    val matching = rows.filter { it.access.sourceId == key.image }
                    if (matching.isEmpty()) return@removeAll !activePartial
                    return@removeAll matching.any { detail.conflicts(it.access) }
                }
                val matching = rows.firstOrNull { it.access.cacheId == key.image &&
                    it.access.renderId.isNotEmpty() == key.rendered ||
                    detail.slot.isNotEmpty() && it.access.slotId == detail.slot }
                // When the same button is temporarily tinted, park its
                // previous JPEG without ever displaying it for new pixels.
                // The slot alone can never cause a cache hit.
                if (matching == null) !partial
                else matching.access.slotId != detail.slot || detail.conflicts(matching.access)
            }
        }
        if (rows.isEmpty()) {
            invalidate()
            val visible = items.isNotEmpty() || pinnedPage != null
            composer = nextComposer
            items = emptyList()
            // A verified horizontal strip can have no fully exposed tile.
            // Keep only the ability to scroll it, never an image action.
            pinnedPage = emptyPage?.takeIf { nextComposer != null && partial && !mixed &&
                it.total > 0 && it.indices.isEmpty() }
            if (visible || pinnedPage != null) changed()
            return
        }
        val latest = pending ?: running
        if (latest?.stamp == stamp && latest.matches(ticket, rows, nextComposer)) return
        invalidate()
        if (composer == nextComposer && rows.size == items.size && rows.indices.all {
                rows[it].position == items[it].pos && rows[it].data == items[it].data &&
                    rows[it].access == items[it].access
            }) return
        val job = Job(stamp, ticket, rows, nextComposer)
        if (running != null) pending = job else start(job)
    }

    // Never display a malformed snapshot or bind an upload from it. A bad
    // or duplicated row invalidates its slot, but cannot flush other drafts
    // or the last known good details of unrelated, unchanged buttons.
    private fun rejectStrip(rows: List<PreviewSource>, partial: Boolean) {
        invalidate()
        cancelVerification()
        val previous = activeRows.orEmpty()
        if ((rows + previous).any { it.access.sourceId != null }) {
            // No lifecycle decision can be made from an invalid strip.
            // Hide all actions. Don't let an explicit digest conflict revive
            // later, or use the legacy (often empty) slots to drop siblings.
            val current = rows.map { it.access }
            for (row in current) {
                if (row.sourceId.isNullOrEmpty() || row.contentSha256.isEmpty()) continue
                if (!contentHash.matches(row.contentSha256) ||
                    details[key(row)]?.conflicts(row) == true ||
                    (previous.map { it.access } + current).any { other ->
                        other.sourceId == row.sourceId && other.contentSha256.isNotEmpty() &&
                            other.contentSha256 != row.contentSha256
                    }) {
                    originals.forget(composer, row)
                    details.remove(key(row))
                }
            }
            activeRows = emptyList()
            finishRead()
            activePartial = true
            items = emptyList()
            return
        }
        val trusted = previous.filter { old ->
            val a = old.access
            val related = rows.filter { row ->
                val b = row.access
                a.slotId == b.slotId || a.id == b.id || a.detailId == b.detailId ||
                    a.renderId.isNotEmpty() && a.renderId == b.renderId ||
                    a.transfer.isNotEmpty() && a.transfer == b.transfer
            }
            a.slotId.isNotEmpty() && (related.isEmpty() && partial || related.singleOrNull()?.let {
                it.access == a && it.position == old.position && it.data == old.data
            } == true)
        }
        // An earlier partial scan may already have hidden unrelated slots.
        // Only a complete observation can confirm those have disappeared.
        val safe = trusted.map { it.access.slotId }
        val observed = (rows + previous).map { it.access.slotId }
        fun keep(slot: String?) = slot in safe || partial && !slot.isNullOrEmpty() && slot !in observed
        details.entries.removeAll { it.key.composer == composer && !keep(it.value.slot) }
        originals.retainSlots(composer, ::keep)
        activeRows = trusted
        items = emptyList()
    }

    private fun start(job: Job) {
        running = job
        val previous = items
        submit {
            val broken = mutableListOf<ImageAccess>()
            val next = runCatching { load(job, previous, broken) }.getOrDefault(emptyList())
            post {
                running = null
                if (job.stamp == stamp && job.ticket.acceptsDecoded(current())) {
                    composer = job.composer
                    if (broken.isNotEmpty() && composer != null) {
                        broken.forEach(::revoke)
                        activeRows = job.rows.filter { it.access !in broken }
                    } else if (next.isEmpty() && composer != null) {
                        details.keys.removeAll { it.composer == composer }
                        originals.frame(job.ticket, composer, emptyList(), partial = false)
                    }
                    items = next
                    changed()
                }
                pending?.let {
                    pending = null
                    if (it.ticket.acceptsDecoded(current())) start(it)
                }
                finishRead()
            }
        }
    }

    private fun load(job: Job, previous: List<Item<T>>, broken: MutableList<ImageAccess>): List<Item<T>> {
        var remaining = MAX_PIXELS
        val result = ArrayList<Item<T>>(job.rows.size)
        for (row in job.rows) {
            if (stamp != job.stamp) return emptyList()
            try {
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
            } catch (_: Exception) {
                broken.add(row.access)
            }
        }
        return if (broken.isEmpty()) result else emptyList()
    }
}
