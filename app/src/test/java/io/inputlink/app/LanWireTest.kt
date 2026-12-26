package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress

class LanWireTest {
    @Test fun supportsLongTextAndBackToBackFrames() {
        val first = """{"text":"你好 👩‍👩‍👦 𠮷"}"""
        val large = """{"text":"${"汉".repeat(512 * 1024)}"}"""
        val encoded = ByteArrayOutputStream()
        val output = DataOutputStream(encoded)
        LanWire.write(output, first)
        LanWire.write(output, large)
        val input = DataInputStream(ByteArrayInputStream(encoded.toByteArray()))
        assertEquals(first, LanWire.read(input))
        assertEquals(large, LanWire.read(input))
        assertEquals(0, input.available())
    }

    @Test fun rejectsBadLengthsTruncationAndMalformedUtf8() {
        for (length in listOf(-1, 0, 2, Int.MAX_VALUE, LanWire.MAX_FRAME + 1)) {
            val encoded = ByteArrayOutputStream()
            DataOutputStream(encoded).writeInt(length)
            assertThrows(IOException::class.java) {
                LanWire.read(DataInputStream(ByteArrayInputStream(encoded.toByteArray())))
            }
        }
        val malformed = byteArrayOf(0, 0, 0, 1, 0xff.toByte())
        assertThrows(IOException::class.java) {
            LanWire.read(DataInputStream(ByteArrayInputStream(malformed)))
        }
        val largeHello = byteArrayOf(0, 0, 16, 1)
        assertThrows(IOException::class.java) {
            LanWire.read(DataInputStream(ByteArrayInputStream(largeHello)), 4096)
        }
    }

    @Test fun pairingValuesAreBoundToDeviceAndAttempt() {
        val client = LanWire.fingerprint("client".toByteArray())
        val server = LanWire.fingerprint("server".toByteArray())
        val c = "01".repeat(32)
        val s = "02".repeat(32)
        assertTrue(LanWire.idPattern.matches(client))
        assertTrue(LanWire.idPattern.matches(LanWire.nonce()))
        // Shared with docs/transport.md and independently calculated using .NET.
        assertEquals("e92f8d80d9469a49af55c38cef55698ab26cace89faa3590a266bbe7c6169f25",
            LanWire.commitment(client, c))
        assertEquals("5d2ac507eb9eff376eab3795af440f96a989448165ec21dab7f689f4a8d25ef1",
            LanWire.commitment(server, s))
        assertNotEquals(LanWire.commitment(client, c), LanWire.commitment(client, s))
        assertNotEquals(LanWire.commitment(client, c), LanWire.commitment(server, c))
        val code = LanWire.pairingCode(client, server, c, s)
        assertEquals("247196", code)
        assertNotEquals(code, LanWire.pairingCode(client, server, s, c))
        assertNotEquals(code, LanWire.pairingCode(server, client, c, s))
    }

    @Test fun onlyLocalNumericHosts() {
        for (ip in listOf("192.168.1.200", "172.16.1.9", "10.0.2.2", "fd12::1", "fe80::1")) {
            assertTrue(LanWire.isLocal(LanWire.endpoint(ip)))
        }
        for (ip in listOf("0.0.0.0", "224.0.0.251", "8.8.8.8", "::", "2001:4860::8888")) {
            assertFalse(LanWire.isLocal(InetAddress.getByName(ip)))
        }
        for (host in listOf("example.com", "localhost", "8.8.8.8", "10.1", "10.0.256.1", "1.2.3.4:80")) {
            assertThrows(IllegalArgumentException::class.java) { LanWire.endpoint(host) }
        }
    }

    @Test fun namesCannotRenderExtraLinesOrOverrideDirection() {
        assertEquals("我的手机", LanWire.name("  我的\n手\u202E机  "))
        assertEquals("InputLink", LanWire.name("\t\u2029"))
        assertTrue(LanWire.name("手".repeat(47) + "📱").length <= 48)
    }
}
