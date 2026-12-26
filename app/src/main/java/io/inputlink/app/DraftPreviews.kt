package io.inputlink.app

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64

private const val MAX_IMAGES = 8
private const val MAX_IMAGE_BYTES = 128 * 1024
private const val MAX_TOTAL_BYTES = 512 * 1024
private const val MAX_PIXELS = 2_500_000

internal data class PreviewTicket(val lease: String, val id: String, val epoch: String, val revision: Long) {
    fun matches(subscription: Any?, target: Any?, document: Any?, index: Any?): Boolean =
        subscription == lease && target == id && document == epoch && revision >= 0 &&
            (index == revision || index is Int && index.toLong() == revision)
}

// Keep frame contents out of toString(), diagnostics and persistent storage.
internal class PreviewSource(val position: Int, val data: String)

internal fun JSONObject.previewSources(): List<PreviewSource>? {
    val rows = optJSONArray("images") ?: return null
    if (rows.length() > MAX_IMAGES) return null
    return List(rows.length()) { index ->
        val item = rows.optJSONObject(index) ?: return null
        PreviewSource(item.opt("pos") as? Int ?: return null, item.opt("data") as? String ?: return null)
    }
}

private fun validSources(rows: List<PreviewSource>, text: String, mixed: Boolean): Boolean {
    if (rows.size > MAX_IMAGES) return false
    val positions = mutableSetOf<Int>()
    var bytes = 0
    for (row in rows) {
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
    private val changed: () -> Unit
) {
    private class Item<T>(val pos: Int, val data: String, val image: PreviewImage<T>)
    private class Job(val stamp: Long, val ticket: PreviewTicket, val rows: List<PreviewSource>)
    private var items = emptyList<Item<T>>()
    private var running = false
    private var pending: Job? = null
    @Volatile private var stamp = 0L

    val pinned get() = items.filter { it.pos == -1 }.map { it.image.bitmap }
    fun inline(position: Int): T? = items.firstOrNull { it.pos >= 0 && it.pos == position }?.image?.bitmap

    private fun invalidate() {
        stamp++
        pending = null
    }

    fun clear() {
        invalidate()
        items = emptyList()
    }

    fun after(patch: Patch) {
        invalidate()
        if (items.isEmpty() || patch.start == patch.end && patch.text.isEmpty()) return
        val shift = patch.text.length - (patch.end - patch.start)
        items = items.mapNotNull {
            when {
                it.pos < patch.start -> it // Includes pinned images, outside the text.
                it.pos < patch.end -> null
                else -> Item(it.pos + shift, it.data, it.image)
            }
        }
    }

    fun receive(ticket: PreviewTicket, text: String, mixed: Boolean, rows: List<PreviewSource>?) {
        if (ticket != current()) return
        invalidate()
        if (rows.isNullOrEmpty() || !validSources(rows, text, mixed)) {
            if (items.isNotEmpty()) {
                items = emptyList()
                changed()
            }
            return
        }
        if (rows.size == items.size && rows.indices.all {
                rows[it].position == items[it].pos && rows[it].data == items[it].data
            }) return
        val job = Job(stamp, ticket, rows)
        if (running) pending = job else start(job)
    }

    private fun start(job: Job) {
        running = true
        val previous = items
        submit {
            val next = runCatching { load(job, previous) }.getOrDefault(emptyList())
            post {
                running = false
                if (job.stamp == stamp && job.ticket == current()) {
                    items = next
                    changed()
                }
                pending?.let {
                    pending = null
                    if (it.ticket == current()) start(it)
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
            result.add(Item(row.position, row.data, image))
        }
        return result
    }
}
