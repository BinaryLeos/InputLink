package io.inputlink.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class PictureArchiveTest {
    @get:Rule val folder = TemporaryFolder()
    private val peer = "a".repeat(64)
    private val other = "b".repeat(64)
    private val digest = "c".repeat(64)
    private val transfer = "254b525e-cd59-4966-ad87-b91ea91600f5"
    private val worker = ArrayDeque<() -> Unit>()
    private val main = ArrayDeque<() -> Unit>()
    private var current: PreviewTicket? = null
    private lateinit var root: File
    private var writes = 0
    private var decodeFails = false
    private val disk by lazy {
        root = folder.newFolder("photos")
        PictureArchive<Int>({ PictureStore(root) }, { worker.add(it) }, { main.add(it) },
            { writes++; byteArrayOf(it.toByte()) }, { if (decodeFails) null else it.bytes.first().toInt() })
    }
    private val images = DraftPreviews({ current }, { worker.add(it) }, { main.add(it) },
        { bytes, _ -> PreviewImage(bytes[3].toInt(), 1, 1) }, {}, detailBudget = 10) { 2 }
    private fun reconnect(n: Int, device: String = peer) {
        images.clear()
        images.archive = disk
        current = PreviewTicket("lease-$n", "doc-$n", "epoch-$n", 0, "%032x".format(n), device)
        images.originals.bind(device, "file-$n")
    }
    private fun source(n: Int, incarnation: Int = 0) = ImageAccess(
        id = "%032x".format(n + 100 * incarnation), canPreview = true, canRemove = true,
        sourceId = "%064x".format(n + 100 * incarnation), diskId = "%064x".format(n))
    private fun drain() {
        while (worker.isNotEmpty() || main.isNotEmpty()) {
            worker.removeFirstOrNull()?.invoke()
            main.removeFirstOrNull()?.invoke()
        }
    }
    private fun frame(vararg entries: ImageAccess) {
        val rows = entries.map {
            PreviewSource(-1, Base64.getEncoder().encodeToString(byteArrayOf(-1,-40,-1,1,-1,-39)), it)
        }
        images.receive(current!!, "", false, rows, "%032x".format(current!!.lease.length))
        drain()
    }
    private fun request(i: Int): ImageRequest {
        val a = images.access(null,i)!!
        return ImageRequest(current!!, null, i, a.id, false, source = a)
    }
    private fun read(i: Int): Int? {
        var result: Int? = null
        images.restore(i, images.access(null,i)!!) { result = it }
        drain()
        return result
    }

    @Test fun verifiedUploadKeepsItsProofWhenTheDiskKeyArrivesAfterTheReceipt() {
        reconnect(1)
        val shown = source(3).copy(transfer = transfer, contentSha256 = digest, diskId = "")
        images.uploaded(transfer, 33, digest, digest)
        frame(source(1), source(2), shown)
        assertFalse(images.verifying)
        assertEquals(33, images.original(null, 2))
        frame(source(1), source(2), source(3))
        assertEquals(33, images.original(null, 2))
        images.clearDetails()
        assertEquals(33, read(2))
    }

    @Test fun exactReceiptStillArchivesAnImageLargerThanTheInMemoryBudget() {
        reconnect(1)
        val tiny = DraftPreviews({ current }, { worker.add(it) }, { main.add(it) },
            { _, _ -> PreviewImage(1, 1, 1) }, {}, detailBudget = 10, localBudget = 1) { 2 }
        tiny.archive = disk
        tiny.originals.bind(peer, "file")
        val row = source(3).copy(transfer = transfer, contentSha256 = digest)
        tiny.uploaded(transfer, 33, digest, digest)
        tiny.receive(current!!, "", false, listOf(PreviewSource(-1, "/9j/Af/Z", row)), "d".repeat(32))
        drain()
        assertNull(tiny.original(null, 0))
        assertTrue(disk.available(peer, row))
    }

    private fun phone(n: Int, incarnation: Int = 0) = source(n, incarnation).copy(
        transfer = java.util.UUID(1, n.toLong()).toString(), contentSha256 = "%064x".format(1000 + n))

    private fun paste(n: Int) {
        val p = phone(n)
        disk.sent(peer, p.diskId, p.contentSha256, p.transfer, 10 + n)
        images.uploaded(p.transfer, 10 + n, p.contentSha256, p.contentSha256, placed = true)
        assertFalse(images.verifying)
    }

    private fun partial(rows: List<ImageAccess>) {
        images.receive(current!!, "", false, rows.map { PreviewSource(-1, "/9j/Af/Z", it) },
            "%032x".format(current!!.lease.length), partial = true)
    }

    @Test fun lastPhoneImageRestoresAfterOpeningEveryEarlierImageDuringPartialReorderedScans() {
        val random = kotlin.random.Random(161)
        for (count in 3..8) repeat(8) { round ->
            disk.clear()
            reconnect(1)
            val older = (1 until count).toList()
            for (n in older) {
                paste(n)
                frame(*(1..n).map { phone(it) }.toTypedArray())
                assertEquals(10 + n, read(n - 1))
            }
            val stripId = "2".repeat(32)
            fun card(n: Int, incarnation: Int) = source(n, incarnation)
                .copy(strip = StripSlot(stripId, count, n - 1))
            // Some placements arrive before the action exists; others
            // follow a complete strip without a transfer echo.
            if (round % 2 == 0) frame(*(1..count).map { card(it, 1) }.toTypedArray())
            paste(count)
            assertEquals(count - 1, root.list()!!.size)
            images.clearDetails()
            for (n in older.shuffled(random)) {
                partial(older.map { card(it, 2) })
                partial(listOf(card(n, 3)))
                drain()
                assertEquals(10 + n, read(0))
                images.trimBitmaps()
            }
            if (round % 3 == 0) reconnect(2)
            partial(emptyList())
            partial(listOf(card(count, 4)))
            drain()
            assertNull(images.original(null, 0))
            assertEquals(10 + count, read(0))
            frame(*(1..count).map { card(it, 5) }.toTypedArray())
            assertEquals(10 + count, read(count - 1))
            val changed = card(count, 5).copy(diskId = source(90).diskId, sourceId = source(90).sourceId)
            frame(changed)
            assertNull(read(0))
            assertEquals(count, root.list()!!.size)
        }
    }

    @Test fun pendingPasteOpensWithoutWaitingForDiskButCannotAuthorizeAStaleOrMissingAction() {
        reconnect(1)
        frame(source(1))
        paste(1)
        assertTrue(root.list()!!.isEmpty())
        assertTrue(disk.available(peer, source(1)))
        var result: Int? = -1
        assertFalse(images.restore(0, source(2)) { result = it })
        assertTrue(images.restore(0, source(1)) { result = it })
        drain()
        assertEquals(11, result)
        assertTrue(images.restore(0, source(1)) { result = it })
        worker.removeFirst().invoke()
        partial(listOf(source(2).copy(id = source(1).id)))
        drain()
        assertNull(result)
        frame(source(1).copy(sourceId = "", diskId = ""))
        assertNull(read(0))
        frame(source(1).copy(canPreview = false))
        assertEquals(11, read(0))
    }

    @Test fun diskReadFinishingDuringSameActionRedrawWaitsForTheVerifiedStrip() {
        reconnect(1)
        paste(6)
        val slot = StripSlot("e".repeat(32), 7, 5)
        val first = source(6).copy(strip = slot)
        frame(first)
        images.clearDetails()
        val results = mutableListOf<Int?>()
        assertTrue(images.restore(0, first) { results.add(it) })
        worker.removeFirst().invoke() // Disk completed, main has not accepted it yet.
        partial(listOf(phone(6).copy(strip = slot)))
        main.removeFirst().invoke() // The old row is hidden until decode completes.
        assertTrue(results.isEmpty())
        drain()
        assertEquals(listOf(16), results)
    }

    @Test fun sameActionReadCanFollowSeveralPartialRepaintsButNeverARevokedRow() {
        val first = source(7)
        val renewed = phone(7)
        for (case in 0..9) {
            reconnect(case + 1)
            paste(7)
            frame(first)
            images.clearDetails()
            val results = mutableListOf<Int?>()
            assertTrue(images.restore(0, first) { results.add(it) })
            worker.removeFirst().invoke()
            if (case == 9) {
                images.forgetDetail(first.id)
                partial(listOf(first))
                drain()
                assertEquals(listOf(null), results)
                continue
            }
            partial(listOf(renewed))
            main.removeFirst().invoke()
            assertTrue(results.isEmpty())
            when (case) {
                0 -> Unit
                1 -> partial(listOf(renewed.copy(sourceId = "", diskId = "", transfer = "", contentSha256 = "")))
                2 -> partial(listOf(source(8).copy(id = first.id)))
                3 -> images.forgetDetail(first.id)
                4 -> images.detach()
                5 -> current = current!!.copy(id = "other")
                6 -> partial(listOf(renewed.copy(id = source(8).id)))
                7 -> disk.forget(peer)
                8 -> partial(emptyList())
            }
            if (case != 4 && case != 5) {
                partial(listOf(source(5), renewed))
                partial(listOf(source(5), source(6), renewed))
            }
            drain()
            assertEquals("case $case", listOf(if (case == 0) 17 else null), results)
        }
    }

    @Test fun invalidOrConflictingPasteReceiptsCannotExposeAnUnrelatedPhoto() {
        reconnect(1)
        val key = source(1).diskId
        disk.sent(peer, key, digest, "invalid", 1)
        disk.sent(peer, key, "bad", transfer, 1)
        disk.sent("invalid", key, digest, transfer, 1)
        disk.sent(peer, "bad", digest, transfer, 1)
        frame(source(1))
        assertNull(read(0))
        assertTrue(root.list()!!.isEmpty())
        paste(1)
        paste(2)
        disk.sent(peer, key, digest, transfer, 3)
        assertTrue(disk.blocked(peer, key))
        frame(source(1), source(2))
        assertNull(read(0))
        assertEquals(12, read(1))
        reconnect(2, other)
        frame(source(2))
        assertNull(read(0))
    }

    @Test fun uploadAndTwoDesktopImagesSurviveHomeClearDeleteReorderAndNewConnection() {
        reconnect(1)
        val a = source(1).copy(transfer = transfer, contentSha256 = digest)
        images.uploaded(transfer, 19, digest, digest)
        frame(a, source(2), source(3))
        val old = request(1)
        images.remember(old, 29, byteArrayOf(29))
        images.remember(request(2), 39, byteArrayOf(39))
        images.forgetDetail(a.id)
        frame()
        assertEquals(3, root.list()!!.size)
        reconnect(212)
        frame(source(3, 1), source(1, 1), source(2, 1))
        assertFalse(old.revalidate(current, images::access))
        assertNull(images.detail(null,0))
        assertNull(images.original(null,1))
        assertEquals(listOf(39,19,29), (0..2).map(::read))
        images.trimBitmaps()
        images.clearDetails()
        assertEquals(19,read(1))
        images.detach()
        frame(source(1,2))
        assertEquals(19,read(0))
        assertEquals(1,writes)
    }

    @Test fun receiptCanFollowStripAndReconnectCanPrecedeFirstDiskWrite() {
        reconnect(1)
        val a = source(1).copy(transfer = transfer, contentSha256 = digest)
        frame(a)
        images.uploaded(transfer, 25, digest, digest)
        assertTrue(disk.available(peer,a))
        assertTrue(root.list()!!.isEmpty())
        reconnect(2)
        frame(source(1,3))
        assertEquals(25, read(0))
        disk.desktop(peer, source(1,3), byteArrayOf(7))
        assertEquals(25, read(0))
        assertEquals(1,writes)
    }

    @Test fun arbitraryMemoryEvictionAndMissingFramesNeverDeleteArchivedPictures() {
        reconnect(1)
        for (i in 1..19) {
            frame(source(i))
            images.remember(request(0), i, byteArrayOf(i.toByte()))
        }
        frame()
        assertEquals(19, root.list()!!.size)
        for (i in 19 downTo 1) {
            frame(source(i,5))
            assertEquals(i,read(0))
        }
    }

    @Test fun staleResultCannotPaintAnotherImageOrSurviveExitOrUnpairing() {
        reconnect(1)
        frame(source(1))
        images.remember(request(0), 7, byteArrayOf(7))
        drain()
        var result: Int? = -1
        assertTrue(images.restore(0,source(1)) { result = it })
        worker.removeFirst().invoke()
        images.detach()
        drain()
        assertNull(result)
        reconnect(2,other)
        frame(source(1))
        assertNull(read(0))
        images.remember(request(0), 8, byteArrayOf(8))
        reconnect(3)
        frame(source(1,4))
        assertEquals(7,read(0))
        assertTrue(images.restore(0,source(1,4)) { result = it })
        disk.forget(peer)
        drain()
        assertNull(result)
        assertNull(read(0))
        reconnect(4,other)
        frame(source(1,6))
        assertEquals(8,read(0))
        result = -1
        assertTrue(images.restore(0,source(1,6)) { result = it })
        disk.clear()
        drain()
        assertNull(result)
        assertNull(read(0))
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun transientReadFailureCanRecoverAndCorruptFilesCanBeReplaced() {
        reconnect(1)
        frame(source(1))
        images.remember(request(0), 21, byteArrayOf(21))
        drain()
        decodeFails = true
        assertNull(read(0))
        decodeFails = false
        assertEquals(21,read(0))
        root.listFiles()!!.single().writeBytes(byteArrayOf(0))
        assertNull(read(0))
        images.remember(request(0), 22, byteArrayOf(22))
        assertEquals(22,read(0))
    }

    @Test fun receiptMismatchAndOlderPeersNeverAuthorizeDiskLookups() {
        reconnect(1)
        val phone = source(1).copy(transfer = transfer, contentSha256 = digest)
        frame(phone)
        images.uploaded(transfer,17,digest,"0".repeat(64))
        assertNull(read(0))
        val old = source(2).copy(diskId = "")
        frame(old)
        images.remember(request(0), 2, byteArrayOf(2))
        assertNull(read(0))
        assertNotNull(images.detail(null,0))
        frame(source(1).copy(diskId = "not-hex"))
        assertTrue(images.pinned.isEmpty())
        frame(source(1).copy(sourceId = null))
        assertTrue(images.pinned.isEmpty())
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun blockedPrefixDoesNotSurviveInMemoryOrReturnAfterReconnect() {
        reconnect(1)
        val a = source(1)
        frame(a,source(2))
        images.remember(request(0), 5, byteArrayOf(5))
        images.remember(request(1), 6, byteArrayOf(6))
        frame(a.copy(diskConflict = true, id = source(3).id))
        assertNull(images.detail(null,0))
        assertNull(read(0))
        reconnect(2)
        frame(a,source(2))
        assertTrue(images.access(null,0)!!.diskConflict)
        assertNull(read(0))
        assertEquals(6,read(1))
        assertEquals(2,root.list()!!.size)
    }

    @Test fun clippedStripKeepsOnlyTheScrollingGrantAndDropsItOnFocusLoss() {
        reconnect(1)
        val page = StripPage.parse("a".repeat(32), 6, emptyList())!!
        images.receive(current!!, "", false, emptyList(), "d".repeat(32), true, page)
        assertTrue(images.pinned.isEmpty())
        assertNull(images.access(null, 0))
        assertTrue(images.pinnedPage!!.canRequest(StripSlot(page.id, 6, 5)))
        images.detach()
        assertNull(images.pinnedPage)
        images.receive(current!!, "", false, emptyList(), "d".repeat(32), false, page)
        assertNull(images.pinnedPage)
        images.receive(current!!, "", false, null, "d".repeat(32), true, page)
        assertNull(images.pinnedPage)
    }

    @Test fun delayedReplyAfterExitCannotReinsertAnOldFile() {
        reconnect(1)
        frame(source(2))
        val finish = images.reserve(request(0))!!
        images.clear()
        disk.clear()
        finish(byteArrayOf(44))
        reconnect(2)
        frame(source(2))
        assertNull(read(0))
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun corruptOrCancelledStripNeverBindsAnUploadOnDisk() {
        reconnect(1)
        val a = source(1).copy(transfer = transfer, contentSha256 = digest)
        images.uploaded(transfer, 25, digest, digest)
        images.receive(current!!, "", false, listOf(PreviewSource(-1, "AAAAAAAA", a)), "d".repeat(32))
        drain()
        assertFalse(disk.available(peer,a))
        reconnect(2)
        images.uploaded(transfer, 25, digest, digest)
        images.receive(current!!, "", false, listOf(PreviewSource(-1, "/9j/Af/Z", a)), "d".repeat(32))
        images.detach()
        drain()
        assertFalse(disk.available(peer,a))
        assertTrue(root.list()!!.isEmpty())
    }
}
