package com.skarm.launcher.touch

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import com.google.gson.Gson
import kotlin.math.abs
import com.skarm.launcher.GfxSettings

/** The saved centre (fraction of [total]) for a control dragged so [touch] plus the touch-down [grabOffset] is its new top-left; kept on screen. */
internal fun dragPercent(touch: Float, grabOffset: Float, size: Float, total: Float): Float =
    ((touch + grabOffset).coerceIn(0f, maxOf(0f, total - size)) + size / 2f) / total

enum class ControlType {
    BUTTON,
    JOYSTICK_LEFT,
    JOYSTICK_RIGHT,
}

/** Every field has a default so Gson runs the constructor; without one it leaves a missing [label] null despite its type. */
@Keep
data class ControlNode(
    val id: String = "",
    val type: ControlType = ControlType.BUTTON,
    var xPercent: Float = 0.5f,
    var yPercent: Float = 0.5f,
    var scale: Float = 1.0f,
    var visible: Boolean = true,
    val buttonCode: Int = -1,
    val isAxisTrigger: Boolean = false,
    val isToggle: Boolean = false,
    val label: String = "",
    /** GLFW keycode (256 = ESC); -1 = not a key button. */
    val keyCode: Int = -1,
    /** Left stick only; stored inverted so layouts saved before the option (Gson leaves a missing field false) keep auto-rotate on. */
    var holdFacing: Boolean = false,
    /** Sticks only; null (saved before the option) means the stick's default: the right one is fixed, the left floats. */
    var fixedBase: Boolean? = null,
    /** Right stick only: it turns the player and never attacks. */
    var aimOnly: Boolean = false,
    /** Stored inverted, as [holdFacing], so layouts saved before the option vibrate. */
    var hapticsOff: Boolean = false,
) {
    val isFixed: Boolean get() = fixedBase ?: (type == ControlType.JOYSTICK_RIGHT)

    var autoRotate: Boolean
        get() = !holdFacing
        set(value) {
            holdFacing = !value
        }

    var haptics: Boolean
        get() = !hapticsOff
        set(value) {
            hapticsOff = !value
        }

    /** Bottom action row (attacks + items), with its own show/hide switch. Derived from the id so older layouts get it too. */
    val isActionBar: Boolean get() = id.startsWith("btn_ab") || id.startsWith("btn_item")
}

@Keep
data class TouchLayoutData(
    var globalOpacity: Float = TouchControlManager.DEFAULT_OPACITY,
    /** Off at every start and not saved: the player shows the controls once in the game, if they want them. */
    @Transient var controlsEnabled: Boolean = false,
    /** True in a level or when the game cannot say. Not saved: it follows the game ([TouchControlManager.combatButtonsShown]). */
    @Transient var actionBarVisible: Boolean = false,
    /** Version of the default this layout was made from; 0 (saved before it existed) is older than any, which lights Reset Layout's "new default" mark. */
    var defaultVersion: Int = 0,
    /** Framebuffer render scale, 0.5..1.0; defaults to the minimum so the HUD starts largest and most touchable. */
    var renderScale: Float = TouchControlManager.MIN_RENDER_SCALE,
    val nodes: MutableList<ControlNode> = mutableListOf(),
)

object TouchControlManager {
    /** Show Controls for this run of the game, kept here because Android can recreate the activity, and its overlay, mid-game. */
    var controlsShown = false

    /** [NativeBridge.COMBAT_OUT] is the only state that hides the combat buttons: unknown must not leave a player without them. */
    fun combatButtonsShown(state: Int): Boolean = state != 0
    private const val TAG = "TouchControlManager"
    private const val PREFS_NAME = "touch_controls_prefs"
    private const val KEY_LAYOUT_DATA = "layout_data"

    private val gson = Gson()

    const val AXIS_LTRIGGER = 4
    const val AXIS_RTRIGGER = 5

    const val KEY_ESCAPE = 256
    const val KEY_E = 69
    /** The game's default for its map (`Command.TOGGLE_MAP`). */
    const val KEY_B = 66

    // Render-scale bounds; the default is the minimum, for the largest HUD.
    // 0.6, not 0.5: at half scale a 1080p-tall device gets a 540 px surface and SK's UI stops laying out (character select
    // never appears). 578 px worked, 540 did not.
    /** Fully transparent controls are unusable, and Gson zero-fills a missing field. */
    /** The one button that is never hidden outside a level, nor by Show Controls. */
    const val NODE_ESC = "btn_esc"

    /** ESC's default centre; the chrome row (gear, keyboard, eye) sits on the same line to its right. */
    const val ESC_X = 0.197f
    const val ESC_Y = 0.05f

    private const val STICK_Y = 0.60f
    private const val STICK_SCALE = 1.10f
    private const val RIGHT_STICK_SCALE = 1.30f

    /** Top right, below the standalone editor's Done button. */
    private const val MAP_X = 0.95f
    private const val MAP_Y = 0.20f

    private const val ATTACKS_X = 0.36f

    /** What the last release (v2.4.6) started with: a saved opacity equal to it was never changed. */
    private const val RELEASED_DEFAULT_OPACITY = 0.4f

    const val MIN_OPACITY = 0.2f
    const val DEFAULT_OPACITY = 0.6f

    /** Bumped when the default layout changes in a way worth trying: older layouts get a mark on Reset Layout. */
    const val DEFAULT_LAYOUT_VERSION = 3

    const val MIN_RENDER_SCALE = 0.6f

    const val UNLOCKED_MIN_RENDER_SCALE = 0.3f

    fun minRenderScale(unlocked: Boolean): Float = if (unlocked) UNLOCKED_MIN_RENDER_SCALE else MIN_RENDER_SCALE
    const val MAX_RENDER_SCALE = 1.0f

    const val MIN_NODE_SCALE = 0.5f
    const val MAX_NODE_SCALE = 2.5f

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

    /** Keyed by node id; applied on load so older layouts show 1-7 instead of A1/I1. */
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
            // A save with no controls leaves nothing to show or drag (same guard as iOS).
            if (data.nodes.isNullOrEmpty()) return createDefaultLayout()
            // Gson zero-fills renderScale on older layouts (a 1x1 framebuffer): clamp so old saves stay renderable.
            data.renderScale = data.renderScale.coerceIn(minRenderScale(GfxSettings.unlockLowResolutions(context)), MAX_RENDER_SCALE)
            // A layout saved before the floor existed (or zero-filled) left every control invisible with no way back but Reset.
            data.globalOpacity = data.globalOpacity.coerceIn(MIN_OPACITY, 1f)
            data.nodes.replaceAll { node ->
                // Gson zero-fills a missing `scale` (zero-size control): same guard as renderScale.
                if (node.scale <= 0f) node.scale = 1.0f
                node.scale = node.scale.coerceIn(MIN_NODE_SCALE, MAX_NODE_SCALE)
                ACTION_BAR_LABELS[node.id]?.let { node.copy(label = it) } ?: node
            }
            addMissing(data.nodes)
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

    /** Fills what an earlier version's save lacks and drops the retired Strafe button, moving nothing the player placed. */
    internal fun addMissing(nodes: MutableList<ControlNode>) {
        nodes.removeAll { it.id == "btn_strafe" }
        nodes.filter { it.type != ControlType.BUTTON && it.fixedBase == null }.forEach {
            it.fixedBase = it.isFixed
            // The right stick's default grew; a size the player chose stays.
            if (it.type == ControlType.JOYSTICK_RIGHT && abs(it.scale - STICK_SCALE) < 0.005f) it.scale = RIGHT_STICK_SCALE
        }
        if (nodes.none { it.id == "btn_attack" }) nodes.add(defaultAttackNode())
        if (nodes.none { it.id == "btn_interact" }) nodes.add(defaultInteractNode())
        if (nodes.none { it.id == "btn_map" }) nodes.add(defaultMapNode())
    }

    /**
     * Kept from the old layout: opacity, resolution, Auto rotate player, the right stick's attack switch and haptics. v2.4.6 layouts have no
     * `defaultVersion`/`holdFacing` (read as 0/off, so Auto rotate stays on) and their opacity of 0.4 was that release's
     * default, not a choice, so it takes the current default.
     */
    internal fun resetToCurrentDefault(old: TouchLayoutData): TouchLayoutData {
        val fresh = createDefaultLayout()
        if (abs(old.globalOpacity - RELEASED_DEFAULT_OPACITY) > 0.005f) fresh.globalOpacity = old.globalOpacity
        fresh.renderScale = old.renderScale
        val autoRotate = old.nodes.firstOrNull { it.type == ControlType.JOYSTICK_LEFT }?.autoRotate ?: true
        fresh.nodes.filter { it.type == ControlType.JOYSTICK_LEFT }.forEach { it.autoRotate = autoRotate }
        val aimOnly = old.nodes.firstOrNull { it.type == ControlType.JOYSTICK_RIGHT }?.aimOnly ?: false
        fresh.nodes.filter { it.type == ControlType.JOYSTICK_RIGHT }.forEach { it.aimOnly = aimOnly }
        keepHaptics(old, fresh)
        return fresh
    }

    /** Haptics is the player's preference, not part of an arrangement: a reset, preset or import leaves it alone. */
    internal fun keepHaptics(from: TouchLayoutData, to: TouchLayoutData) {
        val off = from.nodes.filter { it.hapticsOff }.map { it.id }.toSet()
        to.nodes.forEach { it.hapticsOff = it.id in off }
    }

    fun saveLayout(context: Context, layout: TouchLayoutData) {
        val jsonStr = gson.toJson(layout)

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAYOUT_DATA, jsonStr)
            .apply()
    }

    /** Hold button above Defend: the primary attack as tapping the right stick, for thumbs that skip the stick. */
    private fun defaultAttackNode() = ControlNode(
        "btn_attack", ControlType.BUTTON, 0.664f, 0.431f,
        buttonCode = AXIS_RTRIGGER, isAxisTrigger = true, label = "Attack",
    )

    /** E, the game's interact key (The Watch objects), below the attacks. */
    private fun defaultInteractNode() = ControlNode(
        "btn_interact", ControlType.BUTTON, ATTACKS_X, 0.83f, keyCode = KEY_E, label = "E",
    )

    private fun defaultMapNode() = ControlNode("btn_map", ControlType.BUTTON, MAP_X, MAP_Y, keyCode = KEY_B, label = "Map")

    fun createDefaultLayout(): TouchLayoutData {
        // Hand-tuned positions on a grid (the iOS port holds the same numbers, SKTouchControls.m): mirrored sticks, the right one larger, a
        // right column of four (Prev Weap, Attack, Defend, Next Weap) with Bash and Dodge beside Prev Weap, attacks 1-3
        // right of the left stick, items 4-7 along the bottom.
        val layout = TouchLayoutData(defaultVersion = DEFAULT_LAYOUT_VERSION)

        // The left stick floats: it appears under the thumb inside a square pad. The right one is fixed, so aim snaps to a target.
        layout.nodes.add(ControlNode("joy_move", ControlType.JOYSTICK_LEFT, 0.20f, STICK_Y, scale = STICK_SCALE, fixedBase = false))

        // Right Joystick (Face): hold to charge or aim, tap for the primary attack (Joystick implementation).
        layout.nodes.add(ControlNode("joy_face", ControlType.JOYSTICK_RIGHT, 0.80f, STICK_Y, scale = RIGHT_STICK_SCALE, fixedBase = true))

        // Escape: top-left, level with the chrome row beside it.
        layout.nodes.add(ControlNode("btn_esc", ControlType.BUTTON, ESC_X, ESC_Y, keyCode = KEY_ESCAPE, label = "ESC"))

        // The Strafe button is retired for now. To bring it back, restore this line and stop addMissing removing it.
        // layout.nodes.add(ControlNode("btn_strafe", ControlType.BUTTON, ATTACKS_X, 0.72f, buttonCode = GP_BTN_RIGHT_THUMB, isToggle = true, label = "Strafe"))

        layout.nodes.add(defaultInteractNode())

        layout.nodes.add(defaultMapNode())

        layout.nodes.add(ControlNode("btn_defend", ControlType.BUTTON, 0.664f, 0.648f, buttonCode = AXIS_LTRIGGER, isAxisTrigger = true, label = "Defend"))

        layout.nodes.add(defaultAttackNode())

        layout.nodes.add(ControlNode("btn_shieldbash", ControlType.BUTTON, 0.664f + 0.0575f, 0.312f, buttonCode = GP_BTN_Y, label = "Bash"))
        layout.nodes.add(ControlNode("btn_dodge", ControlType.BUTTON, 0.664f + 0.0575f * 2.5f, 0.312f, buttonCode = GP_BTN_LEFT_THUMB, label = "Dodge"))
        layout.nodes.add(ControlNode("btn_prevweap", ControlType.BUTTON, 0.664f, 0.312f, buttonCode = GP_BTN_LEFT_BUMPER, label = "↑"))
        layout.nodes.add(ControlNode("btn_nextweap", ControlType.BUTTON, 0.664f, 0.768f, buttonCode = GP_BTN_RIGHT_BUMPER, label = "↓"))

        layout.nodes.add(ControlNode("btn_ab1", ControlType.BUTTON, ATTACKS_X, 0.39f, buttonCode = GP_BTN_A, label = "1"))
        layout.nodes.add(ControlNode("btn_ab2", ControlType.BUTTON, ATTACKS_X, 0.50f, buttonCode = GP_BTN_B, label = "2"))
        layout.nodes.add(ControlNode("btn_ab3", ControlType.BUTTON, ATTACKS_X, 0.61f, buttonCode = GP_BTN_X, label = "3"))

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
