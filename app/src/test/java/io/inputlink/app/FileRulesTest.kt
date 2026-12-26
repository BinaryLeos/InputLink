package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class FileRulesTest {
    @Test fun desktopDraftNeedsARealTextTargetAndRelayPermission() {
        val target = field().copy(relay = true, desktopFiles = "draft")
        assertTrue(target.desktopDraft && target.canPick(true) && target.canPick(false))
        assertTrue(target.canTransfer("image/jpeg") && target.canTransfer("application/zip"))
        for (disabled in listOf(target.copy(relay = false), target.copy(fileKey = ""),
                target.copy(kind = "password"), target.copy(kind = "pin"))) {
            assertFalse(disabled.desktopDraft || disabled.canPick(false) || disabled.canPick(true))
        }
        val manual = target.copy(desktopFiles = "save")
        assertFalse(manual.desktopDraft)
        assertTrue(manual.canPick(false) && manual.canPick(true))
    }

    @Test fun chatFormatsDirectlyAcceptImagesVideoAndPdfButRelayPlainText() {
        val chat = field("image/*", "video/*", "application/*").copy(relay = true)
        for (type in listOf("image/png", "video/mp4", "application/pdf", "application/zip")) {
            assertTrue(chat.acceptsFile(type))
        }
        assertFalse(chat.acceptsFile("text/plain"))
        assertTrue(chat.canTransfer("text/plain"))
        assertFalse(chat.copy(relay = false).canTransfer("text/plain"))
    }

    @Test fun relayKeepsRealFormatSupportSeparate() {
        val chat = field("image/*").copy(relay = true)
        assertTrue(chat.directPicker(true))
        assertFalse(chat.directPicker(false))
        assertTrue(chat.canPick(false))
        assertFalse(chat.acceptsFile("application/pdf"))
        assertTrue(chat.canTransfer("application/pdf"))
        assertFalse(chat.canTransfer("application/*"))
        val empty = field().copy(relay = true)
        assertFalse(empty.acceptsFile("image/png"))
        assertTrue(empty.canTransfer("image/png"))
        assertFalse(empty.copy(fileKey = "").canTransfer("image/png"))
        assertFalse(empty.copy(relay = false).canTransfer("image/png"))
    }

    @Test fun relayScopeNeverIncludesSecretAndNonTextTargets() {
        assertTrue(supportsRelay("com.tencent.mm", "text", false))
        assertFalse(supportsRelay("com.tencent.mm.other", "text", false))
        assertTrue(supportsRelay("other", "text", true))
        for (kind in listOf("pin", "password", "number", "url")) {
            assertFalse(supportsRelay("com.tencent.mm", kind, true))
            assertFalse(field().copy(relay = true, kind = kind).canTransfer("text/plain"))
        }
    }
    private fun field(vararg values: String) =
        Target("ticket", fileKey = "field", contentTypes = fileTypes(values))

    @Test fun absentEmptyOldAndSecretAreDisabled() {
        for (t in listOf(Target("old"), field(), field().copy(contentTypes = fileTypes(null)),
                field("*/*").copy(kind = "password"), field("*/*").copy(kind = "pin"))) {
            assertFalse(t.canPick(true))
            assertFalse(t.canPick(false))
            assertFalse(t.acceptsFile("image/png"))
        }
    }

    @Test fun imageAndDocumentAreNegotiatedSeparately() {
        val images = field(" IMAGE/PNG ", "image/jpeg")
        assertTrue(images.canPick(true))
        assertFalse(images.canPick(false))
        assertTrue(images.acceptsFile("image/png"))
        assertFalse(images.acceptsFile("image/gif"))
        val docs = field("application/pdf", "text/*")
        assertFalse(docs.canPick(true))
        assertTrue(docs.canPick(false))
        assertTrue(docs.acceptsFile("text/plain"))
        assertFalse(docs.acceptsFile("application/zip"))
        assertFalse(docs.acceptsFile("text/*"))
    }

    @Test fun mixedWildcardAndUncertainDeclarations() {
        for (t in listOf(field("image/*", "application/pdf"), field("*/*"), field("image"))) {
            assertTrue(t.canPick(true))
            assertTrue(t.canPick(false))
            assertTrue(t.acceptsFile("image/webp"))
            assertTrue(t.acceptsFile("application/pdf"))
            assertFalse(t.acceptsFile("*/*"))
            assertFalse(t.acceptsFile("image/png\n"))
        }
        assertNull(field("image").contentTypes)
        assertFalse(field("image/*", "broken").canPick(false))
        assertEquals("text/plain", mediaType("Text/Plain; charset=utf-8"))
    }

    @Test fun namesHaveNoPathOrDirectionOverrides() {
        assertEquals("文件.pdf", displayFileName("../dir\\文\u202e件.pdf"))
        assertEquals("InputLink", displayFileName(".."))
        val name = displayFileName("甲".repeat(400) + ".pdf")
        assertTrue(name.length <= 120 && name.endsWith(".pdf"))
    }

    @Test fun pickerMayReturnOnlyToSameAuthenticatedPeerAndSameField() {
        val request = PickRequest("paired", "field", true)
        val original = field("image/*")
        assertTrue(request.matches("paired", original.copy(id = "new-ticket")))
        assertFalse(request.matches(null, original))
        assertFalse(request.matches("other", original))
        assertFalse(request.matches("paired", null))
        assertFalse(request.matches("paired", original.copy(fileKey = "changed")))
    }

    @Test fun multipleBlocksAndEof() {
        val sample = ByteArray(BLOCK * 3 + 77) { it.toByte() }
        val source = sample.inputStream()
        val received = ByteArrayOutputStream()
        while (true) {
            val (n, data) = readBlock(source, received.size())
            if (n == 0) { assertTrue(data.isEmpty()); break }
            val bytes = blockBytes(data, received.size())
            assertEquals(n, bytes.size)
            received.write(bytes)
        }
        assertArrayEquals(sample, received.toByteArray())
    }

    @Test fun maxSizeAndInvalidBlocks() {
        assertEquals(0, readBlock(byteArrayOf().inputStream(), FILE_LIMIT).first)
        assertThrows(TooLarge::class.java) { readBlock(byteArrayOf(1,2).inputStream(), FILE_LIMIT - 1) }
        assertThrows(IllegalArgumentException::class.java) { blockBytes("AAAA", FILE_LIMIT - 1) }
        assertThrows(IllegalArgumentException::class.java) { blockBytes("????", 0) }
        assertThrows(IllegalArgumentException::class.java) { blockBytes("A".repeat(BLOCK * 2), 0) }
    }
}
