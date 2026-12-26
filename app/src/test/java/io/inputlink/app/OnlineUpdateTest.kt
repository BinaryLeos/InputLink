package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineUpdateTest {
    private fun action(manual: Boolean = false, due: Boolean = false, available: Boolean = true,
                       ready: Boolean = false, attempted: Boolean = false, idle: Boolean = true) =
        nextUpdateAction(manual, due, available, ready, attempted, idle)

    @Test fun foregroundChecksEvenWithoutAnySavedMode() {
        assertEquals(UpdateAction.CHECK, action(due = true, available = false))
        assertEquals(UpdateAction.IDLE, action(available = false))
        assertEquals(UpdateAction.CHECK, action(manual = true, available = false))
        assertEquals(UpdateAction.CHECK, action(due = true, ready = true))
    }

    @Test fun explicitAndAutomaticRequestsBothRespectOngoingWork() {
        for (manual in listOf(true, false)) {
            assertEquals(UpdateAction.WAIT, action(manual = manual, idle = false))
            assertEquals(UpdateAction.WAIT, action(manual = manual, idle = false, ready = true))
            assertEquals(UpdateAction.PREPARE, action(manual = manual))
            assertEquals(UpdateAction.INSTALL, action(manual = manual, ready = true))
        }
    }

    @Test fun cancelledPromptStaysDismissedUntilManualRetryOrNewVersion() {
        assertEquals(UpdateAction.IDLE, action(attempted = true, ready = true))
        assertEquals(UpdateAction.CHECK, action(due = true, attempted = true))
        assertEquals(UpdateAction.INSTALL, action(manual = true, ready = true, attempted = true))
        assertEquals(UpdateAction.PREPARE, action(manual = true, attempted = true))
        assertEquals(UpdateAction.PREPARE, action(attempted = false))
    }
}
