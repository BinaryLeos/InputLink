package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Test

class MouseLayoutTest {
    @Test fun singleHandPreferenceAndTwoHandColumnAreIndependent() {
        for (side in listOf(true, false)) {
            assertEquals(side, MouseLayout.SINGLE.buttonsOnLeft(side))
            assertEquals(side, MouseLayout.SINGLE_SWAPPED.buttonsOnLeft(side))
            assertEquals(true, MouseLayout.BUTTONS_LEFT.buttonsOnLeft(side))
            assertEquals(false, MouseLayout.BUTTONS_RIGHT.buttonsOnLeft(side))
        }
    }

    @Test fun eachSavedCodeRestoresTheSameButtonOrderAndSide() {
        val layouts = mapOf(
            "single" to MouseLayout.SINGLE,
            "singleSwapped" to MouseLayout.SINGLE_SWAPPED,
            "buttonsLeft" to MouseLayout.BUTTONS_LEFT,
            "buttonsRight" to MouseLayout.BUTTONS_RIGHT
        )
        for ((code, layout) in layouts) {
            assertEquals(code, layout.code)
            assertEquals(layout, MouseLayout.read { code })
        }
    }

    @Test fun unknownOrInvalidPreferenceRestoresLeftButtonOnLeft() {
        for (bad in listOf(null, "", "unknown", "buttons", 0, false)) {
            assertEquals(MouseLayout.SINGLE, MouseLayout.read { bad as String? })
        }
    }
}
