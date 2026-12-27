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
