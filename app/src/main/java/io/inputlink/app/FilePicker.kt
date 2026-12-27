package io.inputlink.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.util.UUID

internal data class PickRequest(val peer: String, val field: String, val image: Boolean) {
    fun matches(authenticated: String?, target: Target?) =
        peer.isNotEmpty() && peer == authenticated && field.isNotEmpty() && field == target?.fileKey
}

// A picker can finish without a URI. Only the exact launch object may
// request a handoff, and only the first new target may acknowledge it.
internal class PickerReturn(private val request: PickRequest, private val started: Long) {
    val nonce = UUID.randomUUID().toString()
    private var requested = false
    private var consumed = false

    fun returning(result: PickRequest?, peer: String?, now: Long): Boolean {
        if (requested || consumed) return false
        if (request !== result || request.peer != peer || now - started !in 0L until LIMIT_MS) {
            consumed = true
            return false
        }
        requested = true
        return true
    }

    fun confirm(peer: String?, target: Target?, echo: Any?, now: Long): Boolean {
        if (consumed) return false
        consumed = true
        return requested && echo == nonce && now - started in 0L until LIMIT_MS &&
            target?.desktopDraft == true && request.matches(peer, target)
    }

    companion object { const val LIMIT_MS = 180_000L }
}
internal class PickedFile(val request: PickRequest, val uri: Uri)
internal class FileInfo(val name: String, val mime: String, val size: Long)

internal fun filePicker(target: Target, image: Boolean, gallery: Boolean = true): Intent {
    if (gallery && image && Build.VERSION.SDK_INT >= 33)
        return Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
    return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        val types = target.contentTypes?.filter { it != "*/*" && it.startsWith("image/") == image }
        type = if (image) "image/*" else "*/*"
        if (!target.canRelay && !types.isNullOrEmpty() && "*/*" !in target.contentTypes.orEmpty()) {
            if (types.size == 1) type = types.first()
            else putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        }
    }
}

internal fun PickedFile.describe(context: Context): FileInfo {
    val resolver = context.contentResolver
    require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    var label: String? = null
    var size = -1L
    resolver.query(uri, columns, null, null, null)?.use {
        if (it.moveToFirst()) {
            val n = it.getColumnIndex(columns[0])
            val s = it.getColumnIndex(columns[1])
            if (n >= 0) label = it.getString(n)
            if (s >= 0 && !it.isNull(s)) size = it.getLong(s)
        }
    }
    if (size > FILE_LIMIT) throw TooLarge()
    val name = displayFileName(label)
    val mime = mediaType(resolver.getType(uri))?.takeUnless { it == "application/octet-stream" }
        ?: mediaType(MimeTypeMap.getSingleton().getMimeTypeFromExtension(
            name.substringAfterLast('.', "").lowercase())) ?: "application/octet-stream"
    return FileInfo(name, mime, size)
}
