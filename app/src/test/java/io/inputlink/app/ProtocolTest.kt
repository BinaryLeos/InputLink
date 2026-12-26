package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    private val valid = "inputlink://pair/1/192.168.12.3/42420/" + "be".repeat(32)

    @Test fun qrAcceptsLocalAddressAndFingerprintOnly() {
        assertEquals(Peer("be".repeat(32), "扫码设备", "192.168.12.3", 42420), PairCode.parse(valid))
        for (v in listOf("localhost", "127.0.0.1", "8.8.8.8", "192.168.1.999", "0.0.0.0")) {
            assertNull(PairCode.parse(valid.replace("192.168.12.3", v)))
        }
        assertNull(PairCode.parse(valid.dropLast(1)))
        assertNull(PairCode.parse(valid.replace("42420", "65536")))
        assertNull(PairCode.parse(valid + "/ignored"))
        assertNull(PairCode.parse(valid.replace("inputlink", "file")))
    }

    @Test fun incomingEditsConstrainedByTarget() {
        val t = Target("one")
        assertTrue(t.permits(Edit("commit", "你好")))
        assertFalse(t.permits(Edit("up")))
        assertTrue(t.copy(multiline = true).permits(Edit("up", select = true)))
        assertFalse(t.permits(Edit("action", "send")))
        assertFalse(t.copy(action = "search").permits(Edit("action", "send")))
        assertTrue(t.copy(action = "send").permits(Edit("action", "send")))
        assertFalse(t.permits(Edit("backspace", count = 0)))
        assertFalse(t.permits(Edit("backspace", count = 257)))
        assertFalse(t.permits(Edit("paste", "字".repeat(100000))))
        assertFalse(t.permits(Edit("unrecognized")))
    }

    @Test fun passwordTargetsNeverAcceptComposingText() {
        for (kind in listOf("password", "pin")) {
            val field = Target("private", kind)
            assertTrue(field.permits(Edit("commit", "1")))
            assertFalse(field.permits(Edit("compose", "1")))
            assertFalse(Edit("commit", "secret").toString().contains("secret"))
        }
    }
}
