package io.inputlink.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class UpdateInstallerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val local = ApkIdentity("io.inputlink.app", 2, setOf("A", "B"))
    private val update = local.copy(code = 3, signers = setOf("B", "A"))

    @Test fun requiresTheSamePackageAndCompleteSetOfCurrentSigners() {
        local.checkUpdate(update, 3)
        for (bad in listOf(
            update.copy(name = "io.inputlink.test"),
            update.copy(signers = setOf("A")),
            update.copy(signers = setOf("A", "B", "C")),
            update.copy(signers = setOf("C", "D")),
            update.copy(signers = emptySet())
        )) assertThrows(IllegalArgumentException::class.java) { local.checkUpdate(bad, 3) }
        assertThrows(IllegalArgumentException::class.java) {
            local.copy(signers = emptySet()).checkUpdate(update.copy(signers = emptySet()), 3)
        }
    }

    @Test fun rejectsDowngradesReinstallsAndReleaseMetadataMismatches() {
        for (code in listOf(1L, 2L, -1L)) {
            assertThrows(IllegalArgumentException::class.java) { local.checkUpdate(update.copy(code = code), code) }
        }
        assertThrows(IllegalArgumentException::class.java) { local.checkUpdate(update, 4L) }
        val longCode = 4_294_967_299L
        local.checkUpdate(update.copy(code = longCode), longCode)
        assertThrows(IllegalArgumentException::class.java) { local.checkUpdate(update.copy(code = longCode), 3L) }
    }

    @Test fun onlyAcceptsNonemptyFilesInPrivateUpdatesDirectory() {
        val parent = temporary.newFolder("updates")
        val apk = File(parent, "ready.apk").apply { writeText("test") }
        assertEquals(apk.canonicalFile, UpdateFiles.privateApk(temporary.root, apk))
        val outside = temporary.newFile("outside.apk").apply { writeText("not an update") }
        for (file in listOf(parent, File(parent, "absent.apk"), temporary.newFile("updates/empty.apk"),
            outside, File(parent, "../outside.apk"))) {
            assertThrows(IllegalArgumentException::class.java) { UpdateFiles.privateApk(temporary.root, file) }
        }
    }

    @Test fun detectsReplacedFilesAndInvalidDigestMetadata() {
        val file = temporary.newFile("ready.apk").apply { writeText("abc") }
        val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        UpdateFiles.checkDigest(file, sha.uppercase())
        for (bad in listOf("", sha.drop(1), "z".repeat(64), sha + "1", "0".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { UpdateFiles.checkDigest(file, bad) }
        }
        file.writeText("abd")
        assertThrows(IllegalArgumentException::class.java) {
            UpdateFiles.checkDigest(file, sha, ByteArrayOutputStream())
        }
    }

    @Test fun hashesTheExactStagedBytesAcrossBufferBoundaries() {
        val bytes = ByteArray(2 * 65536 + 17) { it.toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val apk = temporary.newFile("ready.apk").apply { writeBytes(bytes) }
        val staged = ByteArrayOutputStream()
        UpdateFiles.checkDigest(apk, sha, staged)
        assertArrayEquals(bytes, staged.toByteArray())
    }
}
