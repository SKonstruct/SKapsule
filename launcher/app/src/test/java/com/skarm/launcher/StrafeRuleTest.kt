package com.skarm.launcher

import com.skarm.launcher.touch.strafeHeld
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrafeRuleTest {
    private fun held(
        latched: Boolean = false,
        autoRotateOff: Boolean = false,
        left: Boolean = false,
        right: Boolean = false,
        tapDown: Boolean = false,
        tapSettled: Boolean = false,
    ) = strafeHeld(latched, autoRotateOff, left, right, tapDown, tapSettled)

    @Test
    fun theButtonsLatchAlwaysHolds() {
        assertTrue(held(latched = true))
        assertTrue(held(latched = true, right = true, tapDown = true))
    }

    @Test
    fun withAutoRotateOffOnlyTheLeftStickAloneHolds() {
        assertTrue(held(autoRotateOff = true, left = true))
        assertFalse(held(autoRotateOff = true))
        // The right stick must be free to turn the player.
        assertFalse(held(autoRotateOff = true, left = true, right = true))
    }

    @Test
    fun aTapTurnsThePlayerFirstAndThenTheLeftStickCannotUndoIt() {
        assertFalse(held(left = true, tapDown = true))
        assertTrue(held(left = true, tapDown = true, tapSettled = true))
        assertFalse(held(tapDown = true, tapSettled = true))
        // Auto rotate off: the tap still gets its moment to turn the player.
        assertFalse(held(autoRotateOff = true, left = true, tapDown = true))
        assertTrue(held(autoRotateOff = true, left = true, tapDown = true, tapSettled = true))
    }

    @Test
    fun autoRotateOnLeavesTheLeftStickFreeToTurnThePlayer() {
        assertFalse(held(left = true))
    }
}
