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

private fun decodeDetail(data: String): Bitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(detailBytes(data)))
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        require(info.mimeType == "image/jpeg" && !info.isAnimated)
        require(info.size.width in 1..DETAIL_EDGE && info.size.height in 1..DETAIL_EDGE)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}

internal class ImageRequest(
    val ticket: PreviewTicket, val position: Int?, val index: Int, val imageId: String, val remove: Boolean
) {
    val request = UUID.randomUUID().toString()
    fun valid(current: PreviewTicket?, access: ImageAccess?): Boolean =
        ticket == current && access != null && access.id == imageId && access.allows(remove, position == null)

    fun accepts(id: Any?, token: Any?, status: Any?): Boolean =
        id == imageId && token == request && (status == "failed" || status == "changed" ||
            status == if (remove) "removed" else "preview")

    fun frame() = JSONObject().put("type", if (remove) "removeImage" else "viewImage")
        .put("lease", ticket.lease).put("id", ticket.id).put("epoch", ticket.epoch)
        .put("revision", ticket.revision).put("imageId", imageId).put("request", request)
}

// One operation per visible dialog. A late reply or a late JPEG decoder cannot
// update a newly opened dialog, even for another copy of the same picture.
internal class PictureActions(
    private val main: Handler,
    private val submit: (() -> Unit) -> Unit,
    private val current: () -> PreviewTicket?,
    private val access: (Int?, Int) -> ImageAccess?,
    private val remember: (ImageRequest, Bitmap) -> Unit,
    private val forget: (String) -> Unit,
    private val send: (JSONObject) -> Boolean
) {
    private var pending: ImageRequest? = null
    private var notify: ((String, Bitmap?) -> Unit)? = null
    private var decoding = false
    private val timeout = Runnable { complete("timeout") }

    fun cancel() {
        main.removeCallbacks(timeout)
        pending = null
        notify = null
    }

    private fun complete(status: String, image: Bitmap? = null) {
        val callback = notify
        cancel()
        callback?.invoke(status, image)
    }

    private fun valid(op: ImageRequest) = op.valid(current(), access(op.position, op.index))

    fun request(position: Int?, index: Int, imageId: String, remove: Boolean,
                done: (String, Bitmap?) -> Unit) {
        val ticket = current() ?: return done("changed", null)
        val op = ImageRequest(ticket, position, index, imageId, remove)
        if (!valid(op)) return done("changed", null)
        if (pending != null || decoding) return done("failed", null)
        pending = op
        notify = done
        main.postDelayed(timeout, 15000)
        if (!send(op.frame()) && pending === op) complete("failed")
    }

    fun receive(msg: JSONObject) {
        val op = pending ?: return
        val status = msg.opt("status") as? String ?: return
        if (decoding || !op.accepts(msg.opt("imageId"), msg.opt("request"), status) ||
            !op.ticket.matches(msg.opt("lease"), msg.opt("id"), msg.opt("epoch"), msg.opt("revision"))) return
        if (!valid(op)) return complete("changed")
        if (status != "preview") {
            if (status == "removed") forget(op.imageId)
            return complete(status)
        }
        val data = msg.opt("data") as? String ?: return complete("failed")
        decoding = true
        submit {
            val bitmap = runCatching { decodeDetail(data) }.getOrNull()
            main.post {
                decoding = false
                if (pending !== op) return@post
                if (!valid(op)) complete("changed")
                else if (bitmap == null) complete("failed")
                else {
                    remember(op, bitmap)
                    complete("preview", bitmap)
                }
            }
        }
    }
}
