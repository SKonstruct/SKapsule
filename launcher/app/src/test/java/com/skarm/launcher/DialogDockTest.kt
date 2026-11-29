package com.skarm.launcher

import com.skarm.launcher.touch.Box
import com.skarm.launcher.touch.DialogDock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where the selected control's dialog goes: the middle, or the nearest spot to it clear of the control. */
class DialogDockTest {
    private val w = 2000f
    private val h = 900f
    private val dialogW = 480f
    private val dialogH = 360f
    private val tabStrip = Box(w / 2 - 300, 0f, w / 2 + 300, 120f)
    private val done = Box(w - 260, 0f, w, 150f)

    private fun place(avoid: Box?, reserved: List<Box> = emptyList(), dh: Float = dialogH): Box {
        val (x, y) = DialogDock.place(w, h, dialogW, dh, avoid, reserved, margin = 24f, gap = 24f)
        return Box(x, y, x + dialogW, y + dh)
    }

    @Test
    fun withNothingInTheWayItSitsInTheMiddle() {
        val d = place(avoid = null)
        assertEquals((w - dialogW) / 2f, d.left, 0.01f)
        assertEquals((h - dialogH) / 2f, d.top, 0.01f)
    }

    @Test
    fun aControlAwayFromTheMiddleDoesNotMoveIt() {
        val d = place(avoid = Box(100f, 700f, 260f, 860f))
        assertEquals((w - dialogW) / 2f, d.left, 0.01f)
        assertEquals((h - dialogH) / 2f, d.top, 0.01f)
    }

    @Test
    fun aControlInTheMiddleMovesItTheShortestWayClear() {
        val control = Box(w / 2 - 80, h / 2 - 80, w / 2 + 80, h / 2 + 80)
        val d = place(avoid = control)
        assertFalse("dialog covers the control", d.intersects(control))
        // Beside it rather than far off: it stays within one dialog width of the middle.
        assertTrue(Math.abs(d.centerX - w / 2f) <= dialogW)
    }

    @Test
    fun itStaysClearOfTheDoneButton() {
        val d = place(avoid = null, reserved = listOf(tabStrip, done))
        assertFalse("dialog covers Done", d.intersects(done))
        assertFalse("dialog covers the tab strip", d.intersects(tabStrip))
    }

    @Test
    fun itNeverLeavesTheScreen() {
        val d = place(avoid = Box(0f, 0f, w, 300f), reserved = listOf(done), dh = 800f)
        assertTrue(d.left >= 0f && d.top >= 0f && d.right <= w && d.bottom <= h)
    }
}
