package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** Simulated endpoints only. No listener, network access, device key or desktop is needed. */
class LanDesktopTest {
    private class Endpoint(remote: Int = 1, local: Int = 2, port: Int = 12345) : Socket() {
        private fun address(last: Int) = InetAddress.getByAddress(byteArrayOf(127, 0, 0, last.toByte()))
        private val peer = address(remote)
        private val bound = InetSocketAddress(address(local), port)
        override fun getInetAddress() = peer
        override fun getLocalSocketAddress() = bound
    }

    private val peer = "ab".repeat(32)
    private val token = "1234abcd".repeat(4)
    private val proof = ("ILV1" + token).toByteArray(Charsets.US_ASCII)
    private val callback: (SSLSocket) -> Unit = { error("Authentication should only hand off the callback") }
    private val control = Endpoint()
    private val video = Endpoint()
    private var time = 50L
    private val discarded = mutableListOf<Socket>()
    private val gate = LanDesktop({ time }) { discarded.add(it) }

    @Test fun requiresAnExplicitRequestAndTheControlEndpoint() {
        assertFalse(gate.begin(control, video))
        assertFalse(gate.expect("", token, callback))
        for (bad in listOf("", token.dropLast(1), token + "0", "x" + token.drop(1), token + "\n"))
            assertFalse(gate.expect(peer, bad, callback))
        assertTrue(gate.expect(peer, token, callback))
        assertFalse(gate.expect(peer, token, callback))
        assertFalse(gate.begin(control, Endpoint(remote = 3)))
        assertFalse(gate.begin(control, Endpoint(local = 3)))
        assertFalse(gate.begin(control, Endpoint(port = 12346)))
        assertTrue(gate.begin(control, video))
        assertFalse(gate.begin(control, Endpoint()))
        assertTrue(gate.opening(video))
        assertNull(gate.claim(Endpoint(), peer, proof))
        assertNull(gate.claim(video, "cd".repeat(32), proof))
        assertNull(gate.claim(video, peer, proof.copyOf(35)))
        assertNull(gate.claim(video, peer, ("ILV2" + token).toByteArray()))
        assertNull(gate.claim(video, peer, ("ILV1" + "f".repeat(32)).toByteArray()))
        gate.finished(video)

        val retry = Endpoint()
        assertTrue(gate.begin(control, retry))
        assertSame(callback, gate.claim(retry, peer, proof))
        assertNull(gate.claim(retry, peer, proof))
        assertFalse(gate.begin(control, Endpoint()))
        gate.expire(retry)
        assertTrue(gate.attached(retry))
        assertTrue(discarded.isEmpty())
        gate.finished(retry)
        assertFalse(gate.begin(control, Endpoint()))
    }

    @Test fun handshakeAndRequestHaveSeparateAbsoluteDeadlines() {
        assertTrue(gate.expect(peer, token, callback))
        assertTrue(gate.begin(control, video))
        time += 4_000
        assertFalse(gate.opening(video))
        assertNull(gate.claim(video, peer, proof))
        gate.expire(video)
        assertEquals(listOf(video), discarded)
        val retry = Endpoint()
        assertTrue(gate.begin(control, retry))
        gate.finished(video)
        gate.expire(video)
        assertTrue(gate.opening(retry))
        gate.finished(retry)
        time += 2_001
        assertFalse(gate.begin(control, Endpoint()))
    }

    @Test fun simultaneousConnectionsCanClaimOnlyOnceAndProofIsCaseSensitive() {
        val mixed = "AbCd".repeat(8)
        val expected = ("ILV1" + mixed).toByteArray()
        assertTrue(gate.expect(peer, mixed, callback))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val go = CountDownLatch(1)
            val candidates = List(4) {
                pool.submit<Socket?> {
                    go.await()
                    Endpoint().takeIf { gate.begin(control, it) }
                }
            }
            go.countDown()
            val winner = candidates.mapNotNull { it.get(3, TimeUnit.SECONDS) }.single()
            assertNull(gate.claim(winner, peer, ("ILV1" + mixed.lowercase()).toByteArray()))
            val claims = List(4) { pool.submit<Boolean> { gate.claim(winner, peer, expected) != null } }
            assertEquals(1, claims.count { it.get(3, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
            gate.cancel()
        }
    }

    @Test fun cancellationAndDisconnectIsolateOldWorkers() {
        assertTrue(gate.expect(peer, token, callback))
        assertTrue(gate.begin(control, video))
        gate.cancel()
        assertNull(gate.claim(video, peer, proof))
        val next = Endpoint()
        val other = "cd".repeat(16)
        assertTrue(gate.expect(peer, other, callback))
        assertTrue(gate.begin(control, next))
        assertNull(gate.claim(next, peer, proof))
        gate.finished(video)
        gate.expire(video)
        assertSame(callback, gate.claim(next, peer, ("ILV1" + other).toByteArray()))
        gate.cancel(permanent = true)
        gate.cancel()
        assertEquals(listOf(video, next), discarded)
        assertFalse(gate.attached(next))
        assertFalse(gate.expect(peer, token, callback))
        assertFalse(gate.begin(control, Endpoint()))
        assertFalse(gate.trackClient(Endpoint()))
    }

    @Test fun clientSocketAlsoEndsWithTheControlConnection() {
        assertTrue(gate.trackClient(video))
        assertFalse(gate.trackClient(Endpoint()))
        video.close()
        val next = Endpoint()
        assertTrue(gate.trackClient(next))
        gate.cancel(permanent = true)
        assertEquals(listOf(next), discarded)
        assertFalse(gate.trackClient(Endpoint()))
    }
}
