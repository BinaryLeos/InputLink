package io.inputlink.app

import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class Attachment(val file: File, val name: String, val mime: String)

/** Payloads and their small metadata files live together in the app's private cache. */
internal object AttachmentCache {
    const val LIFETIME = 30 * 60 * 1000L
    private const val SINGLE = 1L * FILE_LIMIT
    private const val TOTAL = 128L * 1024 * 1024
    private const val MAX_COUNT = 64
    private val token = Regex("[a-f0-9]{32}")
    private val pending = ConcurrentHashMap<File, Attachment>()

    private fun metadata(file: File) = File(file.parentFile, file.name + ".info")
    private fun fresh(file: File) = System.currentTimeMillis() - file.lastModified() in 0 until LIFETIME

    @Synchronized fun create(root: File): File {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("无法建立附件缓存")
        val entries = root.listFiles { file -> token.matches(file.name) } ?: throw IOException("无法读取附件缓存")
        // The sender is still writing files without metadata. Reserve their full
        // allowance so concurrent transfers cannot overrun the cache.
        val reserved = entries.sumOf { if (metadata(it).isFile) it.length() else SINGLE }
        if (entries.size >= MAX_COUNT || reserved + SINGLE > TOTAL) throw IOException("附件缓存已满，请稍后重试")
        val file = File(root, UUID.randomUUID().toString().replace("-", ""))
        if (!file.createNewFile()) throw IOException("无法创建附件")
        return file
    }

    private fun valid(root: File, file: File) = file.parentFile == root && token.matches(file.name) &&
        file.isFile && file.length() in 1..SINGLE && fresh(file) && file.canonicalFile == File(root.canonicalFile, file.name)

    /** A recipient may open the URI synchronously, before commitContent returns. */
    fun prepare(root: File, file: File, name: String, mime: String): Attachment {
        require(valid(root, file) && !metadata(file).exists())
        val item = Attachment(file, displayFileName(name), requireNotNull(mediaType(mime)))
        require(pending.putIfAbsent(file, item) == null)
        return item
    }

    @Synchronized fun save(item: Attachment) {
        val file = item.file
        if (!file.isFile || !fresh(file)) return discard(file)
        val info = metadata(file)
        try {
            DataOutputStream(info.outputStream().buffered()).use {
                it.writeUTF(item.name)
                it.writeUTF(item.mime)
            }
            pending.remove(file)
        } catch (_: IOException) {
            // Continue serving the in-memory entry until expiry if the cache is full.
            info.delete()
        }
    }

    fun lookup(root: File, id: String): Attachment? {
        if (!token.matches(id)) return null
        val file = File(root, id)
        return try {
            if (!valid(root, file)) return null
            pending[file] ?: DataInputStream(metadata(file).inputStream().buffered()).use {
                Attachment(file, it.readUTF(), it.readUTF())
            }
        } catch (_: IOException) { null }
    }

    @Synchronized fun discard(file: File) {
        pending.remove(file)
        metadata(file).delete()
        file.delete()
    }

    fun withdraw(item: Attachment) {
        // Transfer still owns the unpublished file and removes it on failure.
        pending.remove(item.file, item)
    }

    @Synchronized fun discardUnpublished(root: File, file: File) {
        if (file.parentFile == root && token.matches(file.name) &&
            !pending.containsKey(file) && !metadata(file).exists()) file.delete()
    }

    @Synchronized fun clean(root: File): List<String> {
        val expired = mutableListOf<String>()
        for (file in root.listFiles().orEmpty()) {
            if (token.matches(file.name) && (!fresh(file) || file.length() > SINGLE)) {
                discard(file)
                expired += file.name
            } else if (file.name.endsWith(".info") && !File(root, file.name.removeSuffix(".info")).isFile) {
                file.delete()
            }
        }
        pending.keys.removeIf { !it.exists() }
        return expired
    }
}

internal object ContentDepot {
    private val io = Executors.newSingleThreadScheduledExecutor()
    private val scheduled = AtomicBoolean()
    private fun root(context: Context) = File(context.cacheDir, "attachments")
    internal fun uri(context: Context, token: String) = Uri.Builder().scheme("content")
        .authority(context.packageName + ".attachments").appendPath(token).build()

    fun create(context: Context): File {
        clean(context)
        return AttachmentCache.create(root(context)).also { schedule(context.applicationContext) }
    }

    fun discardUnpublished(context: Context, file: File) =
        AttachmentCache.discardUnpublished(root(context), file)

    fun offer(context: Context, connection: InputConnection?, file: File, name: String, mime: String,
              relay: Boolean): FileResult {
        if (connection == null && !relay) return FileResult.REFUSED
        val app = context.applicationContext
        val item = try {
            AttachmentCache.prepare(root(app), file, name, mime)
        } catch (_: Exception) {
            return FileResult.FAILED
        }
        val accepted = try {
            val content = InputContentInfo(uri(app, file.name), ClipDescription(item.name, arrayOf(item.mime)), null)
            connection?.commitContent(content, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null) == true
        } catch (_: RuntimeException) { false }
        if (!accepted && connection != null) revoke(app, file.name)
        if (!accepted && !relay) {
            AttachmentCache.withdraw(item)
            return FileResult.REFUSED
        }
        // Some editors acknowledge before loading. Keep a manual recovery path
        // even for a positive response, without invoking the share sheet here.
        io.execute { AttachmentCache.save(item) }
        return if (accepted) FileResult.INSERTED else FileResult.STORED
    }

    private fun revoke(context: Context, id: String) {
        runCatching { context.revokeUriPermission(uri(context, id), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun clean(context: Context) {
        AttachmentCache.clean(root(context)).forEach { revoke(context, it) }
        if (!root(context).list().isNullOrEmpty()) schedule(context.applicationContext)
    }

    private fun schedule(app: Context) {
        if (!scheduled.compareAndSet(false, true)) return
        val oldest = root(app).listFiles()?.minOfOrNull { it.lastModified() } ?: System.currentTimeMillis()
        val delay = (oldest + AttachmentCache.LIFETIME - System.currentTimeMillis())
            .coerceIn(60_000L, AttachmentCache.LIFETIME)
        io.schedule({
            scheduled.set(false)
            clean(app)
        }, delay, TimeUnit.MILLISECONDS)
    }

    internal fun resolve(context: Context, candidate: Uri): Attachment? {
        val id = candidate.lastPathSegment ?: return null
        if (candidate != uri(context, id)) return null
        return AttachmentCache.lookup(root(context), id)
    }
}

/** Non-exported. Only a grant for the exact opaque URI lets the editor read the attachment. */
class AttachmentProvider : ContentProvider() {
    override fun onCreate() = true
    private fun item(uri: Uri) = context?.let { ContentDepot.resolve(it, uri) }
    override fun getType(uri: Uri): String? = item(uri)?.mime
    override fun getTypeAnonymous(uri: Uri): String? = null

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? {
        val mime = getType(uri) ?: return null
        return if (ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) arrayOf(mime) else null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val entry = if (mode == "r") item(uri) else null
        if (entry == null) throw FileNotFoundException("附件无法读取")
        return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val entry = item(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            val row = newRow()
            for (column in columns) row.add(when (column) {
                OpenableColumns.DISPLAY_NAME -> entry.name
                OpenableColumns.SIZE -> entry.file.length()
                "mime_type" -> entry.mime
                else -> null
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Nothing = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
