package io.inputlink.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * InputLink v1: one UTF-8 JSON object per frame, preceded by its 32-bit
 * big-endian byte length. String escaping can expand 512 KiB of text sixfold.
 */
internal object LanWire {
    const val MAX_FRAME = 4 * 1024 * 1024
    val idPattern = Regex("[0-9a-f]{64}")
    private val random = SecureRandom()
    private const val HEX = "0123456789abcdef"

    fun write(output: DataOutputStream, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..MAX_FRAME) throw IOException("Invalid frame size")
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    fun read(input: DataInputStream, limit: Int = MAX_FRAME): String {
        val count = input.readInt()
        if (count !in 1..limit) throw IOException("Invalid frame size")
        val bytes = ByteArray(count)
        input.readFully(bytes)
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }

    fun fingerprint(bytes: ByteArray) = digest(bytes).hex()
    fun nonce() = ByteArray(32).apply { random.nextBytes(this) }.hex()

    // Both ends commit before revealing a fresh nonce. Numeric comparison is
    // bound to this attempt and to both authenticated TLS certificate identities.
    fun commitment(id: String, nonce: String) =
        fingerprint("InputLink/1/commit:$id:$nonce".toByteArray(Charsets.US_ASCII))

    fun pairingCode(client: String, server: String, clientNonce: String, serverNonce: String): String {
        val transcript = "InputLink/1/verify:$client:$server:$clientNonce:$serverNonce"
        val digits = ByteBuffer.wrap(digest(transcript.toByteArray(Charsets.US_ASCII))).int.toLong() and 0xffffffffL
        return String.format(Locale.ROOT, "%06d", digits % 1_000_000)
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun ByteArray.hex() = buildString(size * 2) {
        for (b in this@hex) {
            append(HEX[(b.toInt() ushr 4) and 15])
            append(HEX[b.toInt() and 15])
        }
    }

    fun name(value: String) = value.filterNot {
        Character.isISOControl(it) || it.category == CharCategory.FORMAT ||
            it.category == CharCategory.LINE_SEPARATOR || it.category == CharCategory.PARAGRAPH_SEPARATOR
    }.trim().take(48).trimEnd { it.isHighSurrogate() }.ifEmpty { "InputLink" }

    fun isLocal(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isMulticastAddress &&
            (address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress ||
                (address.address.size == 16 && address.address[0].toInt() and 0xfe == 0xfc))

    // Discovery and QR values are untrusted. Never look up an arbitrary DNS name.
    fun endpoint(host: String): InetAddress {
        require(host.length in 2..96)
        if (host.contains(':')) {
            val literal = host.substringBefore('%')
            require(literal.count { it == ':' } >= 2 && literal.all { it in "0123456789abcdefABCDEF:." })
            require(host.substringAfter('%', "").all { it.isLetterOrDigit() || it == '-' || it == '_' })
        } else {
            val octets = host.split('.')
            require(octets.size == 4 && octets.all { p ->
                p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() in 0..255
            })
        }
        return InetAddress.getByName(host).also { require(isLocal(it)) }
    }
}
