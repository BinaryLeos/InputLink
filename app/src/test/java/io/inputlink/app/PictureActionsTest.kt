package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class PictureActionsTest {
    private val ticket = PreviewTicket("subscription", "field", "epoch", 5L)
    private val access = ImageAccess("a".repeat(32), canPreview = true, canRemove = true)

    @Test fun aScopedReadTracksTheVerifiedImageThroughPartialFramesWithoutReissuingIt() {
        val scope = ticket.copy(peer = "pc", pinnedScope = "4".repeat(32))
        val sibling = access.copy(id = "b".repeat(32))
        val view = ImageRequest(scope, null, 1, access.id, false)
        val request = view.request
        var rows = listOf(sibling, access)
        val lookup = { _: Int?, index: Int -> rows.getOrNull(index) }
        assertTrue(view.revalidate(scope, lookup))
        rows = listOf(access)
        assertTrue(view.revalidate(scope.copy(revision = 6), lookup))
        assertEquals(0, view.index)
        assertTrue(view.accepts(access.id, request, "preview"))
        assertEquals(0, view.retry(scope, rows.first())!!.index)
        rows = listOf(sibling, access)
        assertTrue(view.revalidate(scope, lookup))
        assertEquals(1, view.index)
        rows = listOf(access, access)
        assertFalse(view.revalidate(scope, lookup))
        rows = listOf(sibling)
        assertFalse(view.revalidate(scope, lookup))
        rows = listOf(access.copy(canPreview = false))
        assertFalse(view.revalidate(scope, lookup))
        rows = listOf(access)
        assertFalse(view.revalidate(scope.copy(id = "another"), lookup))
        assertEquals(1, view.index)
    }

    @Test fun shiftedRemovalLegacyAndInlineRequestsCannotFollowAnotherIndex() {
        val scope = ticket.copy(peer = "pc", pinnedScope = "4".repeat(32))
        for (op in listOf(ImageRequest(scope, null, 1, access.id, true),
            ImageRequest(ticket, null, 1, access.id, false), ImageRequest(ticket, 3, -1, access.id, false))) {
            val original = op.index
            assertFalse(op.revalidate(op.ticket) { pos, i -> access.takeIf { pos == null && i == 0 } })
            assertEquals(original, op.index)
        }
        assertNull(pinnedImageIndex("") { _, _ -> ImageAccess() })
    }

    @Test fun removeAlwaysRequiresAPinnedItemWithTheCurrentTicketAndExplicitPermission() {
        val op = ImageRequest(ticket, null, 0, access.id, true)
        assertTrue(op.valid(ticket, access))
        assertFalse(op.valid(null, access))
        assertFalse(op.valid(ticket, null))
        assertFalse(op.valid(ticket, access.copy(canRemove = false)))
        assertFalse(op.valid(ticket, access.copy(id = "b".repeat(32))))
        assertFalse(op.valid(ticket.copy(lease = "changed"), access))
        assertFalse(op.valid(ticket.copy(id = "changed"), access))
        assertFalse(op.valid(ticket.copy(epoch = "changed"), access))
        assertFalse(op.valid(ticket.copy(revision = 6), access))
        assertFalse(ImageRequest(ticket, 0, -1, access.id, true).valid(ticket, access))
        assertFalse(ImageRequest(ticket, null, 0, "", true).valid(ticket, access.copy(id = "")))
    }

    @Test fun aReplyIsBoundToItsExactActionAndOneImage() {
        val view = ImageRequest(ticket, 1, -1, access.id, false)
        val remove = ImageRequest(ticket, null, 0, access.id, true)
        assertTrue(view.valid(ticket, access))
        assertFalse(view.valid(ticket, access.copy(canPreview = false)))
        assertTrue(view.accepts(access.id, view.request, "preview"))
        assertFalse(view.accepts(access.id, view.request, "removed"))
        assertTrue(remove.accepts(access.id, remove.request, "removed"))
        assertFalse(remove.accepts(access.id, remove.request, "preview"))
        assertFalse(remove.accepts(access.id, view.request, "removed"))
        assertFalse(remove.accepts("changed", remove.request, "removed"))
        assertFalse(remove.accepts(access.id, remove.request, "ok"))
        assertTrue(view.accepts(access.id, view.request, "changed"))
        assertTrue(remove.accepts(access.id, remove.request, "failed"))
    }

    @Test fun onlyScopedReadsSurviveCaretChangesAndRepliesStillMatchTheOriginalRequest() {
        val first = ticket.copy(peer = "pc", pinnedScope = "4".repeat(32))
        val moved = first.copy(epoch = "moved", revision = 6L)
        val view = ImageRequest(first, null, 0, access.id, false)
        assertTrue(view.valid(moved, access))
        assertFalse(view.ticket.matches(moved.lease, moved.id, moved.epoch, moved.revision))
        assertFalse(ImageRequest(first, null, 0, access.id, true).valid(moved, access))
        assertFalse(ImageRequest(ticket, null, 0, access.id, false).valid(ticket.copy(revision = 6L), access))
        for (other in listOf(null, moved.copy(peer = "other"), moved.copy(lease = "new"),
            moved.copy(id = "new"), moved.copy(pinnedScope = "5".repeat(32)), ticket)) {
            assertFalse(view.valid(other, access))
            assertNull(view.retry(other, access))
        }
        assertNull(view.retry(moved, access.copy(canPreview = false)))
        assertNull(view.retry(moved, access.copy(id = "b".repeat(32))))
        assertNull(view.retry(moved, null))
    }

    @Test fun retriesAreBoundedWithFreshTokensAndNeverReplayClipboardOrRemove() {
        val first = ticket.copy(peer = "pc", pinnedScope = "4".repeat(32))
        val moved = first.copy(epoch = "moved")
        val view = ImageRequest(first, null, 0, access.id, false)
        for (status in listOf("timeout", "removed", "preview", "unexpected"))
            assertFalse(view.canRetry(status))
        for (op in listOf(ImageRequest(first, null, 0, access.id, true),
            ImageRequest(ticket, 0, -1, access.id, false), ImageRequest(ticket, null, 0, access.id, false))) {
            assertFalse(op.canRetry("failed"))
            assertFalse(op.canRetry("changed"))
            assertNull(op.retry(op.ticket, access))
        }
        assertTrue(view.canRetry("changed"))
        val second = view.retry(moved, access)!!
        assertEquals(moved, second.ticket)
        assertFalse(second.accepts(access.id, view.request, "preview"))
        assertTrue(second.canRetry("failed"))
        val third = second.retry(moved, access)!!
        assertFalse(third.accepts(access.id, second.request, "preview"))
        assertFalse(third.canRetry("failed"))
        assertFalse(third.canRetry("changed"))
        assertNull(third.retry(moved, access))
    }

    @Test fun rejectOversizedTruncatedAndNonJpegDetailsBeforeDecoding() {
        val jpeg = byteArrayOf(-1, -40, -1, 5, -1, -39)
        val base64 = Base64.getEncoder()
        assertArrayEquals(jpeg, detailBytes(base64.encodeToString(jpeg)))
        for (bad in listOf("", "not-jpeg", "AAAAAAAA", "a".repeat(2 * 1024 * 1024 + 4),
            base64.encodeToString(jpeg.copyOf(5)))) {
            assertThrows(IllegalArgumentException::class.java) { detailBytes(bad) }
        }
    }

    @Test fun onlyTheSameDeviceAndFieldCanReusePicturesAfterThePicker() {
        val cache = LocalPictures<String>(100) { it.length }
        cache.add("0", "unbound", 0)
        assertNull(cache["0"])
        cache.bind("phone", "field")
        cache.add("a", "one", 0)
        cache.bind("phone", "field")
        cache.add("b", "two", 1000)
        assertEquals("one", cache["a"])
        assertEquals("two", cache["b"])
        assertEquals(180000L, cache.nextExpiry)
        cache.expire(180000)
        assertNull(cache["a"])
        assertEquals("two", cache["b"])
        cache.bind("phone", "other")
        assertNull(cache["b"])
        cache.add("c", "three", 190000)
        cache.bind("other", "other")
        assertNull(cache["c"])
        cache.add("d", "four", 200000)
        cache.clear()
        assertNull(cache["d"])
    }

    @Test fun localPicturesAreBoundedByBytesAndCount() {
        val cache = LocalPictures<String>(12) { it.length }
        cache.bind("device", "field")
        repeat(9) { cache.add(it.toString(), "A", it.toLong()) }
        assertNull(cache["0"])
        assertEquals("A", cache["1"])
        cache.add("large", "0123456789", 100)
        assertNull(cache["6"])
        assertEquals("A", cache["7"])
        assertEquals("0123456789", cache["large"])
        cache.add("huge", "x".repeat(13), 101)
        assertNull(cache["huge"])
    }

    @Test fun onlyRealRolesAreRestored() {
        assertEquals("send", savedRole("send"))
        assertEquals("receive", savedRole("receive"))
        assertEquals("", savedRole(""))
        assertEquals("", savedRole(null))
        assertEquals("", savedRole("unknown"))
    }
}
