package io.inputlink.app

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Handler
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

private const val MAX_DETAIL_BYTES = 1536 * 1024
internal const val DETAIL_EDGE = 2048

internal fun detailBytes(data: String): ByteArray {
    require(data.length in 8..MAX_DETAIL_BYTES / 3 * 4 && data.length % 4 == 0)
    val bytes = Base64.getDecoder().decode(data)
    require(bytes.size in 5..MAX_DETAIL_BYTES && bytes[0] == 0xff.toByte() &&
        bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() &&
        bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte())
    return bytes
}

internal fun decodeStoredDetail(bytes: ByteArray, original: Boolean): Bitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        require(info.mimeType == (if (original) "image/png" else "image/jpeg") && !info.isAnimated)
        require(info.size.width in 1..DETAIL_EDGE && info.size.height in 1..DETAIL_EDGE)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}

// A partially hidden strip can change the index of a still-visible image.
// Never substitute a sibling, even if it has identical thumbnail pixels.
internal fun pinnedImageIndex(id: String, access: (Int?, Int) -> ImageAccess?): Int? =
    if (id.isEmpty()) null else (0 until MAX_IMAGES).singleOrNull { access(null, it)?.id == id }

internal class ImageRequest(
    val ticket: PreviewTicket, val position: Int?, index: Int, val imageId: String, val remove: Boolean,
    val attempt: Int = 0, private val source: ImageAccess? = null, private val cachedOnly: Boolean = false
) {
    var index = index
        private set
    val request = UUID.randomUUID().toString()
    private val scopedView = !remove && position == null && ticket.pinnedScope != null
    fun valid(current: PreviewTicket?, access: ImageAccess?): Boolean =
        (ticket == current || scopedView && ticket.sameTarget(current)) &&
            access != null && access.id == imageId && (access.allows(remove, position == null) ||
                cachedOnly && scopedView && !source?.sourceId.isNullOrEmpty()) &&
            (if (source == null) access.sourceId == null else source.compatibleSource(access) &&
                (source.sourceId != null || source.slotId == access.slotId && source.cacheId == access.cacheId))

    // Only rebind a previously verified read. Removal and inline copy
    // commands always use their original position and exact revision.
    fun revalidate(current: PreviewTicket?, access: (Int?, Int) -> ImageAccess?): Boolean {
        val next = if (scopedView) pinnedImageIndex(imageId, access) ?: return false else index
        if (!valid(current, access(position, next))) return false
        index = next
        return true
    }

    // Only a failed read of an independently scoped tile can be repeated.
    // Never repeat an unacknowledged action, a clipboard copy or a removal.
    private val retryable get() = !cachedOnly && scopedView && source?.cacheable != false && attempt < 2
    fun canRetry(status: String) = retryable && (status == "failed" || status == "changed")

    fun retry(current: PreviewTicket?, access: ImageAccess?): ImageRequest? =
        if (current != null && retryable && valid(current, access))
            ImageRequest(current, position, index, imageId, false, attempt + 1, source) else null

    fun accepts(id: Any?, token: Any?, status: Any?): Boolean =
        id == imageId && token == request && (status == "failed" || status == "changed" ||
            status == if (remove) "removed" else "preview")

    fun frame(): JSONObject {
        check(!cachedOnly)
        return JSONObject().put("type", if (remove) "removeImage" else "viewImage")
            .put("lease", ticket.lease).put("id", ticket.id).put("epoch", ticket.epoch)
            .put("revision", ticket.revision).put("imageId", imageId).put("request", request)
    }
}

// One operation per visible dialog. A late reply or a late JPEG decoder cannot
// update a newly opened dialog, even for another copy of the same picture.
internal class PictureActions(
    private val main: Handler,
    private val submit: (() -> Unit) -> Unit,
    private val current: () -> PreviewTicket?,
    private val access: (Int?, Int) -> ImageAccess?,
    private val remember: (ImageRequest, Bitmap, ByteArray) -> Unit,
    private val forget: (String, Boolean) -> Unit,
    private val reserve: (ImageRequest) -> ((ByteArray?) -> Unit)? = { null },
    private val send: (JSONObject) -> Boolean
) {
    private var pending: ImageRequest? = null
    private var notify: ((String, Bitmap?) -> Unit)? = null
    private var waiting = false
    private var decoding = false
    private var focused = true
    private var deferredRetry = false
    private val timeout = Runnable { complete("timeout") }
    private val retry = Runnable {
        val old = pending ?: return@Runnable
        if (!focused) {
            deferredRetry = true
            return@Runnable
        }
        if (!valid(old)) return@Runnable complete("changed")
        val next = old.retry(current(), access(old.position, old.index))
        if (next == null) complete("changed") else sendRequest(next)
    }

    fun focusChanged(hasFocus: Boolean) {
        focused = hasFocus
        if (hasFocus && deferredRetry) {
            deferredRetry = false
            main.post(retry)
        }
    }

    // Closing the dialog detaches its callback. A JPEG already delivered
    // may finish caching, but cannot outlive a new request or a real reset.
    fun closePreview() {
        if (decoding) notify = null else cancel()
    }

    fun cancel() {
        main.removeCallbacks(timeout)
        main.removeCallbacks(retry)
        pending = null
        notify = null
        waiting = false
        decoding = false
        deferredRetry = false
    }

    private fun complete(status: String, image: Bitmap? = null) {
        val callback = notify
        cancel()
        callback?.invoke(status, image)
    }

    private fun valid(op: ImageRequest) = op.revalidate(current(), access)

    fun request(position: Int?, index: Int, imageId: String, remove: Boolean, cached: ByteArray? = null,
                done: (String, Bitmap?) -> Unit) {
        val ticket = current() ?: return done("changed", null)
        val source = access(position, index)
        val op = ImageRequest(ticket, position, index, imageId, remove, source = source,
            cachedOnly = cached != null && !remove)
        if (!op.valid(ticket, source)) return done("changed", null)
        if (decoding && notify == null) cancel()
        if (pending != null) return done("failed", null)
        notify = done
        main.postDelayed(timeout, 15000)
        if (cached != null && !remove) {
            pending = op
            decode(op) { cached }
        } else sendRequest(op)
    }

    private fun sendRequest(op: ImageRequest) {
        pending = op
        waiting = true
        if (!send(op.frame()) && pending === op) complete("failed")
    }

    fun receive(msg: JSONObject) {
        val op = pending ?: return
        val status = msg.opt("status") as? String ?: return
        if (!waiting || !op.accepts(msg.opt("imageId"), msg.opt("request"), status) ||
            !op.ticket.matches(msg.opt("lease"), msg.opt("id"), msg.opt("epoch"), msg.opt("revision"))) return
        waiting = false
        if (!valid(op)) return complete("changed")
        if (op.canRetry(status)) {
            main.postDelayed(retry, if (op.attempt == 0) 350L else 750L)
            return
        }
        if (status != "preview") {
            if (status == "removed") forget(op.imageId, true)
            return complete(status)
        }
        val data = msg.opt("data") as? String ?: return complete("failed")
        decode(op, reserve(op)) { detailBytes(data) }
    }

    private fun decode(op: ImageRequest, finish: ((ByteArray?) -> Unit)? = null, source: () -> ByteArray) {
        // The original deadline covers the transfer, including all retries.
        // A valid reply arriving near it still gets time to finish decoding.
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 8_000)
        decoding = true
        submit {
            val result = runCatching { source().let { it to decodeStoredDetail(it, original = false) } }.getOrNull()
            main.post {
                finish?.invoke(result?.first)
                if (pending !== op) return@post
                if (!valid(op)) complete("changed")
                else if (result == null) {
                    forget(op.imageId, false)
                    complete("failed")
                }
                else {
                    val (jpeg, bitmap) = result
                    remember(op, bitmap, jpeg)
                    complete("preview", bitmap)
                }
            }
        }
    }
}
