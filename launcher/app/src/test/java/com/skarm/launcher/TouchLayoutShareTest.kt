package com.skarm.launcher

import com.skarm.launcher.touch.LayoutFormatException
import com.skarm.launcher.touch.LayoutFormatException.Reason
import com.skarm.launcher.touch.TouchControlManager
import com.skarm.launcher.touch.TouchLayoutData
import com.skarm.launcher.touch.TouchLayoutShare
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The export/import format. The two fixtures are the same files the iOS tests parse
 * (SKLayoutShareTests.m): one written by each app, so an export from either must import on the
 * other. Keep src/test/resources identical to SKapsule-iOS/Natives/Tests/fixtures.
 */
class TouchLayoutShareTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }

    private fun valid(): JSONObject = JSONObject(
        """{"format":"skapsule-controls","version":1,"name":"Test","globalOpacity":0.5,"actionBarVisible":true,
            "nodes":[{"id":"btn_esc","xPercent":0.1,"yPercent":0.2,"scale":1.5,"visible":true}]}""",
    )

    private fun reason(text: String): Reason? = try {
        TouchLayoutShare.parse(text)
        null
    } catch (e: LayoutFormatException) {
        e.reason
    }

    @Test
    fun bothAppsExportsParse() {
        for (file in listOf("controls-android-export.json", "controls-ios-export.json")) {
            val l = TouchLayoutShare.parse(fixture(file))
            assertEquals("$file: all 15 known nodes", 15, l.nodes.size)
            assertNull("an id this build lacks is ignored", l.nodes["btn_future"])
            assertEquals(0.12f, l.nodes.getValue("btn_esc").xPercent, 1e-6f)
            assertEquals(1.5f, l.nodes.getValue("btn_esc").scale, 1e-6f)
            assertNull("the retired Strafe button is ignored", l.nodes["btn_strafe"])
            assertFalse(l.nodes.getValue("btn_item4").visible)
            assertEquals(0.55f, l.globalOpacity, 1e-6f)
            assertTrue(l.actionBarVisible)
        }
    }

    @Test
    fun exportThenImportIsLossless() {
        val l = TouchLayoutShare.parse(fixture("controls-ios-export.json"))
        val again = TouchLayoutShare.parse(TouchLayoutShare.toJson(l))
        assertEquals(l.name, again.name)
        assertEquals(l.nodes.keys, again.nodes.keys)
        assertEquals(l.nodes.getValue("btn_item2").xPercent, again.nodes.getValue("btn_item2").xPercent, 1e-6f)
        // iOS reads this back with its integer check, so version must be a bare 1, not 1.0.
        assertEquals(1, JSONObject(TouchLayoutShare.toJson(l)).get("version"))
    }

    @Test
    fun theWholeFileIsRefusedNeverPartly() {
        assertEquals(Reason.INVALID, reason(valid().put("format", "other").toString()))
        assertEquals(Reason.NEWER, reason(valid().put("version", 2).toString()))
        assertEquals(Reason.INVALID, reason(valid().put("version", 1.5).toString()))
        assertEquals(Reason.INVALID, reason(valid().put("version", 0).toString()))
        assertEquals(Reason.INVALID, reason(valid().put("nodes", JSONArray()).toString()))
        assertEquals(Reason.INVALID, reason(valid().apply { remove("actionBarVisible") }.toString()))
        assertEquals(Reason.INVALID, reason("not json"))
        assertEquals(Reason.INVALID, reason(""))
        assertEquals(Reason.TOO_LARGE, reason(" ".repeat(TouchLayoutShare.MAX_BYTES + 1)))

        fun withNodes(vararg nodes: String) = valid().put("nodes", JSONArray("[" + nodes.joinToString(",") + "]")).toString()
        val esc = """{"id":"btn_esc","xPercent":0.1,"yPercent":0.2,"scale":1,"visible":true}"""
        assertEquals(
            "only unknown ids",
            Reason.INVALID,
            reason(withNodes("""{"id":"btn_future","xPercent":0.1,"yPercent":0.1,"scale":1,"visible":true}""")),
        )
        assertEquals("a repeated known id", Reason.INVALID, reason(withNodes(esc, esc)))
        assertEquals(
            "a number given as a string",
            Reason.INVALID,
            reason(withNodes("""{"id":"btn_esc","xPercent":"0.1","yPercent":0.2,"scale":1,"visible":true}""")),
        )
        assertEquals(
            "a number given as a boolean",
            Reason.INVALID,
            reason(withNodes("""{"id":"btn_esc","xPercent":true,"yPercent":0.2,"scale":1,"visible":true}""")),
        )
        assertEquals(
            "malformed even though its id is unknown",
            Reason.INVALID,
            reason(withNodes("""{"id":"btn_future","xPercent":"bad","yPercent":0.2,"scale":1,"visible":true}""", esc)),
        )
        assertEquals(
            "more than 64 nodes",
            Reason.INVALID,
            reason(withNodes(*Array(TouchLayoutShare.MAX_NODES + 1) { esc })),
        )
    }

    @Test
    fun valuesAreClampedToWhatTheEditorAllows() {
        val text = valid().put("globalOpacity", 0.0).put(
            "nodes",
            JSONArray("""[{"id":"btn_esc","xPercent":-3,"yPercent":9,"scale":100,"visible":false}]"""),
        ).toString()
        val l = TouchLayoutShare.parse(text)
        val n = l.nodes.getValue("btn_esc")
        assertEquals(0f, n.xPercent, 0f)
        assertEquals(1f, n.yPercent, 0f)
        assertEquals(TouchControlManager.MAX_NODE_SCALE, n.scale, 0f)
        assertEquals(TouchControlManager.MIN_OPACITY, l.globalOpacity, 0f)
    }

    @Test
    fun namesAreTidy() {
        assertEquals("ab", TouchLayoutShare.cleanName("  a\nb\t "))
        assertEquals("Imported", TouchLayoutShare.cleanName("   "))
        assertEquals("Imported", TouchLayoutShare.cleanName(null))
        assertEquals(TouchLayoutShare.MAX_NAME, TouchLayoutShare.cleanName("x".repeat(80)).length)
    }

    @Test
    fun autoRotateIsOptionalAndTravelsWithTheFile() {
        // A file from before the option existed leaves it on.
        val old = TouchLayoutShare.parse(valid().toString())
        assertTrue(old.nodes.getValue("btn_esc").autoRotate)

        // Off is exported, imported, and ends up on the left stick.
        val layout = TouchControlManager.createDefaultLayout()
        layout.nodes.first { it.id == "joy_move" }.autoRotate = false
        val text = TouchLayoutShare.toJson(TouchLayoutShare.capture(layout, "x"))
        val shared = TouchLayoutShare.parse(text)
        assertFalse(shared.nodes.getValue("joy_move").autoRotate)
        val applied = TouchLayoutShare.applyTo(shared, TouchControlManager.createDefaultLayout())
        assertFalse(applied.nodes.first { it.id == "joy_move" }.autoRotate)
        assertTrue(applied.nodes.first { it.id == "btn_esc" }.autoRotate)
    }

    @Test
    fun aFileCanMoveControlsButNeverChangeWhatTheySend() {
        val base = TouchControlManager.createDefaultLayout().also {
            it.controlsEnabled = false
            it.renderScale = 0.9f
        }
        val applied = TouchLayoutShare.applyTo(TouchLayoutShare.parse(fixture("controls-android-export.json")), base)

        // Moved, as the file says...
        val esc = applied.nodes.first { it.id == "btn_esc" }
        assertEquals(0.12f, esc.xPercent, 1e-6f)
        assertEquals(1.5f, esc.scale, 1e-6f)
        assertFalse(applied.nodes.first { it.id == "btn_item4" }.visible)
        // ...but what each control sends is the app's own, and no control was added.
        val canonical = TouchControlManager.createDefaultLayout().nodes.associateBy { it.id }
        assertEquals(canonical.keys, applied.nodes.map { it.id }.toSet())
        for (node in applied.nodes) {
            val c = canonical.getValue(node.id)
            assertEquals(c.keyCode, node.keyCode)
            assertEquals(c.buttonCode, node.buttonCode)
            assertEquals(c.isToggle, node.isToggle)
            assertEquals(c.isAxisTrigger, node.isAxisTrigger)
            assertEquals(c.label, node.label)
            assertEquals(c.type, node.type)
        }
        // Device and user settings stay as they were.
        assertFalse(applied.controlsEnabled)
        assertEquals(0.9f, applied.renderScale, 0f)
    }

    @Test
    fun aNodeTheFileOmitsKeepsItsDefaultPosition() {
        val applied = TouchLayoutShare.applyTo(
            TouchLayoutShare.parse(valid().toString()), // only btn_esc
            TouchControlManager.createDefaultLayout(),
        )
        val canonical = TouchControlManager.createDefaultLayout().nodes.first { it.id == "joy_move" }
        val joy = applied.nodes.first { it.id == "joy_move" }
        assertEquals(canonical.xPercent, joy.xPercent, 0f)
        assertNotNull(applied.nodes.first { it.id == "btn_esc" })
    }

    @Test
    fun aFileFromBeforeFloatingWasRemovedStillImports() {
        // The old `floating` key (false by default for both sticks) is ignored, so it cannot fix the left stick in place.
        val text = valid().put(
            "nodes",
            JSONArray(
                """[{"id":"joy_move","xPercent":0.1,"yPercent":0.2,"scale":1,"visible":true,"floating":false},
                    {"id":"joy_face","xPercent":0.9,"yPercent":0.2,"scale":1,"visible":true,"floating":"yes"}]""",
            ),
        ).toString()
        val applied = TouchLayoutShare.applyTo(TouchLayoutShare.parse(text), TouchControlManager.createDefaultLayout())
        assertEquals(0.1f, applied.nodes.first { it.id == "joy_move" }.xPercent, 1e-6f)
        assertFalse(applied.nodes.first { it.id == "joy_move" }.isFixed)
        assertFalse("floating is no longer written", TouchLayoutShare.toJson(TouchLayoutShare.capture(applied, "x")).contains("floating"))
    }

    @Test
    fun theStickOptionsTravelWithTheFileAndDefaultByStickWhenAbsent() {
        val old = TouchLayoutShare.applyTo(TouchLayoutShare.parse(valid().toString()), TouchControlManager.createDefaultLayout())
        assertFalse(old.nodes.first { it.id == "joy_move" }.isFixed)
        assertTrue(old.nodes.first { it.id == "joy_face" }.isFixed)
        assertFalse(old.nodes.first { it.id == "joy_face" }.aimOnly)

        val layout = TouchControlManager.createDefaultLayout()
        layout.nodes.first { it.id == "joy_move" }.fixedBase = true
        layout.nodes.first { it.id == "joy_face" }.apply {
            fixedBase = false
            aimOnly = true
        }
        val json = TouchLayoutShare.toJson(TouchLayoutShare.capture(layout, "x"))
        val applied = TouchLayoutShare.applyTo(TouchLayoutShare.parse(json), TouchControlManager.createDefaultLayout())
        assertTrue(applied.nodes.first { it.id == "joy_move" }.isFixed)
        assertFalse(applied.nodes.first { it.id == "joy_face" }.isFixed)
        assertTrue(applied.nodes.first { it.id == "joy_face" }.aimOnly)
    }

    @Test
    fun showButtonsIsPerSessionAndAFileCannotTurnItOn() {
        val on = valid().put("actionBarVisible", true).toString()
        val base = TouchControlManager.createDefaultLayout()
        assertFalse("Show Combat Buttons starts off", base.actionBarVisible)
        assertFalse(TouchLayoutShare.applyTo(TouchLayoutShare.parse(on), base).actionBarVisible)
        base.actionBarVisible = true
        assertTrue("an import keeps the session's own choice", TouchLayoutShare.applyTo(TouchLayoutShare.parse(on), base).actionBarVisible)
    }

    @Test
    fun theDefaultsAreHalfOpacityAndTheCurrentLayoutVersion() {
        val layout = TouchControlManager.createDefaultLayout()
        val half = TouchControlManager.MIN_OPACITY + 0.5f * (1f - TouchControlManager.MIN_OPACITY)
        assertEquals(half, layout.globalOpacity, 1e-6f)
        assertEquals(TouchControlManager.DEFAULT_LAYOUT_VERSION, layout.defaultVersion)
        // A layout that came from a file counts as current, so an import does not light the reset mark.
        val applied = TouchLayoutShare.applyTo(TouchLayoutShare.parse(valid().toString()), layout)
        assertEquals(TouchControlManager.DEFAULT_LAYOUT_VERSION, applied.defaultVersion)
        assertTrue("a layout saved before the version existed is older", TouchLayoutData().defaultVersion < TouchControlManager.DEFAULT_LAYOUT_VERSION)
    }

    @Test
    fun aNewerFileIsRefusedWithTheNewerReason() {
        try {
            TouchLayoutShare.parse(valid().put("version", 99).toString())
            fail("expected a refusal")
        } catch (e: LayoutFormatException) {
            assertEquals(Reason.NEWER, e.reason)
        }
    }
}
