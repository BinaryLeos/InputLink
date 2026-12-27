package io.inputlink.app

import io.inputlink.app.PictureStore.Payload
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PictureStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = File(temp.root, "pictures")
    private val store by lazy { PictureStore(root) }
    private val peer = "a".repeat(64)
    private val other = "b".repeat(64)
    private val id = "c".repeat(64)
    private val sibling = "d".repeat(64)
    private val jpeg = Payload(ByteArray(257) { it.toByte() }, false, "")
    private val png = Payload(ByteArray(257) { (it + 2).toByte() }, true, "e".repeat(64))

    private fun checkPhoto(expected: Payload, forPeer: String = peer, image: String = id) {
        val actual = requireNotNull(store.read(forPeer, image))
        assertEquals(expected.original, actual.original)
        assertEquals(expected.digest, actual.digest)
        assertArrayEquals(expected.bytes, actual.bytes)
    }

    @Test fun privateCiphertextIsRandomizedAndReadsReturnIndependentBytes() {
        assertFalse(root.exists())
        assertNull(store.read(peer, id))
        assertTrue(store.write(peer, id, png))
        val file = root.listFiles()!!.single()
        val encrypted = file.readBytes()
        assertEquals(png.bytes.size, encrypted.size)
        assertFalse(encrypted.contentEquals(png.bytes))
        assertFalse(file.name.contains(peer) || file.name.contains(id) || file.name.contains(png.digest))
        assertEquals("PictureStore.Payload", png.toString())
        store.read(peer, id)!!.bytes.fill(0)
        checkPhoto(png)
        assertTrue(store.write(peer, id, png))
        assertFalse(root.listFiles()!!.single().readBytes().contentEquals(encrypted))
        checkPhoto(png)
    }

    @Test fun upgradeWinsOverLaterJpegAndConflictingOriginalBlocksOnlyItsKey() {
        assertTrue(store.write(peer, id, jpeg))
        checkPhoto(jpeg)
        assertTrue(store.write(peer, id, png))
        assertFalse(store.write(peer, id, jpeg))
        checkPhoto(png)
        assertTrue(store.write(peer, sibling, jpeg))
        assertFalse(store.write(peer, id, png.copy(digest = "f".repeat(64))))
        assertNull(store.read(peer, id))
        assertFalse(store.write(peer, id, png))
        assertEquals(2, root.listFiles()!!.size)
        checkPhoto(jpeg, image = sibling)
    }

    @Test fun blocksAreLocalPersistentAndClearedOnlyByForgettingOrResetting() {
        assertTrue(store.write(peer, id, png))
        assertTrue(store.write(other, id, jpeg))
        val before = root.listFiles()!!.toSet()
        store.block(peer, id)
        store.block(peer, sibling)
        assertFalse(store.has(peer, id))
        assertTrue(store.has(other, id))
        assertNull(store.read(peer, id))
        assertFalse(store.write(peer, id, png))
        assertFalse(store.write(peer, sibling, jpeg))
        assertEquals(before, root.listFiles()!!.toSet())
        checkPhoto(jpeg, other)
        store.forget(peer)
        assertEquals(1, root.listFiles()!!.size)
        assertNull(store.read(peer, id))
        assertTrue(store.write(peer, id, jpeg))
        checkPhoto(jpeg, other)
        store.block(peer, id)
        store.clear()
        assertTrue(root.listFiles()!!.isEmpty())
        assertTrue(store.write(peer, id, png))
        checkPhoto(png)
    }

    @Test fun newProcessPurgesStaleFilesOnlyOnItsFirstWorkerCall() {
        assertTrue(store.write(peer, id, png))
        File(root, "interrupted").writeBytes(jpeg.bytes)
        val outside = temp.newFile("unrelated").apply { writeBytes(jpeg.bytes) }
        val nested = File(root, "not-a-cache-file").apply { mkdir() }
        val untouched = File(nested, "unrelated").apply { writeBytes(jpeg.bytes) }
        val cold = PictureStore(root)
        assertEquals(3, root.listFiles()!!.size)
        assertNull(cold.read(peer, id))
        assertEquals(listOf(nested), root.listFiles()!!.toList())
        assertArrayEquals(jpeg.bytes, outside.readBytes())
        assertArrayEquals(jpeg.bytes, untouched.readBytes())
        assertTrue(cold.write(peer, id, jpeg))
        assertArrayEquals(jpeg.bytes, cold.read(peer, id)!!.bytes)
    }

    // Emulate failures without changing permissions or filling the test volume.
    private fun unavailable(action: () -> Unit) {
        val parked = File(temp.root, "parked")
        Files.move(root.toPath(), parked.toPath())
        try {
            root.writeBytes(byteArrayOf(1))
            action()
        } finally {
            Files.deleteIfExists(root.toPath())
            Files.move(parked.toPath(), root.toPath())
        }
    }

    @Test fun failedWritesKeepExistingEntriesAndFailedUnlinksNeverRestoreAuthority() {
        assertTrue(store.write(peer, id, jpeg))
        assertTrue(store.write(other, id, png))
        unavailable {
            assertFalse(store.write(peer, id, png))
            assertNull(store.read(peer, id))
            assertTrue(store.has(peer, id))
        }
        checkPhoto(jpeg)
        checkPhoto(png, other)
        unavailable { store.forget(peer) }
        assertFalse(store.has(peer, id))
        assertTrue(store.has(other, id))
        assertNull(store.read(peer, id))
        checkPhoto(png, other)
        assertTrue(store.write(peer, id, png))
        unavailable { store.clear() }
        assertFalse(store.has(peer, id))
        assertFalse(store.has(other, id))
        assertNull(store.read(peer, id))
        assertNull(store.read(other, id))
        assertTrue(store.write(peer, id, jpeg))
        checkPhoto(jpeg)
    }

    @Test fun oneUnavailableFileKeepsItsIndexAndRecoversWithoutWritingAgain() {
        assertFalse(store.has(peer, id))
        assertTrue(store.write(peer, id, png))
        val file = root.listFiles()!!.single().toPath()
        assertTrue(store.write(peer, sibling, jpeg))
        // Temporarily prevent opening just this file as a regular file.
        val parked = File(temp.root, "parked-photo").toPath()
        Files.move(file, parked)
        try {
            Files.createDirectory(file)
            assertNull(store.read(peer, id))
            assertTrue(store.has(peer, id))
            assertFalse(store.has(other, id))
            assertFalse(store.write(peer, id, jpeg))
            checkPhoto(jpeg, image = sibling)
        } finally {
            Files.deleteIfExists(file)
            Files.move(parked, file)
        }
        checkPhoto(png)
        checkPhoto(jpeg, image = sibling)
    }

    @Test fun swappedOrDamagedCiphertextAndTruncationAffectOnlyOnePicture() {
        assertTrue(store.write(other, id, png))
        val otherFile = root.listFiles()!!.single()
        assertTrue(store.write(peer, sibling, png))
        val intact = root.listFiles()!!.toSet()
        for (damage in listOf("swap", "tag", "short", "long", "empty", "missing")) {
            assertTrue(store.write(peer, id, png))
            val file = root.listFiles()!!.single { it !in intact }
            val bytes = file.readBytes()
            when (damage) {
                "swap" -> file.writeBytes(otherFile.readBytes())
                "tag" -> file.writeBytes(bytes.apply { this[0] = (this[0] + 1).toByte() })
                "short" -> file.writeBytes(bytes.copyOf(2))
                "long" -> file.writeBytes(bytes.copyOf(bytes.size + 1))
                "empty" -> file.writeBytes(byteArrayOf())
                else -> Files.delete(file.toPath())
            }
            assertNull(store.read(peer, id))
            assertFalse(store.has(peer, id))
            assertTrue(store.write(peer, id, jpeg))
            checkPhoto(jpeg)
            checkPhoto(png, other)
            checkPhoto(png, image = sibling)
        }
    }

    @Test fun neverFollowDirectoryOrFileLinksEvenWhenTheyPointAtValidCiphertext() {
        val outside = temp.newFolder("outside")
        val sentinel = File(outside, "untouched").apply { writeBytes(jpeg.bytes) }
        try {
            Files.createSymbolicLink(root.toPath(), outside.toPath())
        } catch (error: Exception) {
            // Some Windows runners don't grant symbolic-link privileges.
            assumeNoException(error)
            return
        }
        try {
            store.clear()
            assertFalse(store.write(peer, id, png))
            assertArrayEquals(jpeg.bytes, sentinel.readBytes())
            assertEquals(1, outside.listFiles()!!.size)
        } finally {
            Files.deleteIfExists(root.toPath())
        }
        assertTrue(store.write(peer, id, png))
        val original = root.listFiles()!!.single().toPath()
        val moved = File(outside, "moved").toPath()
        Files.move(original, moved)
        Files.createSymbolicLink(original, moved)
        try {
            assertNull(store.read(peer, id))
            store.forget(peer)
            assertTrue(Files.isRegularFile(moved))
        } finally {
            Files.deleteIfExists(original)
        }
    }

    @Test fun invalidScopeOrProofCannotCreateAnEntryOrBlockARealPicture() {
        assertTrue(store.write(peer, id, jpeg))
        for (bad in listOf("", "../outside", "g".repeat(64), id.uppercase(), id.drop(1), id + "1")) {
            assertFalse(store.write(peer, bad, png))
            assertFalse(store.write(bad, id, jpeg))
            assertFalse(store.write(peer, id, png.copy(digest = bad)))
            assertNull(store.read(bad, id))
            store.block(peer, bad)
            store.forget(bad)
        }
        assertFalse(store.write(peer, id, png.copy(bytes = byteArrayOf())))
        assertFalse(store.write(peer, id, jpeg.copy(digest = "malformed")))
        assertEquals(1, root.listFiles()!!.size)
        checkPhoto(jpeg)
    }

    @Test fun exactSizeBoundaryAndManyEntriesRemainReadableWithoutEvictingSiblings() {
        repeat(65) { assertTrue(store.write(peer, "%064x".format(it), jpeg)) }
        val limit = 32 * 1024 * 1024
        assertFalse(store.write(peer, id, png.copy(bytes = ByteArray(limit + 1))))
        val large = png.copy(bytes = ByteArray(limit).apply { this[lastIndex] = 42 })
        assertTrue(store.write(peer, id, large))
        assertEquals(limit.toLong(), root.listFiles()!!.maxOf { it.length() })
        assertTrue(large.bytes.contentEquals(store.read(peer, id)!!.bytes))
        repeat(65) { checkPhoto(jpeg, image = "%064x".format(it)) }
    }
}
