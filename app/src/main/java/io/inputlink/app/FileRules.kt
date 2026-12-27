package io.inputlink.app

import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

internal const val FILE_LIMIT = 32 * 1024 * 1024
internal const val BLOCK = 128 * 1024
private val concrete = Regex("[a-z0-9][a-z0-9!#&^_.+%-]{0,126}/[a-z0-9][a-z0-9!#&^_.+%-]{0,126}")
private val range = Regex("[a-z0-9][a-z0-9!#&^_.+%-]{0,126}/\\*")

internal fun mediaType(value: String?): String? = value?.substringBefore(';')?.trim()
    ?.lowercase()?.takeIf { concrete.matches(it) }

// Android explicitly defines null and [] as no commitContent support.
// A non-standard or oversized nonempty declaration is inconclusive (null here).
internal fun fileTypes(declared: Array<out String?>?): List<String>? {
    if (declared.isNullOrEmpty()) return emptyList()
    if (declared.size > 64) return null
    val types = linkedSetOf<String>()
    for (item in declared) {
        val type = item?.substringBefore(';')?.trim()?.lowercase() ?: continue
        if (type == "*/*" || concrete.matches(type) || range.matches(type)) types += type
    }
    return types.toList().ifEmpty { null }
}

internal fun supportsRelay(packageName: String?, kind: String, otherApps: Boolean) =
    kind == "text" && !packageName.isNullOrBlank() && (packageName == "com.tencent.mm" || otherApps)

internal val Target.canRelay get() = relay && kind == "text" && fileKey.length in 1..64
internal val Target.desktopDraft get() = canRelay && desktopFiles == "draft"

internal fun Target.canPick(image: Boolean) = canRelay || directPicker(image)

internal fun Target.directPicker(image: Boolean): Boolean {
    if (secret || fileKey.length !in 1..64) return false
    return contentTypes?.any { it == "*/*" || it.startsWith("image/") == image } ?: true
}

internal fun Target.acceptsFile(mime: String): Boolean {
    if (!concrete.matches(mime) || !directPicker(mime.startsWith("image/"))) return false
    return contentTypes?.any { it == "*/*" || it == mime || it == mime.substringBefore('/') + "/*" } ?: true
}

internal fun Target.canTransfer(mime: String) = acceptsFile(mime) || canRelay && concrete.matches(mime)

// DISPLAY_NAME is never a file path. Keep the extension when shortening long names.
internal fun displayFileName(value: String?): String {
    val name = value.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || it.category in listOf(CharCategory.FORMAT,
            CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) }
        .trim().trim('.').trim().ifBlank { "InputLink" }
    if (name.length <= 120) return name
    val suffix = name.substringAfterLast('.', "").takeIf { it.length in 1..15 }?.let { ".$it" }.orEmpty()
    return name.take(120 - suffix.length).trimEnd { it.isHighSurrogate() } + suffix
}

internal class TooLarge : Exception()

// Hash and decode only the bytes that actually went on the wire. A provider
// may report no length or return different bytes on a second open. Unknown
// lengths are buffered in blocks with space for one final contiguous copy.
internal class UploadCapture(private val length: Long, heap: Long = Runtime.getRuntime().maxMemory()) {
    private val limit = minOf(FILE_LIMIT.toLong(), heap / if (length < 0) 10 else 5).toInt()
    private val sha = MessageDigest.getInstance("SHA-256")
    private var buffer = if (length in 1L..limit.toLong())
        runCatching { ByteArray(length.toInt()) }.getOrNull() else null
    private var blocks = if (length < 0) mutableListOf<ByteArray>() else null
    private var size = 0

    fun append(bytes: ByteArray) {
        sha.update(bytes)
        if (size + bytes.size <= limit) {
            buffer?.takeIf { size + bytes.size <= it.size }?.let { bytes.copyInto(it, size) }
            blocks?.add(bytes)
        } else {
            blocks = null
            buffer = null
        }
        size += bytes.size
    }

    fun digest(): String = sha.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun data(): ByteArray? {
        if (size == 0) return null
        buffer?.let { return it.takeIf { size == it.size } }
        val parts = blocks ?: return null
        return runCatching {
            val data = ByteArray(size)
            var offset = 0
            for (part in parts) {
                part.copyInto(data, offset)
                offset += part.size
            }
            data
        }.getOrNull()
    }
}

// A single outstanding block bounds memory on both devices. EOF is an explicit
// empty block, so dropping the connection cannot commit a partial attachment.
internal fun readBlock(input: InputStream, offset: Int, capture: UploadCapture? = null): Pair<Int, String> {
    require(offset in 0..FILE_LIMIT)
    val bytes = ByteArray(minOf(BLOCK, FILE_LIMIT - offset + 1))
    var n = 0
    while (n < bytes.size) {
        val count = input.read(bytes, n, bytes.size - n)
        if (count < 0) break
        require(count > 0)
        n += count
        if (offset + n > FILE_LIMIT) throw TooLarge()
    }
    val raw = if (n == bytes.size) bytes else bytes.copyOf(n)
    if (n != 0) capture?.append(raw)
    return n to Base64.getEncoder().encodeToString(raw)
}

internal fun blockBytes(encoded: String, offset: Int): ByteArray {
    require(offset in 0..FILE_LIMIT && encoded.length in 4..((BLOCK + 2) / 3 * 4))
    return Base64.getDecoder().decode(encoded).also {
        require(it.size in 1..BLOCK && it.size <= FILE_LIMIT - offset)
    }
}
