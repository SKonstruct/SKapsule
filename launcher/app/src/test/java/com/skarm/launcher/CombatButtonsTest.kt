package com.skarm.launcher

import com.skarm.launcher.touch.TouchControlManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CombatButtonsTest {
    @Test
    fun onlyKnownOutOfALevelHidesTheCombatButtons() {
        assertTrue(TouchControlManager.combatButtonsShown(1))
        assertFalse(TouchControlManager.combatButtonsShown(0))
    }

    @Test
    fun anUnknownPlaceNeverLeavesThePlayerWithoutThem() {
        assertTrue(TouchControlManager.combatButtonsShown(-1))
    }
}
