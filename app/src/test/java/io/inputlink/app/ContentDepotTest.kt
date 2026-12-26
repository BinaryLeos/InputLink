package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ContentDepotTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root get() = File(temporary.root, "attachments")

    @Test fun refusalImmediatelyHidesContentBeforeWorkerDeletesFile() {
        val file = AttachmentCache.create(root).apply { writeText("test") }
        val item = AttachmentCache.prepare(root, file, "test.txt", "text/plain")
        assertEquals(item, AttachmentCache.lookup(root, file.name))
        AttachmentCache.withdraw(item)
        assertNull(AttachmentCache.lookup(root, file.name))
        AttachmentCache.discardUnpublished(root, file)
        assertFalse(file.exists())
    }

    @Test fun readersSeeMetadataDuringAndAfterCommitButNeverDuringTransfer() {
        val file = AttachmentCache.create(root)
        assertNotEquals(file, AttachmentCache.create(root))
        file.writeText("test")
        assertNull(AttachmentCache.lookup(root, file.name))
        val item = AttachmentCache.prepare(root, file, "照片 1.png", "IMAGE/PNG")
        assertEquals("照片 1.png", item.name)
        assertEquals("image/png", item.mime)
        assertEquals(item, AttachmentCache.lookup(root, file.name))
        AttachmentCache.save(item)
        assertEquals(item, AttachmentCache.lookup(root, file.name))
        assertEquals(4L, AttachmentCache.lookup(root, file.name)?.file?.length())
        assertFalse(file.path.contains(item.name))
    }

    @Test fun rejectsForeignFilesInvalidTokensAndNonConcreteMimeTypes() {
        val other = temporary.newFile("foreign")
        assertThrows(IllegalArgumentException::class.java) {
            AttachmentCache.prepare(root, other, "foreign", "image/png")
        }
        for (invalid in listOf("../foreign", "%2e%2e/foreign", "/absolute", "0".repeat(32) + ".info")) {
            assertNull(AttachmentCache.lookup(root, invalid))
        }
        val file = AttachmentCache.create(root).apply { writeText("test") }
        for (invalid in listOf("image/*", "*/*", "no-subtype", "image/a/b", "a/b\nimage/c")) {
            assertThrows(IllegalArgumentException::class.java) {
                AttachmentCache.prepare(root, file, "test", invalid)
            }
        }
        val item = AttachmentCache.prepare(root, file, "../隐藏\\报告\u202e\n.pdf", "application/pdf; x=1")
        assertEquals("报告.pdf", item.name)
        assertEquals("application/pdf", item.mime)
        AttachmentCache.discard(file)
        assertFalse(file.exists())
        assertNull(AttachmentCache.lookup(root, file.name))
    }

    @Test fun expiryDeniesReadsBeforeCleanupAndRemovesMetadata() {
        val file = AttachmentCache.create(root).apply { writeText("test") }
        AttachmentCache.save(AttachmentCache.prepare(root, file, "download.pdf", "application/pdf"))
        assertTrue(file.setLastModified(System.currentTimeMillis() - AttachmentCache.LIFETIME - 1000))
        assertNull(AttachmentCache.lookup(root, file.name))
        assertEquals(listOf(file.name), AttachmentCache.clean(root))
        assertTrue(root.list().isNullOrEmpty())
    }

    @Test fun concurrentTransfersReserveTheirMaximumSize() {
        val files = List(4) { AttachmentCache.create(root) }
        assertThrows(IOException::class.java) { AttachmentCache.create(root) }
        repeat(2) { i ->
            files[i].writeText("test")
            AttachmentCache.save(AttachmentCache.prepare(root, files[i], "a.jpg", "image/jpeg"))
        }
        assertTrue(AttachmentCache.create(root).exists())
    }

    @Test fun evenTinyFilesCannotExhaustTheCacheDirectory() {
        repeat(64) {
            val file = AttachmentCache.create(root).apply { writeText("test") }
            AttachmentCache.save(AttachmentCache.prepare(root, file, "test", "text/plain"))
        }
        assertThrows(IOException::class.java) { AttachmentCache.create(root) }
    }

    @Test fun invalidOfferCleanupCannotRemovePublishedItemsOrExternalFiles() {
        val staged = AttachmentCache.create(root)
        assertThrows(IllegalArgumentException::class.java) {
            AttachmentCache.prepare(root, staged, "empty", "text/plain")
        }
        AttachmentCache.discardUnpublished(root, staged)
        assertFalse(staged.exists())
        val foreign = temporary.newFile("outside")
        AttachmentCache.discardUnpublished(root, foreign)
        assertTrue(foreign.exists())
        val file = AttachmentCache.create(root).apply { writeText("test") }
        val item = AttachmentCache.prepare(root, file, "ok", "text/plain")
        AttachmentCache.discardUnpublished(root, file)
        assertTrue(file.exists())
        AttachmentCache.save(item)
        AttachmentCache.discardUnpublished(root, file)
        assertTrue(file.exists())
    }
}
