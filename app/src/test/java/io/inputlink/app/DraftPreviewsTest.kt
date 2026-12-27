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

    private class Photo(val id: Int, val size: Int = 5)
    private val images = DraftPreviews({ current }, { worker.add(it) }, { main.add(it) }, { bytes, _ ->
        calls++
        val id = bytes[3].toInt()
        require(id != 9) // Simulate a decoder rejection.
        val width = when (id) { 7 -> 768; 8 -> 769; else -> 32 }
        PreviewImage(Photo(id), width, width)
    }, { changes++ }, detailBudget = 10) { it.size }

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

    private val scope = "a".repeat(32)
    private val scoped = original.copy(peer = "peer", pinnedScope = scope)
    private val one = ImageAccess("1".repeat(32), canRemove = true, canPreview = true)
    private val two = ImageAccess("2".repeat(32), canRemove = true, canPreview = true)
    private val three = ImageAccess("3".repeat(32), canRemove = true, canPreview = true)
    private fun annotated(access: ImageAccess, pixel: Int = 3, pos: Int = -1) =
        PreviewSource(pos, source(pixel).data, access)

    private fun display(vararg rows: PreviewSource) {
        images.receive(current!!, "", false, rows.toList())
        drain()
    }

    private val composerA = "a".repeat(32)
    private val composerB = "b".repeat(32)
    private val pin = one.copy(detailId = "c".repeat(32))
    private val sibling = two.copy(detailId = "d".repeat(32))
    private val jpegA = byteArrayOf(1, 2)
    private val jpegB = byteArrayOf(3, 4)

    private val first = pin.copy(slotId = "e".repeat(32))
    private val other = sibling.copy(slotId = "f".repeat(32))
    private val desktop = first.copy(renderId = "6".repeat(32))
    private val phone = other.copy(renderId = "7".repeat(32), transfer = "254b525e-cd59-4966-ad87-b91ea91600f5")

    private fun pickerTicket(n: Int) = scoped.copy(lease = "lease-$n", id = "field-$n",
        epoch = "epoch-$n", pinnedScope = "%032x".format(n))

    @Test fun pickerAppendReopensDesktopDetailOnlyAfterTheFreshTileIsDecoded() {
        focus(1)
        frame(composerA, annotated(desktop))
        val op = open(desktop, jpegA)
        // A thumbnail decode is about to post just as the picker takes focus.
        images.receive(current!!, "", false, listOf(annotated(desktop, 4)), composerA)
        worker.removeFirst().invoke()
        assertTrue(images.parkPicker(current!!))
        frame(composerA, annotated(desktop))
        assertTrue(images.pinned.isEmpty())
        current = null
        images.detach()
        current = pickerTicket(2)
        images.detach()
        assertTrue(images.resumePicker(current!!))
        images.detach()
        assertNull(images.access(null, 0))
        images.receive(current!!, "", false, listOf(annotated(phone)), composerA, partial = true)
        drain()
        assertNull(images.encoded(null, 0))
        val moved = desktop.copy(id = three.id, detailId = "8".repeat(32))
        current = current!!.copy(revision = 17)
        images.receive(current!!, "", false, listOf(annotated(phone), annotated(moved, 4)), composerA)
        worker.removeFirst().invoke()
        assertNull(images.encoded(null, 1))
        drain()
        assertNull(images.detail(null, 1))
        assertSame(jpegA, images.encoded(null, 1))
        assertFalse(op.revalidate(current, images::access))
        assertFalse(ImageRequest(op.ticket, null, 1, moved.id, true).valid(current, moved))
        // A desktop-side append/reorder does not involve another lease.
        frame(composerA, annotated(moved), annotated(phone))
        assertSame(jpegA, images.encoded(null, 0))
        assertNull(images.encoded(null, 1))
    }

    @Test fun completedJpegReservationSurvivesPickerWithoutAnOpenViewer() {
        focus(1)
        frame(composerA, annotated(desktop))
        val complete = images.reserve(ImageRequest(current!!, null, 0, desktop.id, false))!!
        complete(jpegA)
        assertTrue(images.parkPicker(current!!))
        current = pickerTicket(2)
        assertTrue(images.resumePicker(current!!))
        frame(composerA, annotated(desktop.copy(id = three.id)))
        assertSame(jpegA, images.encoded(null, 0))
        assertNull(images.detail(null, 0))
    }

    private val sha = "a".repeat(64)
    private val verified = phone.copy(contentSha256 = sha)
    private val duplicate = desktop.copy(contentSha256 = sha, transfer = "354b525e-cd59-4966-ad87-b91ea91600f5")

    private fun send(row: ImageAccess = verified, local: Photo = Photo(23)): Photo {
        images.originals.bind("peer", "file")
        images.uploaded(row.transfer, local, sha, sha)
        return local
    }

    @Test fun delayedTransferCanConfirmTheExistingJpegWithoutGivingItToAnotherUpload() {
        focus(1)
        val waiting = verified.copy(transfer = "", contentSha256 = "")
        val original = send()
        frame(composerA, annotated(waiting))
        open(waiting, jpegA)
        frame(composerA, annotated(verified))
        assertSame(original, images.original(null, 0))
        assertSame(jpegA, images.encoded(null, 0))
        frame(composerA, annotated(waiting))
        assertNull(images.original(null, 0))
        assertSame(jpegA, images.encoded(null, 0))
        frame(composerA, annotated(verified.copy(transfer = duplicate.transfer)))
        assertNull(images.encoded(null, 0))
        assertNull(images.original(null, 0))
        frame(composerA, annotated(verified))
        assertNull(images.encoded(null, 0))
        assertNull(images.original(null, 0))
    }

    @Test fun receiptMayArriveDuringTheFirstStripDecodeOrAfterTheTransferHint() {
        focus(1)
        images.receive(current!!, "", false, listOf(annotated(verified)), composerA)
        worker.removeFirst().invoke()
        val original = send()
        assertTrue(images.verifying)
        assertNull(images.original(null, 0))
        drain()
        assertFalse(images.verifying)
        assertSame(original, images.original(null, 0))

        images.clear()
        focus(2)
        val waiting = verified.copy(transfer = "", contentSha256 = "")
        frame(composerA, annotated(waiting))
        open(waiting, jpegB)
        frame(composerA, annotated(verified))
        assertNull(images.encoded(null, 0))
        val delayed = send()
        assertFalse(images.verifying)
        assertSame(delayed, images.original(null, 0))
        assertSame(jpegB, images.encoded(null, 0))
    }

    @Test fun onlyAFreshlyDisplayedMatchingTransferCanFinishVerification() {
        focus(1)
        val photo = send()
        assertTrue(images.verifying)
        frame(composerA, annotated(duplicate))
        assertTrue(images.verifying)
        frame(composerA)
        assertTrue(images.verifying)
        current = current!!.copy(revision = 888)
        images.receive(current!!, "", false, listOf(annotated(verified)), composerA, partial = true)
        assertTrue(images.verifying)
        drain()
        assertFalse(images.verifying)
        assertFalse(images.cancelVerification())
        assertSame(photo, images.original(null, 0))
    }

    @Test fun verificationEndsOnTimeoutBlurInvalidationOrDisconnectWithoutReplaying() {
        for (reason in listOf("timeout", "blur", "invalid", "disconnect", "target")) {
            images.clear()
            focus(1)
            send()
            assertTrue(images.verifying)
            when (reason) {
                "timeout" -> {
                    images.receive(current!!, "", false, listOf(annotated(verified)), composerA)
                    worker.removeFirst().invoke()
                    assertTrue(images.cancelVerification())
                    drain()
                }
                "invalid" -> frame(composerA, annotated(verified.copy(contentSha256 = "invalid")))
                "disconnect" -> images.clear()
                "target" -> focus(2)
                else -> images.detach()
            }
            assertFalse(reason, images.verifying)
            images.originals.bind("peer", "file")
            frame(composerA, annotated(verified))
            assertNull(reason, images.original(null, 0))
            assertNotNull(reason, images.access(null, 0))
        }
    }

    @Test fun oldAndUnconfirmedReceiversNeverBlockThePicker() {
        focus(1)
        images.originals.bind("peer", "file")
        images.uploaded(phone.transfer, Photo(3), sha, null)
        assertFalse(images.verifying)
        images.uploaded(duplicate.transfer, Photo(4), sha, "0".repeat(64))
        assertFalse(images.verifying)
        frame(composerA, annotated(duplicate), annotated(phone))
        assertNull(images.original(null, 0))
        assertNotNull(images.original(null, 1))
    }

    @Test fun unsupportedOrCorruptSourceCannotReactivateAnEarlierUpload() {
        focus(1)
        send()
        frame(composerA, annotated(verified))
        frame(composerA, annotated(verified, 9))
        assertNull(images.original(null, 0))
        frame(composerA, annotated(verified))
        assertNull(images.original(null, 0))
    }

    @Test fun oneBitmapCanBackTwoDistinctUploadsWithoutSharingDeletionOrActions() {
        focus(1)
        val firstImage = send(verified, Photo(18, 9))
        frame(composerA, annotated(verified))
        val op = ImageRequest(current!!, null, 0, verified.id, true)
        send(duplicate, Photo(19, 9))
        frame(composerA, annotated(duplicate), annotated(verified))
        assertSame(firstImage, images.original(null, 0))
        assertSame(firstImage, images.original(null, 1))
        assertFalse(op.revalidate(current, images::access))
        images.forgetDetail(duplicate.id)
        assertNull(images.original(null, 0))
        assertSame(firstImage, images.original(null, 1))
        frame(composerA, annotated(verified))
        frame(composerA, annotated(verified), annotated(duplicate))
        assertSame(firstImage, images.original(null, 0))
        assertNull(images.original(null, 1))
    }

    @Test fun sourceProofCannotBeForgedOrResurrectedByALateDecoder() {
        for (reason in listOf("echo", "digest", "slot", "malformed", "deleted", "cleared", "peer")) {
            images.clear()
            focus(1)
            images.originals.bind("peer", "file")
            images.uploaded(verified.transfer, Photo(3), sha, if (reason == "echo") "0".repeat(64) else sha)
            frame(composerA, annotated(verified))
            if (reason != "echo") assertNotNull(reason, images.original(null, 0))
            when (reason) {
                "digest" -> frame(composerA, annotated(verified.copy(contentSha256 = "1".repeat(64))))
                "slot" -> frame(composerA, annotated(verified.copy(slotId = desktop.slotId)))
                "malformed" -> frame(composerA, annotated(verified.copy(contentSha256 = "invalid")))
                "peer" -> images.originals.bind("other", "file")
                "deleted", "cleared" -> {
                    images.receive(current!!, "", false, listOf(annotated(verified, 6)), composerA)
                    worker.removeFirst().invoke()
                    if (reason == "deleted") frame(composerA) else images.clear()
                    drain()
                }
            }
            frame(composerA, annotated(verified))
            assertNull(reason, images.original(null, 0))
        }
    }

    @Test fun originalCannotCrossAnUnconfirmedPickerReturn() {
        for (reason in listOf("noMarker", "changedComposer", "missing", "cancelled")) {
            images.clear()
            focus(1)
            send()
            frame(composerA, annotated(verified))
            assertTrue(images.parkPicker(current!!))
            current = pickerTicket(2)
            if (reason != "noMarker") assertTrue(images.resumePicker(current!!))
            when (reason) {
                "changedComposer" -> frame(composerB, annotated(verified))
                "missing" -> frame(composerA)
                "cancelled" -> images.clear()
                else -> frame(composerA, annotated(verified))
            }
            images.detach()
            frame(composerA, annotated(verified))
            assertNull(reason, images.original(null, 0))
        }
    }

    @Test fun pickerRestoresAnUnopenedOriginalWithoutAnyRemoteJpeg() {
        focus(1)
        frame(composerA, annotated(verified))
        val local = send()
        assertTrue(images.parkPicker(current!!))
        current = pickerTicket(2)
        assertTrue(images.resumePicker(current!!))
        assertNull(images.original(null, 0))
        frame(composerA, annotated(verified))
        assertSame(local, images.original(null, 0))
        assertNull(images.detail(null, 0))
    }

    @Test fun repeatedPickerCancellationAndAppendPreserveOnlyCurrentVerifiedOriginals() {
        focus(1)
        val local = send()
        frame(composerA, annotated(desktop), annotated(verified))
        open(desktop, jpegA)
        for (n in 2..5) {
            assertTrue(images.parkPicker(current!!))
            current = pickerTicket(n)
            assertTrue(images.resumePicker(current!!))
            images.receive(current!!, "", false, emptyList(), composerA, partial = true)
            assertTrue(images.pinned.isEmpty())
            frame(composerA, annotated(desktop), annotated(phone.copy(transfer = "")))
            assertSame(jpegA, images.encoded(null, 0))
            assertNull(images.original(null, 1))
            frame(composerA, annotated(verified.copy(renderId = "%032x".format(300 + n)), 4), annotated(desktop))
            assertSame(local, images.original(null, 0))
            assertSame(jpegA, images.encoded(null, 1))
        }
    }

    @Test fun pickerRequiresAnExplicitFreshSamePeerReturnAndIsRevocable() {
        for (reason in listOf("peer", "lease", "scope", "unscoped", "stale", "clear", "trim", "twice")) {
            images.clear()
            focus(1)
            frame(composerA, annotated(desktop))
            open(desktop, jpegA)
            val old = current!!
            assertTrue(images.parkPicker(old))
            current = when (reason) {
                "peer" -> pickerTicket(2).copy(peer = "elsewhere")
                "lease" -> pickerTicket(2).copy(lease = old.lease)
                "scope" -> pickerTicket(2).copy(pinnedScope = old.pinnedScope)
                "unscoped" -> pickerTicket(2).copy(pinnedScope = null)
                else -> pickerTicket(2)
            }
            when (reason) {
                "clear" -> images.clear()
                "trim" -> images.clearDetails()
                "twice" -> assertTrue(images.resumePicker(current!!))
            }
            assertFalse(reason, images.resumePicker(if (reason == "stale") pickerTicket(3) else current!!))
            current = pickerTicket(2)
            frame(composerA, annotated(desktop))
            assertNull(reason, images.encoded(null, 0))
        }
    }

    @Test fun pickerNeverRevivesRemovedImagesOtherComposersOrOldReservations() {
        for (reason in listOf("composer", "removed", "slot", "render", "transfer", "unauthorized", "noResume")) {
            images.clear()
            focus(1)
            frame(composerB, annotated(desktop))
            open(desktop, jpegB)
            focus(2)
            frame(composerA, annotated(desktop), annotated(phone))
            open(desktop, jpegA)
            val finish = images.reserve(ImageRequest(current!!, null, 1, phone.id, false))!!
            assertTrue(images.parkPicker(current!!))
            current = pickerTicket(3)
            if (reason != "noResume") assertTrue(images.resumePicker(current!!))
            finish(jpegB)
            when (reason) {
                "composer" -> frame(composerB, annotated(desktop))
                "removed" -> frame(composerA)
                "slot" -> frame(composerA, annotated(desktop.copy(slotId = phone.slotId)))
                "render" -> frame(composerA, annotated(desktop.copy(renderId = phone.renderId)))
                "transfer" -> frame(composerA, annotated(desktop.copy(transfer = phone.transfer)))
                "unauthorized" -> frame(composerA, annotated(desktop.copy(canPreview = false)))
                else -> frame(composerA, annotated(desktop))
            }
            assertNull(reason, images.encoded(null, 0))
            images.detach()
            frame(composerA, annotated(desktop), annotated(phone))
            assertNull(images.encoded(null, 1))
            if (reason != "render" && reason != "unauthorized") assertNull(reason, images.encoded(null, 0))
        }
    }

    @Test fun pickerNeedsAnAlreadyVerifiedRenderedImage() {
        focus(1)
        frame(composerA, annotated(first))
        open(first, jpegA)
        assertFalse(images.parkPicker(current!!))
        frame(composerA, annotated(desktop))
        val finish = images.reserve(ImageRequest(current!!, null, 0, desktop.id, false))!!
        assertFalse(images.parkPicker(current!!))
        finish(jpegA)
        frame(composerA, annotated(desktop))
        assertNull(images.encoded(null, 0))
    }

    @Test fun sameButtonRepaintRecoversDetailWithoutReusingItsAction() {
        val normal = first.copy(renderId = "6".repeat(32))
        val redrawn = normal.copy(id = two.id, detailId = "7".repeat(32))
        val overlay = normal.copy(id = three.id, detailId = "8".repeat(32), renderId = "9".repeat(32))
        focus(1)
        frame(composerA, annotated(normal))
        val op = open(normal, jpegA)
        frame(composerA, annotated(overlay, 6))
        assertNull(images.encoded(null, 0))
        assertFalse(normal.sameRender(overlay))
        focus(2)
        frame(composerA, annotated(redrawn, 4))
        assertSame(jpegA, images.encoded(null, 0))
        assertTrue(normal.sameRender(redrawn))
        assertFalse(op.valid(current, redrawn))
        frame(composerA, annotated(redrawn.copy(canPreview = false), 4))
        assertNull(images.encoded(null, 0))
        frame(composerA, annotated(redrawn.copy(renderId = "5".repeat(32)), 4))
        assertNull(images.encoded(null, 0))
        focus(3)
        frame(composerB, annotated(normal))
        assertNull(images.encoded(null, 0))
    }

    @Test fun renderLabelAloneNeverAuthorizesAPreview() {
        val image = first.copy(renderId = "6".repeat(32))
        focus(1)
        for (bad in listOf(image.copy(slotId = ""), image.copy(renderId = "no"))) {
            frame(composerA, annotated(bad))
            assertTrue(images.pinned.isEmpty())
        }
        frame(composerA, annotated(image), annotated(other.copy(renderId = image.renderId)))
        assertTrue(images.pinned.isEmpty())
        frame(composerA, annotated(image))
        open(image, jpegA)
        for (another in listOf(image.copy(slotId = other.slotId), image.copy(renderId = ""))) {
            assertFalse(image.sameRender(another))
            frame(composerA, annotated(another))
            assertNull(images.encoded(null, 0))
        }
    }

    @Test fun receivedDetailSurvivesRenewalDuringDecodeInEitherOrder() {
        for (decodedBeforeStrip in listOf(false, true)) {
            images.clear()
            focus(1)
            frame(composerA, annotated(first))
            val op = ImageRequest(current!!, null, 0, first.id, false)
            val complete = images.reserve(op)!!
            assertNull(images.encoded(null, 0))
            focus(2)
            if (decodedBeforeStrip) complete(jpegA)
            assertNull(images.encoded(null, 0))
            frame(composerA, annotated(first.copy(id = three.id)))
            if (!decodedBeforeStrip) complete(jpegA)
            assertSame(jpegA, images.encoded(null, 0))
            assertFalse(op.valid(current, images.access(null, 0)))
        }
    }

    @Test fun lateDecodedReservationCannotRecreateRemovedOrClearedDetails() {
        for (invalidate in listOf("reset", "remove", "forget", "pressure", "invalid", "newer", "different")) {
            images.clear()
            focus(1)
            frame(composerA, annotated(first))
            val op = ImageRequest(current!!, null, 0, first.id, false)
            val finish = images.reserve(op)!!
            when (invalidate) {
                "reset" -> images.clear()
                "remove" -> frame(composerA)
                "forget" -> images.forgetDetail(first.id)
                "pressure" -> images.clearDetails()
                "invalid" -> finish(null)
                "newer" -> open(first, jpegB)
                "different" -> frame(composerA, annotated(first, 4))
            }
            finish(jpegA)
            focus(2)
            frame(composerA, annotated(first))
            if (invalidate == "newer") assertSame(jpegB, images.encoded(null, 0))
            else assertNull(invalidate, images.encoded(null, 0))
        }
    }

    @Test fun changedDecorationCanOnlyRestoreTheOriginalExactVersionOfTheSameButton() {
        focus(1)
        frame(composerA, annotated(first), annotated(other))
        open(first, jpegA)
        val tinted = first.copy(id = three.id, detailId = "0".repeat(32))
        frame(composerA, annotated(tinted, 4), annotated(other))
        assertNull(images.encoded(null, 0))
        focus(2)
        frame(composerA, annotated(other), annotated(first))
        assertSame(jpegA, images.encoded(null, 1))
        frame(composerA, annotated(first.copy(slotId = "1".repeat(32))))
        assertNull(images.encoded(null, 0))
        frame(composerA, annotated(first))
        assertNull(images.encoded(null, 0))
    }

    @Test fun confirmedRemovalAlsoRevokesParkedVersionsAndLateDecodes() {
        focus(1)
        frame(composerA, annotated(first), annotated(other))
        val late = open(first, jpegA)
        images.receive(current!!, "", false, listOf(annotated(other)), composerA)
        assertNull(images.access(null, 0))
        images.remember(late, Photo(4), jpegA)
        drain()
        frame(composerA, annotated(first))
        assertNull(images.encoded(null, 0))
        open(first, jpegA)
        frame(composerA, annotated(first.copy(id = three.id, detailId = "0".repeat(32)), 4))
        images.forgetDetail(three.id)
        frame(composerA, annotated(first))
        assertNull(images.encoded(null, 0))
    }

    @Test fun partialFrameDoesNotLetAStaleOperationRestoreADeletedImage() {
        focus(1)
        frame(composerA, annotated(first), annotated(other))
        val op = ImageRequest(current!!, null, 0, first.id, false)
        images.receive(current!!, "", false, listOf(annotated(other)), composerA, true)
        images.remember(op, Photo(1), jpegA)
        frame(composerA, annotated(first), annotated(other))
        assertNull(images.encoded(null, 0))
    }

    @Test fun cannotMergeDuplicateOrUnscopedSlots() {
        focus(1)
        for (bad in listOf(other.copy(slotId = first.slotId), other.copy(slotId = "!"), sibling)) {
            frame(composerA, annotated(first), annotated(bad))
            assertTrue(images.pinned.isEmpty())
        }
        display(annotated(one.copy(slotId = first.slotId)))
        assertTrue(images.pinned.isEmpty())
    }

    @Test fun restoringCachedBytesKeepsTransferIdentityWhenHintTemporarilyDisappears() {
        focus(1)
        val sent = first.copy(transfer = "254b525e-cd59-4966-ad87-b91ea91600f5")
        frame(composerA, annotated(sent))
        open(sent, jpegA)
        focus(2)
        frame(composerA, annotated(first))
        val data = images.encoded(null, 0)!!
        open(first, data)
        frame(composerA, annotated(sent))
        assertSame(jpegA, images.encoded(null, 0))
        frame(composerA, annotated(sent.copy(transfer = "354b525e-cd59-4966-ad87-b91ea91600f5")))
        assertNull(images.encoded(null, 0))
    }

    @Test fun originalAndRemoteDetailForTheSameRowNeverOverwriteEachOther() {
        focus(1)
        frame(composerA, annotated(verified))
        open(verified, jpegA)
        val local = send(local = Photo(4, 10))
        assertSame(local, images.original(null, 0))
        assertSame(jpegA, images.encoded(null, 0))
        images.originals.clear()
        assertNull(images.original(null, 0))
        assertSame(jpegA, images.encoded(null, 0))
    }

    private val third = three.copy(detailId = "3".repeat(32), slotId = "4".repeat(32), renderId = "5".repeat(32))

    private fun threeUploads(repeatLast: Boolean, identify: Boolean = false): Pair<List<ImageAccess>, List<Photo>> {
        images.clear()
        focus(1)
        images.originals.bind("peer", "file")
        val photos = List(3) { Photo(it, 3) }
        val strip = listOf(desktop, phone, third).mapIndexed { i, row ->
            row.copy(transfer = java.util.UUID(1, i.toLong()).toString(),
                contentSha256 = "%064x".format(if (repeatLast && i == 2) 1 else i),
                sourceId = if (identify) "%064x".format(i + 71) else null)
        }
        for ((i, row) in strip.withIndex()) {
            if (i > 0) {
                assertTrue(images.parkPicker(current!!))
                current = pickerTicket(i + 1)
                assertTrue(images.resumePicker(current!!))
                images.receive(current!!, "", false, emptyList(), composerA, true)
            }
            images.uploaded(row.transfer, photos[i], row.contentSha256, row.contentSha256)
            frame(composerA, *strip.take(i + 1).map { annotated(it) }.toTypedArray())
            assertFalse(images.verifying)
        }
        val expected = if (repeatLast) listOf(photos[0], photos[1], photos[1]) else photos
        expected.forEachIndexed { i, value ->
            assertSame(value, images.original(null, i))
            assertNull(images.encoded(null, i))
        }
        return strip to expected
    }

    @Test fun galleryLastPhotoSurvivesEvenWhenItTakesEveryLabelOfTheRemovedMiddleButton() {
        val (strip, photos) = threeUploads(false, identify = true)
        val (a, b, c) = strip
        images.forgetDetail(b.id)
        val moved = b.copy(transfer = c.transfer, contentSha256 = c.contentSha256, sourceId = c.sourceId)
        frame(composerA, annotated(a), annotated(moved, 4))
        assertSame(photos[2], images.original(null, 1))
    }

    // 1.5 frames deliberately omit the old button, rendering and detail labels.
    private val sourceA = one.copy(sourceId = "4".repeat(64))
    private val sourceB = two.copy(sourceId = "5".repeat(64))
    private val sourceC = three.copy(sourceId = "6".repeat(64))
    private val uploadA = sourceA.copy(transfer = verified.transfer, contentSha256 = sha)

    @Test fun sourceOnlyGalleryUploadsSurvivePickerPartialAndCompleteRebuildsEvenWithIdenticalFiles() {
        for (repeatLast in listOf(true, false)) {
            val (strip, photos) = threeUploads(repeatLast, identify = true)
            val (a, b, c) = strip
            // A successful picker return with no old labels, then the
            // receiver briefly loses the source of the third image.
            assertTrue(images.parkPicker(current!!))
            current = pickerTicket(7)
            assertTrue(images.resumePicker(current!!))
            val rowA = one.copy(sourceId = a.sourceId, canPreview = false)
            val rowB = two.copy(sourceId = b.sourceId)
            val rowC = three.copy(sourceId = c.sourceId)
            frame(composerA, annotated(rowA), annotated(rowB), annotated(rowC.copy(sourceId = "")))
            assertSame(photos[0], images.original(null, 0))
            assertNull(images.original(null, 2))
            frame(composerA, annotated(rowA), annotated(rowB), annotated(rowC))
            photos.forEachIndexed { i, photo -> assertSame(photo, images.original(null, i)) }
            val remove = ImageRequest(current!!, null, 1, rowB.id, true, source = rowB)
            assertTrue(remove.revalidate(current, images::access))
            images.forgetDetail(rowB.id)
            val shifted = rowC.copy(id = rowB.id, canPreview = false)
            images.receive(current!!, "", false, listOf(annotated(rowA)), composerA, true)
            images.receive(current!!, "", false, listOf(annotated(rowA), annotated(shifted, 4)), composerA)
            drain()
            assertFalse(remove.revalidate(current, images::access))
            assertSame(photos[2], images.original(null, 1))
            val lease = current!!.lease
            focus(8)
            current = current!!.copy(lease = lease) // A focus return, not a second picker transition.
            frame(composerA, annotated(shifted), annotated(rowA), annotated(rowB.copy(id = rowC.id)))
            assertSame(photos[2], images.original(null, 0))
            assertSame(photos[0], images.original(null, 1))
            assertNull(images.original(null, 2))
            focus(9) // Subscription changed without a picker handoff.
            frame(composerA, annotated(shifted), annotated(rowA))
            assertNull(images.original(null, 0))
            assertNull(images.original(null, 1))
        }
    }

    @Test fun sourceJpegsSurviveEveryRemovalAndRepaintEvenIfAllActionTokensAreRecycled() {
        for (count in 2..MAX_IMAGES) for (removed in 0 until count) for (phone in listOf(true, false)) {
            images.clear()
            focus(1)
            val strip = List(count) { one.copy(id = "%032x".format(it), sourceId = "%064x".format(it + 37)) }
            val data = List(count) { byteArrayOf(it.toByte()) }
            frame(composerA, *strip.map { annotated(it) }.toTypedArray())
            val requests = strip.mapIndexed { i, row -> open(row, data[i], i) }
            if (phone) images.forgetDetail(strip[removed].id)
            val remaining = strip.indices.filterNot { it == removed }
            val shifted = remaining.mapIndexed { index, i ->
                annotated(strip[i].copy(id = strip[index].id, canPreview = false), 4)
            }
            images.receive(current!!, "", false, shifted.drop(1), composerA, true)
            images.receive(current!!, "", false, shifted, composerA, true)
            images.receive(current!!, "", false, shifted, composerA)
            drain()
            assertFalse(requests[removed].revalidate(current, images::access))
            images.remember(requests[removed], Photo(8), byteArrayOf(9))
            remaining.forEachIndexed { i, old -> assertSame(data[old], images.encoded(null, i)) }
            focus(2)
            frame(composerA, *strip.map { annotated(it) }.toTypedArray())
            assertNull(images.encoded(null, removed))
            remaining.forEach { i -> assertSame(data[i], images.encoded(null, i)) }
        }
    }

    @Test fun duplicateSourceSharesOnlyPixelsAndRetiresOnLastConfirmedRemoval() {
        for (partial in listOf(false, true)) {
            images.clear()
            focus(1)
            val local = send(uploadA)
            val duplicate = uploadA.copy(id = two.id)
            frame(composerA, annotated(uploadA), annotated(duplicate))
            open(uploadA, jpegA)
            assertSame(local, images.original(null, 1))
            assertSame(jpegA, images.encoded(null, 1))
            if (partial) {
                images.receive(current!!, "", false, listOf(annotated(uploadA)), composerA, true)
                drain()
            }
            images.forgetDetail(uploadA.id)
            assertNull(images.access(null, 0))
            frame(composerA, annotated(duplicate, 4))
            assertSame(local, images.original(null, 0))
            assertSame(jpegA, images.encoded(null, 0))
            images.forgetDetail(duplicate.id)
            frame(composerA, annotated(uploadA))
            assertNull(images.original(null, 0))
            assertNull(images.encoded(null, 0))
        }
    }

    @Test fun missingOrInvalidSourceNeverFallsBackToActionTransferOrLegacyLabels() {
        focus(1)
        val local = send(uploadA)
        val row = verified.copy(sourceId = uploadA.sourceId)
        frame(composerA, annotated(row))
        val request = open(row, jpegA)
        for (value in listOf("", "bad", "A".repeat(64), "0".repeat(65))) {
            frame(composerA, annotated(row.copy(sourceId = value)))
            assertNull(images.original(null, 0))
            assertNull(images.encoded(null, 0))
            assertFalse(request.revalidate(current, images::access))
            frame(composerA, annotated(row))
            assertSame(local, images.original(null, 0))
            assertSame(jpegA, images.encoded(null, 0))
        }
        frame(composerA, annotated(row.copy(sourceId = sourceB.sourceId)))
        assertNull(images.original(null, 0))
        assertNull(images.encoded(null, 0))
        assertFalse(request.revalidate(current, images::access))
        frame(composerA, annotated(row))
        assertNull(images.original(null, 0))
        assertNull(images.encoded(null, 0))
    }

    @Test fun receiptAndFreshSourceCanArriveInEitherOrderButNeverAuthorizeAnOldTap() {
        for (first in listOf(true, false)) {
            images.clear()
            focus(1)
            frame(composerA, annotated(sourceB))
            val old = ImageRequest(current!!, null, 0, sourceB.id, true, source = sourceB)
            val moved = uploadA.copy(id = sourceB.id)
            val rows = listOf(annotated(moved))
            images.receive(current!!, "", false, rows, composerA)
            worker.removeFirst().invoke()
            assertFalse(old.revalidate(current, images::access))
            if (first) drain()
            val local = send(uploadA)
            if (!first) {
                assertTrue(images.verifying)
                assertNull(images.original(null, 0))
                drain()
            }
            assertFalse(images.verifying)
            assertSame(local, images.original(null, 0))
            assertFalse(old.revalidate(current, images::access))
        }
    }

    @Test fun contradictoryPhoneProofForSharedSourceRevokesThatSourceButNotSiblings() {
        focus(1)
        send(uploadA)
        frame(composerA, annotated(uploadA), annotated(sourceC))
        open(uploadA, jpegA)
        open(sourceC, jpegB, 1)
        val conflict = uploadA.copy(id = two.id, transfer = duplicate.transfer, contentSha256 = "b".repeat(64))
        frame(composerA, annotated(uploadA), annotated(conflict), annotated(sourceC))
        assertTrue(images.pinned.isEmpty())
        frame(composerA, annotated(uploadA), annotated(sourceC))
        assertNull(images.original(null, 0))
        assertNull(images.encoded(null, 0))
        assertSame(jpegB, images.encoded(null, 1))
    }

    @Test fun sourceBoundLateJpegRestoresOnlyInItsOriginalComposerAndConnection() {
        focus(1)
        val local = send(uploadA)
        frame(composerA, annotated(uploadA), annotated(sourceB))
        val request = ImageRequest(current!!, null, 1, sourceB.id, false, source = sourceB)
        val finish = images.reserve(request)!!
        focus(2)
        frame(composerB, annotated(uploadA), annotated(sourceB))
        finish(jpegB)
        assertNull(images.original(null, 0))
        assertNull(images.encoded(null, 1))
        focus(3)
        frame(composerA, annotated(sourceB.copy(id = three.id), 4), annotated(sourceA))
        assertSame(jpegB, images.encoded(null, 0))
        assertSame(local, images.original(null, 1))
        assertFalse(request.revalidate(current, images::access))
        assertTrue(images.parkPicker(current!!))
        current = pickerTicket(4)
        assertTrue(images.resumePicker(current!!))
        frame(composerA, annotated(sourceA), annotated(sourceB))
        assertSame(local, images.original(null, 0))
        assertSame(jpegB, images.encoded(null, 1))
        images.clear()
        focus(5)
        images.originals.bind("peer", "file")
        frame(composerA, annotated(uploadA), annotated(sourceB))
        assertNull(images.original(null, 0))
        assertNull(images.encoded(null, 1))
    }

    @Test fun threeGalleryUploadsKeepTheLastOriginalThroughRemovalAndProvisionalFrames() {
        for (repeatLast in listOf(false, true)) for (transition in listOf("absent", "hidden", "slot", "hint")) {
            val (strip, photos) = threeUploads(repeatLast)
            val (a, b, c) = strip
            images.forgetDetail(b.id)
            assertNull(images.access(null, 1))
            val moved = c.copy(id = "9".repeat(32), detailId = "8".repeat(32))
            val provisional = when (transition) {
                "hidden" -> moved.copy(transfer = "", contentSha256 = "")
                "slot" -> moved.copy(slotId = b.slotId)
                "hint" -> moved.copy(contentSha256 = "")
                else -> null
            }
            val rows = listOfNotNull(annotated(a), provisional?.let { annotated(it, 4) })
            images.receive(current!!, "", false, rows, composerA, true)
            drain()
            assertNull(transition, images.original(null, 1))
            frame(composerA, annotated(a), annotated(moved, 4))
            assertSame(transition, photos[0], images.original(null, 0))
            assertSame(transition, photos[2], images.original(null, 1))
            // Repeating the old row cannot restore the removed occurrence,
            // even if it used the exact same encoded file as its survivor.
            frame(composerA, annotated(a), annotated(b), annotated(moved, 4))
            assertNull(images.original(null, 1))
            assertSame(photos[2], images.original(null, 2))
        }
    }

    @Test fun contradictoryDigestAndReassignmentStillRevokeTheOriginal() {
        for (reason in listOf("digest", "slot", "ownership", "replacement", "hint")) {
            val (strip, photos) = threeUploads(false)
            val (a, b, c) = strip
            images.forgetDetail(b.id)
            val stale = c.copy(slotId = b.slotId)
            val conflict = when (reason) {
                "slot" -> listOf(stale)
                "ownership" -> listOf(c.copy(transfer = b.transfer))
                "replacement" -> listOf(stale, b.copy(slotId = c.slotId))
                "hint" -> listOf(c.copy(contentSha256 = ""))
                else -> listOf(stale.copy(contentSha256 = b.contentSha256))
            }
            images.receive(current!!, "", false, (listOf(a) + conflict).map { annotated(it) },
                composerA, partial = reason == "digest" || reason == "replacement")
            drain()
            assertNull(reason, images.original(null, 1))
            frame(composerA, annotated(a), annotated(c))
            assertNull(reason, images.original(null, 1))
            assertSame(photos[0], images.original(null, 0))
        }
    }

    @Test fun removingAnyOfTwoToEightTilesKeepsEveryOtherJpegThroughALeftShift() {
        for (count in 2..MAX_IMAGES) for (removed in 0 until count) for (byPhone in listOf(false, true)) {
            images.clear()
            focus(1)
            fun token(n: Int) = "%032x".format(n)
            val strip = List(count) { i ->
                desktop.copy(id = token(i), detailId = token(i + 20), slotId = token(i + 40), renderId = token(i + 60))
            }
            val data = List(count) { byteArrayOf(it.toByte()) }
            frame(composerA, *strip.map { annotated(it) }.toTypedArray())
            // Every tile has the same thumbnail. Only the logical slot and
            // render can distinguish them when all action tokens change.
            val requests = strip.mapIndexed { i, row -> open(row, data[i], i) }
            if (byPhone) images.forgetDetail(strip[removed].id)
            val remaining = strip.indices.filterNot { it == removed }
            val shifted = remaining.map { i -> annotated(strip[i].copy(id = token(i + 80), detailId = token(i + 100)), 4) }
            images.receive(current!!, "", false, shifted.drop(1), composerA, true)
            images.receive(current!!, "", false, shifted, composerA, true)
            images.receive(current!!, "", false, shifted, composerA, false)
            images.remember(requests[removed], Photo(8), byteArrayOf(9))
            if (byPhone) focus(2)
            frame(composerA, *shifted.toTypedArray())
            remaining.forEachIndexed { i, old -> assertSame(data[old], images.encoded(null, i)) }
            val replacement = strip[removed].copy(slotId = token(120), renderId = token(121))
            frame(composerA, annotated(replacement), *shifted.toTypedArray())
            assertNull(images.encoded(null, 0))
            remaining.forEachIndexed { i, old -> assertSame(data[old], images.encoded(null, i + 1)) }
            frame(composerA, annotated(strip[removed]), *shifted.toTypedArray())
            assertNull(images.encoded(null, 0))
        }
    }

    @Test fun removalAcknowledgmentDisablesTheOldActionEvenBeforeTheNextFrame() {
        focus(1)
        frame(composerA, annotated(desktop), annotated(third))
        val late = open(desktop, jpegA)
        open(third, jpegB, 1)
        images.forgetDetail(desktop.id)
        assertNull(images.access(null, 0))
        images.remember(late, Photo(13), jpegA)
        assertNull(images.encoded(null, 0))
        assertSame(jpegB, images.encoded(null, 1))
        frame(composerA, annotated(third))
        assertSame(jpegB, images.encoded(null, 0))
    }

    @Test fun remoteDecodeFailureIsNotARemovalAndCannotRevokeAnIndependentOriginal() {
        focus(1)
        val local = send()
        frame(composerA, annotated(verified))
        open(verified, jpegA)
        images.forgetDetail(verified.id, removed = false)
        assertNull(images.encoded(null, 0))
        assertSame(local, images.original(null, 0))
        assertSame(verified, images.access(null, 0))
    }

    @Test fun corruptSiblingDuringRemovalCannotDeleteHealthyDetailsOrUpload() {
        for (partial in listOf(true, false)) {
            images.clear()
            focus(1)
            val local = send()
            frame(composerA, annotated(desktop), annotated(verified), annotated(third))
            open(desktop, jpegA)
            open(third, jpegB, 2)
            // A broken transition must hide the whole strip and revoke the
            // broken tile only, including when a sibling was temporarily hidden.
            val rows = listOfNotNull(annotated(third, 9), annotated(verified),
                if (partial) null else annotated(desktop))
            images.receive(current!!, "", false, rows, composerA, partial)
            drain()
            assertTrue(images.pinned.isEmpty())
            frame(composerA, annotated(verified), annotated(desktop), annotated(third))
            assertSame(local, images.original(null, 0))
            assertSame(jpegA, images.encoded(null, 1))
            assertNull(images.encoded(null, 2))
        }
    }

    @Test fun ambiguousTransitionCannotRemoveOtherSlotsOrExposeConflictingDetails() {
        for (bad in listOf(annotated(third), annotated(third.copy(id = "invalid")))) {
            images.clear()
            focus(1)
            val local = send()
            frame(composerA, annotated(desktop), annotated(verified), annotated(third))
            open(desktop, jpegA)
            open(third, jpegB, 2)
            images.receive(current!!, "", false,
                listOf(annotated(verified), annotated(third), bad, annotated(desktop)), composerA, true)
            drain()
            assertTrue(images.pinned.isEmpty())
            frame(composerA, annotated(verified), annotated(desktop), annotated(third))
            assertSame(local, images.original(null, 0))
            assertSame(jpegA, images.encoded(null, 1))
            assertNull(images.encoded(null, 2))
        }
    }

    @Test fun malformedPartialWhileTwoSiblingsAreAlreadyHiddenDoesNotConfirmDeletion() {
        focus(1)
        val local = send()
        frame(composerA, annotated(desktop), annotated(verified), annotated(third))
        open(desktop, jpegA)
        open(third, jpegB, 2)
        images.receive(current!!, "", false, listOf(annotated(third)), composerA, true)
        drain()
        images.receive(current!!, "", false, listOf(annotated(third), annotated(third)), composerA, true)
        drain()
        assertTrue(images.pinned.isEmpty())
        frame(composerA, annotated(verified), annotated(desktop), annotated(third))
        assertSame(local, images.original(null, 0))
        assertSame(jpegA, images.encoded(null, 1))
        assertNull(images.encoded(null, 2))
    }

    @Test fun anotherComposerCannotRevokeAnUploadByRepeatingItsTransfer() {
        focus(1)
        val local = send()
        frame(composerA, annotated(verified))
        focus(2)
        frame(composerB, annotated(verified))
        assertNull(images.original(null, 0))
        images.forgetDetail(verified.id)
        focus(3)
        frame(composerA, annotated(verified))
        assertSame(local, images.original(null, 0))
    }

    @Test fun aLateRemovalOrReadCannotFollowAReusedActionTokenToASibling() {
        focus(1)
        frame(composerA, annotated(desktop), annotated(third))
        val remove = ImageRequest(current!!, null, 0, desktop.id, true, source = desktop)
        val read = ImageRequest(current!!, null, 0, desktop.id, false, source = desktop)
        val replacement = third.copy(id = desktop.id)
        frame(composerA, annotated(replacement))
        assertFalse(remove.revalidate(current, images::access))
        assertFalse(read.revalidate(current, images::access))
        images.remember(read, Photo(2), jpegA)
        assertNull(images.encoded(null, 0))
    }

    @Test fun repaintVariantsAreEvictedBeforeTheOnlyDetailOfASurvivingSibling() {
        focus(1)
        frame(composerA, annotated(desktop), annotated(third))
        open(desktop, jpegA)
        open(third, jpegB, 1)
        val repaint = third.copy(id = two.id, renderId = "8".repeat(32), detailId = "9".repeat(32))
        frame(composerA, annotated(desktop), annotated(repaint, 4))
        open(repaint, ByteArray(7), 1)
        images.forgetDetail(repaint.id)
        frame(composerA, annotated(desktop))
        assertSame(jpegA, images.encoded(null, 0))
    }

    private fun focus(n: Int) {
        current = null
        images.detach()
        assertTrue(images.pinned.isEmpty())
        assertNull(images.encoded(null, 0))
        current = scoped.copy(id = "field-$n", epoch = "epoch-$n", pinnedScope = "%032x".format(n))
        images.detach() // A target and its first mirror can both invalidate the active strip.
    }

    private fun frame(composer: String, vararg rows: PreviewSource) {
        images.receive(current!!, "", false, rows.toList(), composer)
        drain()
    }

    private fun open(pin: ImageAccess, jpeg: ByteArray, index: Int = 0): ImageRequest {
        val op = ImageRequest(current!!, null, index, pin.id, false, source = pin)
        images.remember(op, Photo(12), jpeg)
        assertSame(jpeg, images.encoded(null, index))
        return op
    }

    @Test fun refocusRequiresFreshlyDecodedStripAndCannotReuseActionTickets() {
        focus(1)
        frame(composerA, annotated(pin), annotated(sibling))
        val first = open(pin, jpegA)
        open(sibling, jpegB, 1)
        val old = current!!
        focus(2)
        val back = pin.copy(id = three.id)
        val returned = listOf(annotated(sibling.copy(id = one.id)), annotated(back))
        images.receive(old, "", false, returned, composerA)
        assertTrue(worker.isEmpty())
        images.receive(current!!, "", false, returned, composerA)
        worker.removeFirst().invoke()
        assertNull(images.encoded(null, 1))
        drain()
        assertSame(jpegA, images.encoded(null, 1))
        assertSame(jpegB, images.encoded(null, 0))
        assertNull(images.detail(null, 1)) // Only compressed bytes survive the trip.
        assertFalse(first.valid(current, back))
        images.remember(first, Photo(42), jpegB)
        assertSame(jpegA, images.encoded(null, 1))
        images.forgetDetail(back.id)
        focus(3)
        frame(composerA, annotated(pin), annotated(sibling))
        assertNull(images.encoded(null, 0))
        assertSame(jpegB, images.encoded(null, 1))
    }

    @Test fun identicalImagesInDifferentComposersAreIsolatedEvenIfIdsCollide() {
        focus(1)
        frame(composerA, annotated(pin))
        open(pin, jpegA)
        focus(2)
        frame(composerB, annotated(pin))
        assertNull(images.encoded(null, 0))
        open(pin, jpegB)
        repeat(16) {
            focus(3 + it)
            val a = it % 2 == 0
            frame(if (a) composerA else composerB, annotated(pin))
            assertSame(if (a) jpegA else jpegB, images.encoded(null, 0))
        }
        focus(20)
        frame(composerA) // Removed while away, before any thumbnail was shown.
        frame(composerA, annotated(pin))
        assertNull(images.encoded(null, 0))
        focus(21)
        frame(composerB, annotated(pin))
        assertSame(jpegB, images.encoded(null, 0))
    }

    @Test fun noMatchByIndexPixelsAloneOrStaleIdentifier() {
        for (replacement in listOf(annotated(sibling), annotated(pin, 4),
            annotated(pin.copy(transfer = "254b525e-cd59-4966-ad87-b91ea91600f5")))) {
            focus(1)
            frame(composerA, annotated(pin))
            open(pin, jpegA)
            focus(2)
            frame(composerA, replacement)
            assertNull(images.encoded(null, 0))
            frame(composerA, annotated(pin))
            assertNull(images.encoded(null, 0))
        }
    }

    @Test fun partiallyObscuredReturnKeepsUnseenDetailsButNeverDisplaysUnverifiedImages() {
        focus(1)
        frame(composerA, annotated(pin), annotated(sibling))
        open(pin, jpegA)
        open(sibling, jpegB, 1)
        focus(2)
        val visible = listOf(annotated(pin))
        images.receive(current!!, "", false, visible, composerA, partial = true)
        drain()
        assertEquals(1, images.pinned.size)
        assertSame(jpegA, images.encoded(null, 0))
        assertNull(images.encoded(null, 1))
        frame(composerA, annotated(pin), annotated(sibling))
        assertSame(jpegB, images.encoded(null, 1))
        images.receive(current!!, "", false, visible, composerA, partial = true)
        drain()
        frame(composerA, annotated(pin)) // Same visible strip, now a confirmed removal.
        frame(composerA, annotated(pin), annotated(sibling))
        assertNull(images.encoded(null, 1))
        assertSame(jpegA, images.encoded(null, 0))
    }

    @Test fun lossConfirmedJustBeforeBlurIsNotForgottenWhileWaitingForDecoder() {
        focus(1)
        frame(composerA, annotated(pin), annotated(sibling))
        open(sibling, jpegB, 1)
        images.receive(current!!, "", false, listOf(annotated(pin)), composerA)
        focus(2)
        frame(composerA, annotated(pin), annotated(sibling))
        assertNull(images.encoded(null, 1))
    }

    @Test fun authorizationAndTransferHintsCanRecoverWithoutConfusingAnotherTransfer() {
        val transferred = pin.copy(transfer = "254b525e-cd59-4966-ad87-b91ea91600f5")
        focus(1)
        frame(composerA, annotated(transferred))
        open(transferred, jpegA)
        focus(2)
        frame(composerA, annotated(pin.copy(canPreview = false)))
        assertNull(images.encoded(null, 0))
        frame(composerA, annotated(pin))
        assertSame(jpegA, images.encoded(null, 0))
        frame(composerA, annotated(pin.copy(transfer = "354b525e-cd59-4966-ad87-b91ea91600f5")))
        assertNull(images.encoded(null, 0))
    }

    @Test fun lateDecodeAfterDetachAndDropOnSessionEndCannotRestoreAnOldImage() {
        for (reason in listOf("peer", "lease", "stop", "trim")) {
            focus(1)
            frame(composerA, annotated(pin))
            open(pin, jpegA)
            focus(2)
            images.receive(current!!, "", false, listOf(annotated(pin)), composerA)
            worker.removeFirst().invoke()
            focus(3)
            drain()
            assertTrue(images.pinned.isEmpty())
            when (reason) {
                "peer" -> current = current!!.copy(peer = "other")
                "lease" -> current = current!!.copy(lease = "other")
                "stop" -> images.clear()
                else -> images.clearDetails()
            }
            frame(composerA, annotated(pin))
            assertNull(images.encoded(null, 0))
        }
    }

    @Test fun rejectAmbiguousCacheKeysAndNeverRestoreAnUnnegotiatedImage() {
        focus(1)
        display(annotated(one))
        open(one, jpegA)
        focus(2)
        display(annotated(one))
        assertNull(images.encoded(null, 0))
        for (bad in listOf(null, 17, "", "A".repeat(32), true)) {
            images.receive(current!!, "", false, listOf(annotated(pin)), bad)
            drain()
            assertTrue(images.pinned.isEmpty())
        }
        frame(composerA, annotated(pin), annotated(sibling.copy(detailId = pin.detailId)))
        assertTrue(images.pinned.isEmpty())
        frame(composerA, annotated(one))
        assertTrue(images.pinned.isEmpty())
        current = original
        images.receive(original, body, true, listOf(annotated(pin, pos = 3)), composerA)
        drain()
        assertNull(images.inline(3))
    }

    @Test fun inactiveComposersShareOneBoundedLruBudget() {
        for (i in 1..9) {
            focus(i)
            frame("%032x".format(i), annotated(pin))
            open(pin, byteArrayOf(i.toByte()))
        }
        focus(10)
        frame("%032x".format(1), annotated(pin))
        assertNull(images.encoded(null, 0))
        focus(11)
        frame("%032x".format(2), annotated(pin))
        assertArrayEquals(byteArrayOf(2), images.encoded(null, 0))
    }

    @Test fun originalRequiresFreshProofInTheSameComposerAfterBlur() {
        focus(1)
        val photo = send()
        frame(composerA, annotated(verified))
        assertSame(photo, images.original(null, 0))
        images.originals.bind(null, null)
        focus(2)
        images.originals.bind("peer", "other")
        frame(composerB, annotated(verified))
        assertNull(images.original(null, 0))
        focus(3)
        images.originals.bind("peer", "new")
        frame(composerA, annotated(verified.copy(transfer = "", contentSha256 = "")))
        assertNull(images.original(null, 0))
        frame(composerA, annotated(verified.copy(id = three.id)))
        assertSame(photo, images.original(null, 0))
        images.clearDetails()
        assertNull(images.original(null, 0))
    }

    @Test fun onlyNegotiatedScopedPinnedFramesCanCrossTextChanges() {
        assertEquals(scope, pinnedScope(scope, false))
        assertNull(pinnedScope(scope, true))
        for (bad in listOf(null, true, "bad", "A".repeat(32), "0".repeat(31)))
            assertNull(pinnedScope(bad, false))
        assertTrue(scoped.acceptsPreview("lease", "field", "older", 3, true, scope))
        assertTrue(scoped.acceptsPreview("lease", "field", "newer", 11L, true, scope))
        assertFalse(scoped.acceptsPreview("different", "field", "epoch", 6, true, scope))
        assertFalse(scoped.acceptsPreview("lease", "different", "epoch", 6, true, scope))
        assertFalse(scoped.acceptsPreview("lease", "field", "", 6, true, scope))
        for (bad in listOf(null, -1, -1L, "6", false, 6.0))
            assertFalse(scoped.acceptsPreview("lease", "field", "epoch", bad, true, scope))
        for (bad in listOf(null, "", "b".repeat(32), 7))
            assertFalse(scoped.acceptsPreview("lease", "field", "epoch", 6, true, bad))
        for (bad in listOf(null, "true", false))
            assertFalse(scoped.acceptsPreview("lease", "field", "epoch", 6, bad, scope))
        assertTrue(original.acceptsPreview("lease", "field", "epoch", 6, null, null))
        assertFalse(original.acceptsPreview("lease", "field", "epoch", 5, null, null))
        assertFalse(original.acceptsPreview("lease", "field", "epoch", 6, true, scope))
        current = scoped
        images.receive(scoped, body, true, listOf(annotated(one, pos = 3)))
        drain()
        assertNull(images.inline(3))
    }

    @Test fun newPinnedStripDecodesOnceEvenWhenTypingAndDesktopStateKeepAdvancing() {
        current = scoped
        images.receive(scoped, "", false, listOf(annotated(one)))
        repeat(120) {
            images.after(Patch(0, 0, "a", 1, 1))
            current = scoped.copy(epoch = "epoch-$it", revision = 7L + it)
            images.receive(current!!, "typing", false, listOf(annotated(one)))
        }
        worker.removeFirst().invoke()
        images.after(Patch(0, 0, "", 0, 0))
        current = scoped.copy(epoch = "correction", revision = 0)
        drain()
        assertEquals(1, changes)
        assertEquals(1, calls)
        assertEquals(3, images.pinned.single().id)
        assertFalse(ImageRequest(scoped, null, 0, one.id, true).valid(current, one))
    }

    @Test fun onlyLatestScopedStripSurvivesDecodeBacklogAndAnEmptyFrameCancelsAll() {
        current = scoped
        images.receive(scoped, "", false, listOf(annotated(one)))
        worker.removeFirst().invoke()
        images.receive(scoped, "", false, listOf(annotated(two, 4)))
        current = scoped.copy(revision = 7)
        images.after(Patch(0, 0, "x", 1, 1))
        drain()
        assertEquals(4, images.pinned.single().id)
        assertEquals(two.id, images.access(null, 0)?.id)
        images.receive(current!!, "x", false, listOf(annotated(three, 1)))
        worker.removeFirst().invoke()
        display()
        assertTrue(images.pinned.isEmpty())
    }

    @Test fun staleScopedResultsCannotCrossPeerLeaseFieldOrScope() {
        for (changed in listOf(null, scoped.copy(peer = "other"), scoped.copy(lease = "next"),
            scoped.copy(id = "new"), scoped.copy(pinnedScope = "b".repeat(32)), original)) {
            current = scoped
            images.receive(scoped, "", false, listOf(annotated(one)))
            worker.removeFirst().invoke()
            current = changed
            drain()
            assertTrue(images.pinned.isEmpty())
        }
        assertEquals(0, changes)
    }

    @Test fun reopenShowsSameDetailAcrossTypingOrReorderButNeverOnSimilarTiles() {
        current = scoped
        display(annotated(one), annotated(two)) // Identical preview bytes, different images.
        val detail = Photo(12)
        images.remember(ImageRequest(scoped, null, 0, one.id, false), detail)
        assertSame(detail, images.detail(null, 0))
        assertNull(images.detail(null, 1))
        images.after(Patch(0, 0, "x", 1, 1))
        current = scoped.copy(epoch = "edited", revision = 8)
        display(annotated(two), annotated(one))
        assertSame(detail, images.detail(null, 1))
        assertNull(images.detail(null, 0))
        display(annotated(two), annotated(one, 1))
        assertNull(images.detail(null, 1))
        display(annotated(one))
        assertNull(images.detail(null, 0))
    }

    @Test fun inlinePictureCanReopenUntilDeletedOrReassigned() {
        receive(annotated(one, pos = 3), mixed = true)
        val detail = Photo(12)
        images.remember(ImageRequest(original, 3, -1, one.id, false), detail)
        assertSame(detail, images.detail(3, -1))
        images.after(Patch(2, 2, "A", 3, 3))
        current = original.copy(revision = 7)
        assertSame(detail, images.detail(4, -1))
        assertNull(images.detail(3, -1))
        images.after(Patch(4, 5, "", 4, 4))
        assertNull(images.detail(4, -1))
        current = original
        receive(annotated(one, pos = 3), mixed = true)
        assertNull(images.detail(3, -1))
        images.remember(ImageRequest(original, 3, -1, one.id, false), detail)
        receive(annotated(two, pos = 3), mixed = true)
        assertNull(images.detail(3, -1))
    }

    @Test fun trimClearRemovalAndTargetChangesCannotResurrectDetails() {
        current = scoped
        display(annotated(one))
        val op = ImageRequest(scoped, null, 0, one.id, false)
        images.remember(op, Photo(12))
        for (changed in listOf(null, scoped.copy(peer = "other"), scoped.copy(lease = "next"),
            scoped.copy(id = "new"), scoped.copy(pinnedScope = "b".repeat(32)), original)) {
            current = changed
            assertNull(images.detail(null, 0))
        }
        current = scoped
        images.clearDetails()
        assertNull(images.detail(null, 0))
        assertEquals(one, images.access(null, 0))
        images.remember(op, Photo(12))
        images.forgetDetail(one.id)
        assertNull(images.detail(null, 0))
        images.remember(op, Photo(12))
        images.clear()
        display(annotated(one))
        assertNull(images.detail(null, 0))
        images.remember(op, Photo(12))
        display()
        display(annotated(one))
        assertNull(images.detail(null, 0))
        images.remember(ImageRequest(original, null, 0, one.id, false), Photo(44))
        assertNull(images.detail(null, 0))
    }

    @Test fun detailCacheEvictsLeastRecentlyViewedAndIgnoresOverBudgetPictures() {
        current = scoped
        display(annotated(one), annotated(two), annotated(three))
        images.remember(ImageRequest(scoped, null, 0, one.id, false), Photo(11))
        images.remember(ImageRequest(scoped, null, 1, two.id, false), Photo(22))
        assertEquals(11, images.detail(null, 0)?.id)
        images.remember(ImageRequest(scoped, null, 2, three.id, false), Photo(33))
        assertEquals(33, images.detail(null, 2)?.id)
        assertEquals(11, images.detail(null, 0)?.id)
        assertNull(images.detail(null, 1))
        images.remember(ImageRequest(scoped, null, 1, two.id, false), Photo(44, 11))
        assertNull(images.detail(null, 1))
        assertEquals(11, images.detail(null, 0)?.id)
        assertEquals(33, images.detail(null, 2)?.id)
    }

    @Test fun temporaryLossOfViewerDoesNotDiscardTheValidatedImage() {
        current = scoped
        display(annotated(one))
        val jpeg = byteArrayOf(1, 2)
        val op = ImageRequest(scoped, null, 0, one.id, false)
        current = scoped.copy(epoch = "caret moved", revision = 9)
        images.remember(op, Photo(21), jpeg)
        display(annotated(one.copy(canPreview = false)))
        assertNull(images.encoded(null, 0))
        assertNull(images.detail(null, 0))
        display(annotated(one))
        assertSame(jpeg, images.encoded(null, 0))
        assertEquals(21, images.detail(null, 0)?.id)
        display(annotated(one, 4))
        assertNull(images.encoded(null, 0))
        display(annotated(one))
        assertNull(images.encoded(null, 0))
    }

    @Test fun compressedImagesSurviveAlternatingLargeViewsAndMildMemoryPressure() {
        current = scoped
        display(annotated(one), annotated(two))
        val a = byteArrayOf(1, 2)
        val b = byteArrayOf(3, 4)
        val opA = ImageRequest(scoped, null, 0, one.id, false)
        val opB = ImageRequest(scoped, null, 1, two.id, false)
        images.remember(opA, Photo(11, 7), a)
        assertEquals(11, images.detail(null, 0)?.id)
        images.remember(opB, Photo(22, 8), b)
        repeat(10) {
            assertSame(a, images.encoded(null, 0))
            assertSame(b, images.encoded(null, 1))
            images.remember(opA, Photo(11, 7), a)
            images.remember(opB, Photo(22, 8), b)
        }
        images.trimBitmaps()
        assertNull(images.detail(null, 0))
        assertNull(images.detail(null, 1))
        display(annotated(two), annotated(one))
        assertSame(b, images.encoded(null, 0))
        assertSame(a, images.encoded(null, 1))
        images.forgetDetail(two.id)
        assertNull(images.encoded(null, 0))
        images.clear()
        display(annotated(one))
        assertNull(images.encoded(null, 0))
    }

    @Test fun compressedCacheStillHonorsTotalBudgetAndTarget() {
        current = scoped
        display(annotated(one), annotated(two))
        val opA = ImageRequest(scoped, null, 0, one.id, false)
        val opB = ImageRequest(scoped, null, 1, two.id, false)
        val bytes = ByteArray(6)
        images.remember(opA, Photo(11, 50), bytes)
        assertNull(images.detail(null, 0))
        assertSame(bytes, images.encoded(null, 0))
        current = scoped.copy(peer = "other")
        assertNull(images.encoded(null, 0))
        current = scoped
        images.remember(opB, Photo(22, 51), ByteArray(6))
        assertNull(images.encoded(null, 0))
        assertNotNull(images.encoded(null, 1))
        images.clearDetails()
        assertNull(images.encoded(null, 1))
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
