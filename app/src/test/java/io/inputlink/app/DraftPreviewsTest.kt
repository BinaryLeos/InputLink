package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class DraftPreviewsTest {
    private val original = PreviewTicket("lease", "field", "epoch", 6L)
    private val body = "🙂甲$PICTURE${PICTURE}乙"
    private var current: PreviewTicket? = original
    private val worker = ArrayDeque<() -> Unit>()
    private val main = ArrayDeque<() -> Unit>()
    private var calls = 0
    private var changes = 0

    private class Photo(val id: Int)
    private val images = DraftPreviews({ current }, { worker.add(it) }, { main.add(it) }, { bytes, _ ->
        calls++
        val id = bytes[3].toInt()
        require(id != 9) // Simulate a decoder rejection.
        val width = when (id) { 7 -> 768; 8 -> 769; else -> 32 }
        PreviewImage(Photo(id), width, width)
    }, { changes++ })

    // The decoder is injected so all queue and boundary cases run on a JVM.
    private fun source(id: Int, pos: Int = -1, size: Int = 6): PreviewSource {
        val bytes = ByteArray(size)
        bytes[0] = 0xff.toByte()
        bytes[1] = 0xd8.toByte()
        bytes[2] = 0xff.toByte()
        bytes[3] = id.toByte()
        bytes[size - 2] = 0xff.toByte()
        bytes[size - 1] = 0xd9.toByte()
        return PreviewSource(pos, Base64.getEncoder().encodeToString(bytes))
    }

    private fun drain() {
        while (worker.isNotEmpty() || main.isNotEmpty()) {
            worker.removeFirstOrNull()?.invoke()
            main.removeFirstOrNull()?.invoke()
        }
    }

    private fun receive(vararg sources: PreviewSource, mixed: Boolean = false) {
        images.receive(original, if (mixed) body else "plain", mixed, sources.toList())
        drain()
    }

    @Test fun allTicketFieldsAndIntegerRevisionMustMatch() {
        assertTrue(original.matches("lease", "field", "epoch", 6))
        assertTrue(original.matches("lease", "field", "epoch", 6L))
        assertFalse(original.matches("stale", "field", "epoch", 6))
        assertFalse(original.matches("lease", 5, "epoch", 6))
        assertFalse(original.matches("lease", "field", "other", 6))
        for (bad in listOf(null, "6", false, -1, 5, 7, 6.0))
            assertFalse(original.matches("lease", "field", "epoch", bad))
    }

    @Test fun pinnedOrderAndImageReferencesSurviveCursorUpdatesAndReordering() {
        receive(source(3), source(1))
        val before = images.pinned
        assertEquals(listOf(3, 1), before.map { it.id })
        images.after(Patch(0, 0, "", 1, 1))
        receive(source(3), source(1))
        assertEquals(1, changes)
        receive(source(1), source(3), source(1))
        assertEquals(2, calls)
        assertSame(before[1], images.pinned[0])
        assertSame(before[0], images.pinned[1])
        assertSame(before[1], images.pinned[2])
        assertNull(images.inline(-1))
        receive()
        assertTrue(images.pinned.isEmpty())
    }

    @Test fun identicalPixelsNeverShareIdentityOrRemovalPermission() {
        val data = source(3).data
        val first = ImageAccess("a".repeat(32), canRemove = true)
        val second = ImageAccess("b".repeat(32), canPreview = true)
        receive(PreviewSource(-1, data, first), PreviewSource(-1, data, second))
        assertSame(images.pinned[0], images.pinned[1])
        assertEquals(first, images.access(null, 0))
        assertEquals(second, images.access(null, 1))
        assertNull(images.access(null, 2))
        receive(PreviewSource(-1, data, second), PreviewSource(-1, data, first.copy(canRemove = false)))
        assertEquals(second, images.access(null, 0))
        assertFalse(images.access(null, 1)!!.canRemove)
        assertEquals(1, calls)
        receive(PreviewSource(-1, data, first), PreviewSource(-1, data, first))
        assertTrue(images.pinned.isEmpty())
    }

    @Test fun inlineTransferFollowsItsObjectAndInvalidIdentifiersCannotBind() {
        val data = source(2).data
        val access = ImageAccess("f".repeat(32), canPreview = true,
            transfer = "254b525e-cd59-4966-ad87-b91ea91600f5")
        receive(PreviewSource(3, data, access), mixed = true)
        val before = Mirror(body, 3, 3)
        val after = Mirror(body, 3, 4)
        val old = MixedDraft("first", mapOf(3 to access.transfer))
        val next = old.copy(epoch = "second")
        assertTrue(images.canKeep(before, after, true, old, next))
        assertFalse(images.canKeep(before, after, true, old, null))
        assertFalse(images.canKeep(before, before, true, old, next))
        assertFalse(images.canKeep(before, after.copy(text = body + "!"), true, old, next))
        assertFalse(images.canKeep(before, after, true, old, next.copy(objects = mapOf(3 to "new"))))
        images.after(Patch(2, 2, "🙂", 4, 4))
        assertNull(images.access(3, -1))
        assertEquals(access, images.access(5, -1))
        receive(PreviewSource(3, data, access.copy(id = "bad")), mixed = true)
        assertNull(images.inline(3))
        receive(PreviewSource(-1, data, access.copy(transfer = "short")))
        assertTrue(images.pinned.isEmpty())
        receive(PreviewSource(-1, data, access), PreviewSource(-1, data, access.copy(id = "1".repeat(32))))
        assertTrue(images.pinned.isEmpty())
    }

    @Test fun mixedImagesUseUtf16AndTrackOnlyTheRemainingObjects() {
        receive(source(1, 3), source(2, 4), mixed = true)
        val second = images.inline(4)
        assertEquals(2, second?.id)
        assertTrue(images.pinned.isEmpty())
        images.after(Patch(2, 2, "🌟", 4, 4))
        assertNull(images.inline(3))
        assertEquals(1, images.inline(5)?.id)
        images.after(Patch(5, 6, "", 5, 5))
        assertSame(second, images.inline(5))
        assertNull(images.inline(6))
        images.clear()
        assertNull(images.inline(5))
    }

    @Test fun wrongPositionDuplicateAndExcessRowsAreRejectedBeforeDecoding() {
        receive(source(1, 2), mixed = true)
        receive(source(1, 3), source(2, 3), mixed = true)
        receive(source(1), mixed = true)
        receive(source(1, 3))
        receive(*Array(9) { source(1) })
        receive(source(1, size = 131073))
        receive(*Array(5) { source(1, size = 131072) })
        assertEquals(0, calls)
        receive(*Array(4) { source(1, size = 131072) })
        assertEquals(4, images.pinned.size)
        assertEquals(1, calls)
    }

    @Test fun corruptedFramesNeverPublishPartialImages() {
        receive(source(1))
        for (bad in listOf("not-json", "AAAAAAAA", "/////w==", source(2).data.dropLast(1))) {
            receive(source(1), PreviewSource(-1, bad))
            assertTrue(images.pinned.isEmpty())
        }
        receive(source(1), source(9))
        assertTrue(images.pinned.isEmpty())
        receive(source(8))
        assertTrue(images.pinned.isEmpty())
        receive(*Array(5) { source(7) })
        assertTrue(images.pinned.isEmpty())
        assertEquals(589824, previewPixels(768, 768, 589824))
        assertThrows(IllegalArgumentException::class.java) { previewPixels(768, 768, 589823) }
        assertThrows(IllegalArgumentException::class.java) { previewPixels(0, 1, 100) }
    }

    @Test fun busyDecoderOnlyKeepsOneLatestFrame() {
        images.receive(original, "", false, listOf(source(1)))
        worker.removeFirst().invoke()
        repeat(100) { images.receive(original, "", false, listOf(source(2))) }
        images.receive(original, "", false, listOf(source(3)))
        assertTrue(worker.isEmpty())
        assertEquals(1, main.size)
        drain()
        assertEquals(2, calls)
        assertEquals(1, changes)
        assertEquals(3, images.pinned.single().id)
    }

    @Test fun clearRevisionAndLateResultsCannotRestoreAnOldDraft() {
        for (next in listOf(null, original.copy(lease = "new"), original.copy(id = "next"),
            original.copy(epoch = "new"), original.copy(revision = 7))) {
            current = original
            images.receive(original, "", false, listOf(source(2)))
            worker.removeFirst().invoke()
            current = next
            receive(source(3))
            assertTrue(images.pinned.isEmpty())
        }
        current = original
        images.receive(original, "", false, listOf(source(1)))
        worker.removeFirst().invoke()
        images.clear()
        drain()
        assertTrue(images.pinned.isEmpty())
        images.receive(original, body, true, listOf(source(1, 3)))
        worker.removeFirst().invoke()
        images.after(Patch(3, 4, "", 3, 3))
        drain()
        assertNull(images.inline(3))
        assertEquals(0, changes)
    }

    @Test fun emptyOrMalformedSnapshotCancelsPendingDecodes() {
        for (rows in listOf(emptyList(), null, listOf(source(2, 1)))) {
            images.receive(original, "", false, listOf(source(1)))
            images.receive(original, "", false, listOf(source(2)))
            images.receive(original, "", false, rows)
            drain()
            assertTrue(images.pinned.isEmpty())
        }
        assertEquals(0, calls)
    }
}
