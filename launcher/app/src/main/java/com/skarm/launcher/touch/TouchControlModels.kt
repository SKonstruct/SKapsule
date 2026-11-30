package com.skarm.launcher.touch

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import com.google.gson.Gson
import kotlin.math.abs
import com.skarm.launcher.GfxSettings

/**
 * The saved centre, as a fraction of [total], for a control dragged so that [touch] plus the
 * [grabOffset] taken at touch-down is its new top-left edge. Kept inside the screen, like the
 * editor shows it.
 */
internal fun dragPercent(touch: Float, grabOffset: Float, size: Float, total: Float): Float =
    ((touch + grabOffset).coerceIn(0f, maxOf(0f, total - size)) + size / 2f) / total

enum class ControlType {
    BUTTON,
    JOYSTICK_LEFT,
    JOYSTICK_RIGHT,
}

@Keep
data class ControlNode(
    val id: String,
    val type: ControlType,
    /** 0.0 to 1.0 (relative to screen width) */
    var xPercent: Float,
    /** 0.0 to 1.0 (relative to screen height) */
    var yPercent: Float,
    var scale: Float = 1.0f,
    var visible: Boolean = true,
    /** GameActivity.GP_BTN_* or axis for triggers */
    val buttonCode: Int = -1,
    /** True if buttonCode represents an axis (like LTrig) */
    val isAxisTrigger: Boolean = false,
    /** True for the Strafe button */
    val isToggle: Boolean = false,
    val label: String = "",
    /** GLFW keycode this button taps (e.g. 256 = ESC); -1 = not a key button */
    val keyCode: Int = -1,
    /**
     * Left stick only: "Auto rotate player" is off. Stored inverted so a layout saved before the option existed
     * (Gson leaves a missing field false) keeps auto-rotate on.
     */
    var holdFacing: Boolean = false,
) {
    /** The "Auto rotate player" switch: the player turns towards where the left stick moves them. */
    var autoRotate: Boolean
        get() = !holdFacing
        set(value) {
            holdFacing = !value
        }

    /** Part of the bottom action row (attacks + items), which has its own show/hide
     *  switch. Derived from the id rather than persisted, so layouts saved by older
     *  builds pick it up too. */
    val isActionBar: Boolean get() = id.startsWith("btn_ab") || id.startsWith("btn_item")
}

@Keep
data class TouchLayoutData(
    var globalOpacity: Float = TouchControlManager.DEFAULT_OPACITY,
    var controlsEnabled: Boolean = true,
    /**
     * Whether the combat buttons show: true in a level (or when the game cannot say where the player is). Not saved:
     * it follows the game ([TouchControlManager.combatButtonsShown]), and out of a level only ESC and the sticks show.
     */
    @Transient var actionBarVisible: Boolean = false,
    /**
     * [TouchControlManager.DEFAULT_LAYOUT_VERSION] of the default this layout was last reset to or made from.
     * 0 (a layout saved before it existed) is older than any default, which is what lights the
     * "new default" mark on Reset Layout.
     */
    var defaultVersion: Int = 0,
    /** Render-scale multiplier for the game framebuffer, 0.5..1.0. Lower = the
     *  game renders fewer pixels and the display upscales, so the HUD/UI grows.
     *  Defaults to the minimum so the HUD starts at its largest / most touchable. */
    var renderScale: Float = TouchControlManager.MIN_RENDER_SCALE,
    val nodes: MutableList<ControlNode> = mutableListOf(),
)

object TouchControlManager {
    /** [NativeBridge.COMBAT_OUT] is the only state that hides the combat buttons: unknown must not leave a player without them. */
    fun combatButtonsShown(state: Int): Boolean = state != 0
    private const val TAG = "TouchControlManager"
    private const val PREFS_NAME = "touch_controls_prefs"
    private const val KEY_LAYOUT_DATA = "layout_data"

    private val gson = Gson()

    // Axis codes for triggers, mapped to GameActivity constants
    const val AXIS_LTRIGGER = 4
    const val AXIS_RTRIGGER = 5

    // GLFW keycodes emitted by key buttons (see ControlNode.keyCode).
    const val KEY_ESCAPE = 256

    // Render-scale (resolution slider) bounds. Default is the minimum, for the
    // largest / most touchable HUD.
    // 0.6, not 0.5: at half scale a 1080p-tall device renders a 540 px surface and
    // SK's own UI stops laying out -- character select never appears. 578 px worked,
    // 540 did not, so the floor sits above that with room to spare.
    /** Fully transparent controls are unusable, and Gson zero-fills a missing field. */
    /** The one button that is never hidden outside a level, nor by Show Controls. */
    const val NODE_ESC = "btn_esc"

    /** ESC's default centre; the chrome row (gear, keyboard, eye) sits on the same line to its right. */
    const val ESC_X = 0.197f
    const val ESC_Y = 0.05f

    /** Both sticks share one size and height, so the pads mirror each other and reach the buttons above them. */
    private const val STICK_Y = 0.60f
    private const val STICK_SCALE = 1.10f

    /** The column of attacks 1-3 and Strafe, clear of the left stick's pad. */
    private const val ATTACKS_X = 0.36f

    /** What the last release (v2.4.6) started with: a saved opacity equal to it was never changed. */
    private const val RELEASED_DEFAULT_OPACITY = 0.4f

    const val MIN_OPACITY = 0.2f
    /** Half way along the opacity slider (MIN_OPACITY to 1). */
    const val DEFAULT_OPACITY = 0.6f

    /**
     * Bumped whenever the default layout changes in a way worth trying. A saved layout made from an
     * older default gets a mark on Reset Layout, so the new controls are one tap away.
     */
    const val DEFAULT_LAYOUT_VERSION = 3

    const val MIN_RENDER_SCALE = 0.6f

    /** The Resolution slider's floor with "Unlock lower resolutions" on. */
    const val UNLOCKED_MIN_RENDER_SCALE = 0.3f

    fun minRenderScale(unlocked: Boolean): Float = if (unlocked) UNLOCKED_MIN_RENDER_SCALE else MIN_RENDER_SCALE
    const val MAX_RENDER_SCALE = 1.0f

    /** Per-control size multiplier bounds; the editor's slider and imported layouts share them. */
    const val MIN_NODE_SCALE = 0.5f
    const val MAX_NODE_SCALE = 2.5f

    // Button codes from GameActivity
    const val GP_BTN_A = 0
    const val GP_BTN_B = 1
    const val GP_BTN_X = 2
    const val GP_BTN_Y = 3
    const val GP_BTN_LEFT_BUMPER = 4
    const val GP_BTN_RIGHT_BUMPER = 5
    const val GP_BTN_BACK = 6
    const val GP_BTN_START = 7
    const val GP_BTN_GUIDE = 8
    const val GP_BTN_LEFT_THUMB = 9
    const val GP_BTN_RIGHT_THUMB = 10
    const val GP_BTN_DPAD_UP = 11
    const val GP_BTN_DPAD_RIGHT = 12
    const val GP_BTN_DPAD_DOWN = 13
    const val GP_BTN_DPAD_LEFT = 14

    /** Action-row labels, keyed by node id. Applied on load so layouts saved by older
     *  builds show 1-7 instead of the old A1/I1 naming. */
    private val ACTION_BAR_LABELS = mapOf(
        "btn_ab1" to "1", "btn_ab2" to "2", "btn_ab3" to "3",
        "btn_item1" to "4", "btn_item2" to "5", "btn_item3" to "6", "btn_item4" to "7",
    )

    fun loadLayout(context: Context): TouchLayoutData {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val jsonStr = prefs.getString(KEY_LAYOUT_DATA, null)

        if (jsonStr.isNullOrEmpty()) {
            return createDefaultLayout()
        }

        return try {
            val data = gson.fromJson(jsonStr, TouchLayoutData::class.java) ?: createDefaultLayout()
            // A save with no controls leaves the editor and the game with nothing to show or
            // drag. Same guard as the iOS port.
            if (data.nodes.isNullOrEmpty()) return createDefaultLayout()
            // Gson zero-fills fields missing from layouts saved before renderScale
            // existed, which would give a 0 scale (a 1x1 framebuffer). Clamp to the
            // valid range so old saves stay renderable.
            data.renderScale = data.renderScale.coerceIn(minRenderScale(GfxSettings.unlockLowResolutions(context)), MAX_RENDER_SCALE)
            // Was unclamped: a layout saved before the floor existed (or zero-filled by
            // Gson) left every control invisible with no way back except Reset.
            data.globalOpacity = data.globalOpacity.coerceIn(MIN_OPACITY, 1f)
            data.nodes.replaceAll { node ->
                // Gson zero-fills a `scale` missing from layouts saved before it existed,
                // which lays the control out at zero size. Same guard as renderScale.
                if (node.scale <= 0f) node.scale = 1.0f
                node.scale = node.scale.coerceIn(MIN_NODE_SCALE, MAX_NODE_SCALE)
                ACTION_BAR_LABELS[node.id]?.let { node.copy(label = it) } ?: node
            }
            if (data.nodes.none { it.id == "btn_attack" }) data.nodes.add(defaultAttackNode())
            if (data.defaultVersion < DEFAULT_LAYOUT_VERSION) {
                // Made from an older default: start over from the current one, once.
                return resetToCurrentDefault(data).also { saveLayout(context, it) }
            }
            data
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse touch layout data", e)
            createDefaultLayout()
        }
    }

    /**
     * The current default arrangement for a layout made from an older default. What the player chose about how the
     * controls behave is kept: opacity, Show Controls, the resolution and Auto rotate player. Layouts of the last
     * release (v2.4.6) have no `defaultVersion` and no `holdFacing` (both read as 0 / off, so Auto rotate stays on),
     * and their opacity of 0.4 was that release's default, not a choice, so it takes the current default.
     */
    internal fun resetToCurrentDefault(old: TouchLayoutData): TouchLayoutData {
        val fresh = createDefaultLayout()
        if (abs(old.globalOpacity - RELEASED_DEFAULT_OPACITY) > 0.005f) fresh.globalOpacity = old.globalOpacity
        fresh.controlsEnabled = old.controlsEnabled
        fresh.renderScale = old.renderScale
        val autoRotate = old.nodes.firstOrNull { it.type == ControlType.JOYSTICK_LEFT }?.autoRotate ?: true
        fresh.nodes.filter { it.type == ControlType.JOYSTICK_LEFT }.forEach { it.autoRotate = autoRotate }
        return fresh
    }

    fun saveLayout(context: Context, layout: TouchLayoutData) {
        val jsonStr = gson.toJson(layout)

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAYOUT_DATA, jsonStr)
            .apply()
    }

    /**
     * Attack (RTrig) - hold button straight above Defend: the same primary attack as tapping the
     * right stick, for a thumb that would rather not use the stick. Added to layouts saved before it existed.
     */
    private fun defaultAttackNode() = ControlNode(
        "btn_attack", ControlType.BUTTON, 0.664f, 0.431f,
        buttonCode = AXIS_RTRIGGER, isAxisTrigger = true, label = "Attack",
    )

    fun createDefaultLayout(): TouchLayoutData {
        // Positions are the author's hand-tuned layout, snapped to a grid (the iOS port holds the same numbers,
        // SKTouchControls.m): the sticks mirror each other and are the same size, the right cluster is a column of
        // four (Prev Weap, Attack, Defend, Next Weap) with Bash and Dodge in a row beside Prev Weap, the attacks 1-3
        // and Strafe are a column right of the left stick, and the items 4-7 are the bottom row.
        val layout = TouchLayoutData(defaultVersion = DEFAULT_LAYOUT_VERSION)

        // Both sticks float: each appears under the thumb inside a square pad in its half of the screen.
        // Left Joystick (Move)
        layout.nodes.add(ControlNode("joy_move", ControlType.JOYSTICK_LEFT, 0.20f, STICK_Y, scale = STICK_SCALE))

        // Right Joystick (Face) - hold to charge / aim, tap to Primary Attack;
        // handled in the Joystick implementation.
        layout.nodes.add(ControlNode("joy_face", ControlType.JOYSTICK_RIGHT, 0.80f, STICK_Y, scale = STICK_SCALE))

        // Escape - taps the ESC key (opens/closes SK menus). Top-left, level with the chrome row beside it.
        layout.nodes.add(ControlNode("btn_esc", ControlType.BUTTON, ESC_X, ESC_Y, keyCode = KEY_ESCAPE, label = "ESC"))

        // Strafe (R3) - toggle button at the foot of the attacks' column.
        layout.nodes.add(ControlNode("btn_strafe", ControlType.BUTTON, ATTACKS_X, 0.72f, buttonCode = GP_BTN_RIGHT_THUMB, isToggle = true, label = "Strafe"))

        // Right cluster, outer column (x 0.664): Prev Weap (L1), Attack (RTrig), Defend (LTrig), Next Weap (R1).
        layout.nodes.add(ControlNode("btn_defend", ControlType.BUTTON, 0.664f, 0.648f, buttonCode = AXIS_LTRIGGER, isAxisTrigger = true, label = "Defend"))

        layout.nodes.add(defaultAttackNode())

        // Top row: Bash (Y) right beside Prev Weap, then Dodge (L3) a gap further on.
        layout.nodes.add(ControlNode("btn_shieldbash", ControlType.BUTTON, 0.664f + 0.0575f, 0.312f, buttonCode = GP_BTN_Y, label = "Bash"))
        layout.nodes.add(ControlNode("btn_dodge", ControlType.BUTTON, 0.664f + 0.0575f * 2.5f, 0.312f, buttonCode = GP_BTN_LEFT_THUMB, label = "Dodge"))
        layout.nodes.add(ControlNode("btn_prevweap", ControlType.BUTTON, 0.664f, 0.312f, buttonCode = GP_BTN_LEFT_BUMPER, label = "↑"))
        layout.nodes.add(ControlNode("btn_nextweap", ControlType.BUTTON, 0.664f, 0.768f, buttonCode = GP_BTN_RIGHT_BUMPER, label = "↓"))

        // Attacks 1-3: a column right of the left stick, centred on the screen's height.
        layout.nodes.add(ControlNode("btn_ab1", ControlType.BUTTON, ATTACKS_X, 0.39f, buttonCode = GP_BTN_A, label = "1"))
        layout.nodes.add(ControlNode("btn_ab2", ControlType.BUTTON, ATTACKS_X, 0.50f, buttonCode = GP_BTN_B, label = "2"))
        layout.nodes.add(ControlNode("btn_ab3", ControlType.BUTTON, ATTACKS_X, 0.61f, buttonCode = GP_BTN_X, label = "3"))

        // Items 4-7: the bottom row, one even pitch.
        val pitch = 0.0575f
        val bottomY = 0.9f
        val itemsX = 0.6692f - pitch * 3f

        layout.nodes.add(ControlNode("btn_item1", ControlType.BUTTON, itemsX, bottomY, buttonCode = GP_BTN_DPAD_UP, label = "4"))
        layout.nodes.add(ControlNode("btn_item2", ControlType.BUTTON, itemsX + pitch, bottomY, buttonCode = GP_BTN_DPAD_RIGHT, label = "5"))
        layout.nodes.add(ControlNode("btn_item3", ControlType.BUTTON, itemsX + pitch * 2, bottomY, buttonCode = GP_BTN_DPAD_DOWN, label = "6"))
        layout.nodes.add(ControlNode("btn_item4", ControlType.BUTTON, itemsX + pitch * 3, bottomY, buttonCode = GP_BTN_DPAD_LEFT, label = "7"))

        return layout
    }
}
