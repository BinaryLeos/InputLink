package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class PictureActionsTest {
    private val ticket = PreviewTicket("subscription", "field", "epoch", 5L)
    private val access = ImageAccess("a".repeat(32), canPreview = true, canRemove = true)

    @Test fun aSourceIsNotAnActionTicketAndUnknownSourcesCannotBorrowPermissions() {
        val field = ticket.copy(peer = "pc", pinnedScope = "4".repeat(32))
        val source = access.copy(sourceId = "1".repeat(64))
        val moved = source.copy(id = "b".repeat(32))
        assertTrue(source.sameRender(moved))
        assertFalse(source.sameRender(moved, sharedSource = true))
        assertTrue(source.sameRender(source, sharedSource = true))
        assertFalse(source.sameRender(source.copy(sourceId = "2".repeat(64))))
        for (remove in listOf(false, true)) {
            val op = ImageRequest(field, null, 0, source.id, remove, source = source)
            assertTrue(op.valid(field, source))
            assertFalse(op.valid(field, moved))
            assertFalse(op.valid(field, source.copy(sourceId = "2".repeat(64))))
            assertFalse(op.valid(field, source.copy(sourceId = "")))
            assertFalse(op.valid(field, access))
            val unknown = source.copy(sourceId = "")
            assertFalse(ImageRequest(field, null, 0, source.id, remove, source = unknown).valid(field, unknown))
        }
        val local = moved.copy(canPreview = false)
        val read = ImageRequest(field, null, 1, local.id, false, source = local, cachedOnly = true)
        assertTrue(read.valid(field, local))
        assertFalse(read.canRetry("failed"))
        assertNull(read.retry(field, local))
        assertThrows(IllegalStateException::class.java) { read.frame() }
        assertFalse(ImageRequest(field, null, 1, local.id, false, source = local).valid(field, local))
    }

    @Test fun requestAndRetryCannotFollowAReplacementWithTheSameDisplayedPixels() {
        val field = ticket.copy(peer = "pc", pinnedScope = "4".repeat(32))
        val original = access.copy(transfer = "254b525e-cd59-4966-ad87-b91ea91600f5", contentSha256 = "a".repeat(64))
        val replacement = original.copy(transfer = "354b525e-cd59-4966-ad87-b91ea91600f5")
        for (remove in listOf(false, true)) {
            val op = ImageRequest(field, null, 0, original.id, remove, source = original)
            assertTrue(op.valid(field, original))
            assertFalse(op.valid(field, replacement))
            assertFalse(op.valid(field, original.copy(contentSha256 = "b".repeat(64))))
            assertNull(op.retry(field, replacement))
            if (!remove) assertFalse(op.retry(field, access)!!.valid(field, replacement))
        }
    }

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
        val field = ticket.copy(peer = "phone")
        val id = "254b525e-cd59-4966-ad87-b91ea91600f5"
        val other = "254b525e-cd59-4966-ad87-b91ea91600f6"
        fun read(id: String) = cache.lookup(field, null, null, id)
        assertFalse(cache.add(field, id, "unbound", "a".repeat(64), null))
        cache.bind("phone", "field")
        assertTrue(cache.add(field, id, "one", "a".repeat(64), null))
        cache.bind("phone", "field")
        assertTrue(cache.add(field, other, "two", "b".repeat(64), null))
        cache.observeMixed(listOf(id, other))
        assertEquals("one", read(id))
        assertEquals("two", read(other))
        assertNull(cache.lookup(field, null, access.copy(transfer = other), id))
        cache.observeMixed(listOf(other))
        assertNull(read(id))
        assertEquals("two", read(other))
        cache.bind("phone", "other")
        assertNull(read(other))
        cache.add(field, id, "three", "c".repeat(64), null)
        cache.bind("other", "other")
        assertNull(read(id))
        assertFalse(cache.add(field, other, "four", "d".repeat(64), null))
        cache.clear()
        assertNull(read(other))
    }

    @Test fun localPicturesAreBoundedByBytesAndCount() {
        val cache = LocalPictures<String>(12) { it.length }
        cache.bind("device", "field")
        val field = ticket.copy(peer = "device")
        fun id(n: Int) = java.util.UUID(0, n.toLong()).toString()
        fun read(n: Int) = cache.lookup(field, null, null, id(n))
        fun add(n: Int, text: String) = cache.add(field, id(n), text, "%064x".format(n), null)
        repeat(9) { assertTrue(add(it, "A")) }
        assertNull(read(0))
        assertEquals("A", read(1))
        assertTrue(add(9, "0123456789"))
        assertNull(read(6))
        assertEquals("A", read(1)) // Last read survives eviction.
        assertEquals("0123456789", read(9))
        assertFalse(add(10, "x".repeat(13)))
        assertNull(read(10))
    }

    @Test fun onlyRealRolesAreRestored() {
        assertEquals("send", savedRole("send"))
        assertEquals("receive", savedRole("receive"))
        assertEquals("", savedRole(""))
        assertEquals("", savedRole(null))
        assertEquals("", savedRole("unknown"))
    }
}
