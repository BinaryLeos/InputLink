package io.inputlink.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Owned by one serial worker for the life of this process. The parent is
// Context.noBackupFilesDir, root is its dedicated, flat cache directory.
internal class PictureStore(private val root: File) {
    data class Payload(val bytes: ByteArray, val original: Boolean, val digest: String) {
        override fun toString() = "PictureStore.Payload"
    }

    private companion object {
        const val LIMIT = 32 * 1024 * 1024
        const val TAG_SIZE = 16
        val hex = Regex("[0-9a-f]{64}")
    }

    // The file contains ciphertext only. Keeping the nonce, GCM tag and
    // metadata in RAM also keeps a full 32 MiB payload within the file limit.
    private class Entry(val file: Path, val size: Int, val nonce: ByteArray, val tag: ByteArray,
                        val original: Boolean, val digest: String)
    private class Session {
        val key: SecretKey by lazy { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
        val files = mutableMapOf<String, Entry>()
        val blocked = mutableSetOf<String>()
    }

    private val random by lazy { SecureRandom() }
    private val sessions = mutableMapOf<String, Session>()
    private var started = false

    private inline fun <T> attempt(action: () -> T): T? = try {
        action()
    } catch (_: Exception) {
        // Optional cache. Never include paths, identifiers or payloads in diagnostics.
        null
    }

    private fun directory(create: Boolean = false): Path? {
        if (!root.isAbsolute || root.name.isEmpty() || root.name == "." || root.name == "..") return null
        val path = root.toPath()
        if (!Files.isDirectory(path.parent, NOFOLLOW_LINKS)) return null
        if (create && Files.notExists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
        return path.takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }
    }

    private fun remove(file: Path) {
        attempt {
            if (Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) Files.deleteIfExists(file)
        }
    }

    // Invalidate first. Even a now-inaccessible directory or failed unlink
    // cannot restore the old keys when a peer is paired again.
    fun clear() {
        sessions.clear()
        started = true
        attempt {
            val path = directory() ?: return
            Files.newDirectoryStream(path).use { files -> files.forEach { remove(it) } }
        }
    }

    fun forget(peer: String) {
        if (!started) clear()
        val old = sessions.remove(peer) ?: return
        attempt {
            if (directory() != null) old.files.values.forEach { remove(it.file) }
        }
    }

    private fun valid(peer: String, id: String): Boolean {
        if (!started) clear()
        return hex.matches(peer) && hex.matches(id)
    }

    fun block(peer: String, id: String) {
        if (valid(peer, id)) sessions.getOrPut(peer) { Session() }.blocked.add(id)
    }

    // Check only the worker's index, never the filesystem. A failed read
    // with a live entry can be retried once the file is accessible again.
    fun has(peer: String, id: String): Boolean {
        val session = sessions[peer] ?: return false
        return id !in session.blocked && id in session.files
    }

    private fun cipher(mode: Int, key: SecretKey, nonce: ByteArray, peer: String, id: String,
                       original: Boolean, digest: String): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_SIZE * 8, nonce))
            updateAAD("InputLink/picture/1/$peer/$id/$original/$digest".toByteArray(Charsets.US_ASCII))
        }

    fun write(peer: String, id: String, value: Payload): Boolean {
        if (!valid(peer, id) || value.bytes.size !in 1..LIMIT ||
            (value.original || value.digest.isNotEmpty()) && !hex.matches(value.digest)) return false
        val session = sessions.getOrPut(peer) { Session() }
        if (id in session.blocked) return false
        val old = session.files[id]
        if (old?.original == true) {
            if (!value.original) return false
            if (old.digest != value.digest) {
                block(peer, id)
                return false
            }
        }
        return attempt {
            val path = directory(create = true) ?: return false
            val nonce = ByteArray(12).also(random::nextBytes)
            val encrypted = cipher(Cipher.ENCRYPT_MODE, session.key, nonce, peer, id,
                value.original, value.digest).doFinal(value.bytes)
            val size = value.bytes.size
            if (encrypted.size != size + TAG_SIZE) return false
            val file = path.resolve(UUID.randomUUID().toString())
            val next = Entry(file, size, nonce, encrypted.copyOfRange(size, encrypted.size),
                value.original, value.digest)
            // Publish by swapping the in-memory index only after close succeeds.
            // CREATE_NEW never truncates another entry, even on a name collision.
            val output = Files.newOutputStream(file, CREATE_NEW, WRITE)
            try {
                output.use { it.write(encrypted, 0, size) }
            } catch (_: Exception) {
                remove(file)
                return false
            }
            session.files[id] = next
            if (old != null) remove(old.file)
            true
        } == true
    }

    fun read(peer: String, id: String): Payload? {
        if (!valid(peer, id)) return null
        val session = sessions[peer] ?: return null
        if (id in session.blocked) return null
        val entry = session.files[id] ?: return null
        // A damaged original must not prevent a later healthy JPEG from
        // being stored. Ordinary I/O failures are retryable, not proof of loss.
        fun damaged(): Payload? {
            session.files.remove(id)
            remove(entry.file)
            return null
        }
        return attempt {
            if (directory() == null) return null
            if (Files.notExists(entry.file, NOFOLLOW_LINKS)) return damaged()
            if (!Files.isRegularFile(entry.file, NOFOLLOW_LINKS)) return null
            // Never allocate from the on-disk length, or expose unauthenticated plaintext.
            val encrypted = Files.newByteChannel(entry.file, READ, NOFOLLOW_LINKS).use { input ->
                if (input.size() != entry.size.toLong()) return@use null
                val bytes = ByteArray(entry.size + TAG_SIZE)
                val buffer = ByteBuffer.wrap(bytes, 0, entry.size)
                while (buffer.hasRemaining()) if (input.read(buffer) <= 0) return null
                entry.tag.copyInto(bytes, entry.size)
                bytes
            } ?: return damaged()
            val decoder = cipher(Cipher.DECRYPT_MODE, session.key, entry.nonce, peer, id,
                entry.original, entry.digest)
            try {
                Payload(decoder.doFinal(encrypted), entry.original, entry.digest)
            } catch (_: BadPaddingException) {
                // Includes AEADBadTagException. Never pass unverified data to a decoder.
                damaged()
            }
        }
    }
}
