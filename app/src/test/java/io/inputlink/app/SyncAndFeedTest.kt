package io.inputlink.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SyncAndFeedTest {
    @Test fun concurrentEditInvalidatesPredictedRevisions() {
        val s = MirrorState()
        s.reset(Mirror("123", 1, 2), "a")
        assertTrue(s.accepts("a", 0))
        s.advance(Mirror("1A3", 2, 2))
        assertFalse(s.accepts("a", 0))
        assertTrue(s.accepts("a", 1))
        s.reset(Mirror("1A3", 3, 3), "b")
        s.advance(Mirror("1A3!", 4, 4))
        assertFalse(s.accepts("a", 1))
        assertTrue(s.accepts("b", 1))
        s.reset()
        assertFalse(s.accepts("", 0))
    }

    @Test fun validatesOffsetsInUtf16() {
        val old = Mirror("明天🚅见", 4, 2)
        assertEquals(Mirror("明天早上见", 4, 4), old.after(Patch(2, 4, "早上", 4, 4)))
        assertNull(old.after(Patch(2, 3, "", 2, 2)))
        assertNull(old.after(Patch(1, 2, "", -1, 0)))
        assertNull(old.after(Patch(1, 2, "", 0, 0, 0, 30)))
        assertNull(old.after(Patch(0, 0, "\uD800", 0, 0)))
        assertNull(old.after(Patch(3, 1, "", 0, 0)))
        assertFalse(old.toString().contains("明天"))
    }

    @Test fun onlyReleaseFilesUnderConfiguredEndpoint() {
        val ok = Release(2, "0.2.0", "InputLink-0.2.0.apk", 10L, "a".repeat(64))
        for (file in listOf("../file", "https://other/updates.apk", "InputLink-0.2.1.apk?x")) {
            assertThrows(IllegalArgumentException::class.java) { ok.copy(file = file) }
        }
        assertThrows(IllegalArgumentException::class.java) { ok.copy(code = 0L) }
        assertThrows(IllegalArgumentException::class.java) { ok.copy(size = MAX_APK_SIZE + 1) }
        assertThrows(IllegalArgumentException::class.java) { ok.copy(hash = "not-a-digest") }
    }

    @Test fun rejectsOversizeStreamAndVerifiesDigest() {
        val file = File.createTempFile("inputlink-test-", ".apk")
        try {
            val bytes = "abc".toByteArray()
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                copyUpdate(bytes.inputStream(), file, 3) {})
            assertThrows(FeedException::class.java) { copyUpdate(bytes.inputStream(), file, 2) {} }
        } finally { file.delete() }
    }
}
