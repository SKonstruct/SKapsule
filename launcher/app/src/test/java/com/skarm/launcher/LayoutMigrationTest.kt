package com.skarm.launcher

import com.google.gson.Gson
import com.skarm.launcher.touch.ControlNode
import com.skarm.launcher.touch.ControlType
import com.skarm.launcher.touch.TouchControlManager
import com.skarm.launcher.touch.TouchLayoutData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutMigrationTest {
    private fun older() = TouchControlManager.createDefaultLayout().also { layout ->
        layout.defaultVersion = TouchControlManager.DEFAULT_LAYOUT_VERSION - 1
        layout.globalOpacity = 0.35f
        layout.renderScale = 0.8f
        layout.nodes.first { it.id == "btn_esc" }.xPercent = 0.9f
        layout.nodes.first { it.type == ControlType.JOYSTICK_LEFT }.autoRotate = false
    }

    @Test
    fun anOlderLayoutGetsTheCurrentArrangementAndKeepsWhatThePlayerChose() {
        val reset = TouchControlManager.resetToCurrentDefault(older())
        val current = TouchControlManager.createDefaultLayout()

        assertEquals(TouchControlManager.DEFAULT_LAYOUT_VERSION, reset.defaultVersion)
        assertEquals(current.nodes.first { it.id == "btn_esc" }.xPercent, reset.nodes.first { it.id == "btn_esc" }.xPercent, 0f)
        assertEquals(0.35f, reset.globalOpacity, 0f)
        assertEquals(0.8f, reset.renderScale, 0f)
        assertFalse(reset.nodes.first { it.type == ControlType.JOYSTICK_LEFT }.autoRotate)
        assertTrue(reset.nodes.first { it.type == ControlType.JOYSTICK_RIGHT }.autoRotate)
    }

    @Test
    fun aLayoutOfTheLastReleaseIsReadAsOlderAndKeepsAutoRotateOn() {
        // What v2.4.6 saved: no defaultVersion, no holdFacing, actionBarVisible persisted, its own default opacity.
        val v246 = """{"globalOpacity":0.4,"controlsEnabled":true,"actionBarVisible":true,"renderScale":0.75,
            "nodes":[{"id":"joy_move","type":"JOYSTICK_LEFT","xPercent":0.2,"yPercent":0.6,"scale":1.0,"visible":true,
            "buttonCode":-1,"isAxisTrigger":false,"isToggle":false,"label":"","keyCode":-1},
            {"id":"btn_esc","type":"BUTTON","xPercent":0.06,"yPercent":0.1,"scale":1.0,"visible":true,
            "buttonCode":-1,"isAxisTrigger":false,"isToggle":false,"label":"ESC","keyCode":256}]}"""
        val saved = Gson().fromJson(v246, TouchLayoutData::class.java)
        assertTrue(saved.defaultVersion < TouchControlManager.DEFAULT_LAYOUT_VERSION)
        assertFalse("the controls start hidden whatever an older version saved", saved.controlsEnabled)

        val reset = TouchControlManager.resetToCurrentDefault(saved)
        assertEquals(TouchControlManager.DEFAULT_OPACITY, reset.globalOpacity, 0f)
        assertEquals(0.75f, reset.renderScale, 0f)
        assertTrue(reset.nodes.first { it.type == ControlType.JOYSTICK_LEFT }.autoRotate)
        assertEquals(TouchControlManager.createDefaultLayout().nodes.map { it.id }, reset.nodes.map { it.id })
    }

    @Test
    fun aControlSavedWithoutSomeFieldsReadsTheirDefaults() {
        val node = Gson().fromJson("""{"id":"btn_esc","type":"BUTTON","xPercent":0.06,"yPercent":0.1}""", ControlNode::class.java)
        assertEquals("btn_esc", node.label.ifEmpty { node.id })
        assertEquals(1f, node.scale, 0f)
        assertTrue(node.visible)
        assertEquals(-1, node.keyCode)
    }

    @Test
    fun aSaveFromBeforeTheStickOptionsGetsThemWithoutMovingAnything() {
        val nodes = TouchControlManager.createDefaultLayout().nodes.filter { it.id != "btn_map" }.toMutableList()
        nodes.filter { it.type != ControlType.BUTTON }.forEach {
            it.fixedBase = null
            it.scale = 1.10f
            it.xPercent = 0.3f
        }

        TouchControlManager.addMissing(nodes)

        val left = nodes.first { it.id == "joy_move" }
        val right = nodes.first { it.id == "joy_face" }
        assertFalse(left.isFixed)
        assertTrue(right.isFixed)
        assertEquals(1.10f, left.scale, 0f)
        assertEquals(1.30f, right.scale, 0f)
        assertEquals(0.3f, right.xPercent, 0f)
        assertEquals(TouchControlManager.KEY_B, nodes.single { it.id == "btn_map" }.keyCode)
    }

    @Test
    fun aRightStickSizeThePlayerChoseStays() {
        val nodes = TouchControlManager.createDefaultLayout().nodes
        nodes.first { it.id == "joy_face" }.apply {
            fixedBase = null
            scale = 1.6f
        }

        TouchControlManager.addMissing(nodes)

        assertEquals(1.6f, nodes.first { it.id == "joy_face" }.scale, 0f)
    }

    @Test
    fun aSavedStrafeButtonIsDroppedAndNothingElseMoves() {
        val nodes = TouchControlManager.createDefaultLayout().nodes
        nodes.first { it.id == "btn_esc" }.xPercent = 0.9f
        val kept = nodes.map { it.copy() }
        nodes.add(ControlNode("btn_strafe", ControlType.BUTTON, 0.36f, 0.72f, buttonCode = 10, isToggle = true, label = "Strafe"))

        TouchControlManager.addMissing(nodes)

        assertEquals(kept, nodes)
    }

    @Test
    fun hapticsIsPerControlOnByDefaultAndSurvivesANewArrangement() {
        val old = older()
        assertTrue(Gson().fromJson("{\"id\":\"btn_esc\",\"type\":\"BUTTON\"}", ControlNode::class.java).haptics)
        old.nodes.first { it.id == "btn_ab1" }.haptics = false

        val reset = TouchControlManager.resetToCurrentDefault(old)

        assertEquals(listOf("btn_ab1"), reset.nodes.filter { !it.haptics }.map { it.id })
    }
}
