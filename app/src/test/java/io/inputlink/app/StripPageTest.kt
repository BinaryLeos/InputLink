package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class StripPageTest {
    private val id = "1".repeat(32)
    private val transfer = "00000000-1111-2222-3333-444444444444"
    private val digest = "a".repeat(64)
    private val disk = "2".repeat(64)

    @Test fun aFlingRequestsTheFarEndEvenAfterBouncingAtTheEdge() {
        val head = StripPage.parse(id, 8, (0..4).toList())!!
        val tail = StripPage.parse(id, 8, (3..7).toList())!!
        for (width in 270..410) {
            val end = 8 * 76 - width
            assertEquals(7, head.afterDrag(0, end, width, 76)?.index)
            assertEquals(7, head.afterDrag(0, end + 16, width, 76)?.index)
            assertEquals(0, tail.afterDrag(end, -3, width, 76)?.index)
            assertNull(head.afterDrag(0, -16, width, 76))
            assertNull(tail.afterDrag(end, end + 15, width, 76))
        }
    }

    @Test fun pagesUseGlobalIndicesAcrossBothEnds() {
        val a = StripPage.parse(id, 7, (0..4).toList())!!
        assertNull(a.missing(0, 4, true))
        assertEquals(5, a.missing(2, 5, true)?.index)
        val swipe = a.missing(2, 6, true)!!
        assertEquals(6, swipe.index)
        assertTrue(a.canRequest(swipe))
        val b = StripPage.parse(id, 7, (2..6).toList())!!
        assertEquals(3, b.row(5))
        assertEquals(5, b.slot(3).index)
        assertFalse(b.canRequest(swipe))
        assertEquals(0, b.missing(0, 4, false)?.index)
        assertFalse(b.canRequest(StripSlot("b".repeat(32), 7, 0)))
        assertFalse(b.canRequest(StripSlot(id, 6, 0)))
    }

    @Test fun noPageDriftOrImplicitReorder() {
        for (total in 1..64) for (start in 0 until total) {
            val indices = (start until minOf(total, start + 8)).toList()
            val page = StripPage.parse(id, total, indices)!!
            indices.forEachIndexed { i, absolute ->
                assertEquals(absolute, page.slot(i).index)
                assertEquals(i, page.row(absolute))
                assertFalse(page.canRequest(page.slot(i)))
            }
            assertNull(page.missing(indices.first(), indices.last(), true))
            assertNull(page.missing(indices.first(), indices.last(), false))
            assertFalse(page.canRequest(StripSlot(id, total, -1)))
            assertFalse(page.canRequest(StripSlot(id, total, total)))
            if (indices.last() < total - 1) assertEquals(total - 1, page.missing(0, 100, true)?.index)
            if (start > 0) assertEquals(0, page.missing(-1, total, false)?.index)
        }
    }

    @Test fun rejectsMalformedPages() {
        for (bad in listOf(null, 65, -1, 0L, true, "4")) assertNull(StripPage.parse(id, bad, listOf(0)))
        for (bad in listOf(listOf(0,0), listOf(2,1), listOf(-1), listOf(4), listOf(null), listOf(1.0)))
            assertNull(StripPage.parse(id, 4, bad))
        assertNull(StripPage.parse("", 1, listOf(0)))
        assertNull(StripPage.parse(id, 10, (0..8).toList()))
        assertNotNull(StripPage.parse(id, 64, listOf(57, 61, 63)))
    }

    @Test fun changedPositionDoesNotChangeIdentityOrGrantActions() {
        val a = ImageAccess(diskId = disk, sourceId = digest, strip = StripSlot(id, 8, 5))
        val b = a.copy(strip = StripSlot("2".repeat(32), 7, 4))
        assertTrue(a.compatibleSource(b))
        assertNotEquals(a, b)
        assertFalse(b.allows(false, true))
        assertFalse(b.allows(true, true))
        assertFalse(a.compatibleSource(b.copy(diskId = digest)))
    }

    @Test fun acceptOnlyAnExactPastedImageReceipt() {
        assertEquals(disk, sentPictureId(true, transfer, digest, digest, disk))
        assertNull(sentPictureId(false, transfer, digest, digest, disk))
        assertNull(sentPictureId(true, "", digest, digest, disk))
        assertNull(sentPictureId(true, transfer, digest, disk, disk))
        assertNull(sentPictureId(true, transfer, "", "", disk))
        for (bad in listOf(null, "", disk + "0", "Z".repeat(64), 9))
            assertNull(sentPictureId(true, transfer, digest, digest, bad))
    }
}
