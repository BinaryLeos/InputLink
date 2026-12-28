package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class AndroidDesktopTest {
    @Test fun staleConsentCannotAuthorizeAReconnectionOrRestart() {
        val grant = ProjectionGrant()
        assertFalse(grant.matches(0))
        assertFalse(grant.confirm(0))
        val before = grant.begin()
        assertTrue(grant.pending)
        assertFalse(grant.allowed)
        assertEquals(0L, grant.begin())
        grant.clear()
        val after = grant.begin()
        assertNotEquals(before, after)
        assertFalse(grant.confirm(before))
        assertTrue(grant.confirm(after))
        assertTrue(grant.allowed)
        assertFalse(grant.confirm(after))
        assertFalse(grant.pending)
        assertEquals(0L, grant.begin())
        grant.clear()
        assertFalse(grant.matches(after))
        assertFalse(grant.allowed)
        assertFalse(grant.pending)
    }

    private val token = "0123456789abcdef".repeat(2)
    private fun request(size: Int = 6, lease: Any? = "lease", id: Any? = "ticket", proof: Any? = token,
                        start: Any? = true, low: Any? = false) =
        DesktopRequest.parse(size, lease, id, proof, start, low)

    @Test fun onlyTheOwnedRequestCanBeStopped() {
        val current = request(low = true)!!
        val stop = request(start = false)!!
        assertTrue(current.matches(stop))
        assertFalse(current.matches(stop.copy(lease = "new")))
        assertFalse(current.matches(stop.copy(ticket = "replacement")))
        assertFalse(current.matches(stop.copy(token = token.reversed())))
    }

    @Test fun rejectMalformedMediaCommandsWithoutStringCoercion() {
        for (bad in listOf(null, 42, "", "x".repeat(65))) {
            assertNull(request(lease = bad))
            assertNull(request(id = bad))
        }
        for (bad in listOf(null, "false", 1, 0L)) {
            assertNull(request(start = bad))
            assertNull(request(low = bad))
        }
        for (bad in listOf(null, 45, token + "0", token.drop(1), "g".repeat(32), " ".repeat(32)))
            assertNull(request(proof = bad))
        assertNull(request(size = 5))
        assertNull(request(size = 7))
    }
}
