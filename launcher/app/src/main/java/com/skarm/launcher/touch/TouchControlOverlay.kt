package com.skarm.launcher.touch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.SparseArray
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.skarm.launcher.GfxSettings
import com.skarm.launcher.NativeBridge
import com.skarm.launcher.R
import java.util.Locale
import kotlin.math.roundToInt

class TouchControlOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private var layoutData: TouchLayoutData = TouchControlManager.loadLayout(context).also {
        it.actionBarVisible = TouchControlManager.combatButtonsShown(NativeBridge.combatState)
        it.controlsEnabled = TouchControlManager.controlsShown
    }
    private val controlViews = mutableListOf<BaseTouchControl>()
    private var inEditMode = false

    val isEditing: Boolean get() = inEditMode

    // Play-mode routing: a pointer stays with the control it landed on for its whole life, keyed by pointer id.
    private val pointerTargets = SparseArray<BaseTouchControl>()

    // The pointer driving SK's mouse cursor (the one that landed on no control); SK's UI has a single cursor.
    private var cursorPointerId = MotionEvent.INVALID_POINTER_ID

    /** Latched at DOWN: buttonState reads 0 by release. */
    private var cursorButton = 0

    // A mouse is one pointer however many buttons: the second never gets its own DOWN, nor the first an UP while the second
    // is held. So the cursor is driven by diffing buttonState, not by pointer events.
    private var cursorIsMouse = false
    private var mouseButtons = 0
    private var cursorX = 0f
    private var cursorY = 0f

    private var selectedView: BaseTouchControl? = null
    private var dX = 0f
    private var dY = 0f

    /** Arranging the controls, or the full settings with the controls locked. */
    enum class EditorPage { EDIT, SETTINGS }

    private var page = EditorPage.EDIT

    private val nodePanel: LinearLayout
    private val tabStrip: LinearLayout


    private val editorPanel: LinearLayout

    // Scrolls: the graphics rows make it taller than a landscape phone.
    private val editorScroll: android.widget.ScrollView

    private var cachedNodeTitle: TextView? = null
    private var cachedVisibleSwitch: Switch? = null
    private var cachedAutoRotateSwitch: Switch? = null
    private var cachedFloatingSwitch: Switch? = null
    private var cachedAttackSwitch: Switch? = null
    private var cachedHapticsSwitch: Switch? = null
    private var cachedScaleLabel: TextView? = null
    private var cachedScaleSlider: SeekBar? = null

    private var resetArmed = false
    private var resetDotAnimator: android.animation.ObjectAnimator? = null
    private val resetDisarm = Runnable {
        resetArmed = false
        updateResetButton()
    }

    init {
        editorPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HudPalette.SURFACE)
            setPadding(32, 32, 32, 32)
            // Bounded: a MATCH_PARENT separator would force the WRAP_CONTENT vertical LinearLayout across the whole screen.
            val panelWidth = (320 * resources.displayMetrics.density).toInt()
            // Top, not centred: a taller panel would be cut off at both ends, the top unreachable.
            layoutParams = LayoutParams(panelWidth, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)

            val panel = this

            fun switchRow(label: String, tag: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(context).apply {
                text = label
                setTextColor(Color.WHITE)
                this.tag = tag
                isChecked = checked
                setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            }

            val opacityLabel = whiteText(opacityText()).apply { tag = "opacityLabel" }
            val opacitySlider = SeekBar(context).apply {
                max = 100
                tag = "opacitySlider"
                progress = opacityToProgress(layoutData.globalOpacity)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        layoutData.globalOpacity = progressToOpacity(progress)
                        refreshSliderLabels()
                        applyControlAppearance()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }

            // Resolution (render scale): lower means fewer pixels and a bigger HUD. 0 -> the floor (60%, or 30% unlocked), 100 -> 1.0x.
            val resolutionLabel = whiteText(resolutionText()).apply { tag = "resolutionLabel" }
            val resolutionSlider = SeekBar(context).apply {
                max = 100
                tag = "resolutionSlider"
                progress = renderScaleToProgress(layoutData.renderScale, resolutionFloor())
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        // Moving the slider to re-map it (the floor changed) must not rewrite the scale.
                        if (!fromUser && resolutionSliderRemapping) return
                        // Track live, apply on release: the surface rebuild would thrash EGL mid-drag.
                        layoutData.renderScale = progressToRenderScale(progress, resolutionFloor())
                        refreshSliderLabels()
                        updateGfxEnabled(panel)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        renderScaleChangeListener?.invoke(layoutData.renderScale)
                    }
                })
            }

            val sharpenLabel = whiteText(sharpenText(GfxSettings.sharpenPercent(context))).apply { tag = "sharpenLabel" }
            val sharpenSlider = SeekBar(context).apply {
                max = GfxSettings.MAX_SHARPEN
                tag = "sharpenSlider"
                progress = GfxSettings.sharpenPercent(context)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        sharpenLabel.text = sharpenText(progress)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        // On release, like the resolution.
                        GfxSettings.setSharpenPercent(context, progress)
                        gfxChangeListener?.invoke()
                    }
                })
            }

            val fxQualityLabel = whiteText(fxQualityText(GfxSettings.fxQuality(context))).apply { tag = "fxQualityLabel" }
            val fxQualitySlider = SeekBar(context).apply {
                max = GfxSettings.MAX_FX_QUALITY
                tag = "fxQualitySlider"
                progress = GfxSettings.fxQuality(context)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        fxQualityLabel.text = fxQualityText(progress)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        GfxSettings.setFxQuality(context, progress)
                        gfxChangeListener?.invoke()
                    }
                })
            }

            addView(
                switchRow("Show Controls", "enableSwitch", layoutData.controlsEnabled) { on ->
                    layoutData.controlsEnabled = on
                    TouchControlManager.controlsShown = on
                    applyControlAppearance()
                },
            )
            // Graphics (cpp/skgfx.c). Stored apart from the touch layout, so Reset Layout leaves them alone.
            Haptics.enabled = GfxSettings.haptics(context) && !GfxSettings.batterySaver(context)
            addView(
                switchRow(context.getString(R.string.gfx_show_cursor), "cursorSwitch", GfxSettings.showCursor(context)) { on ->
                    GfxSettings.setShowCursor(context, on)
                    cursorChangeListener?.invoke(on)
                },
            )
            addView(
                switchRow(context.getString(R.string.gfx_show_fps), "fpsSwitch", GfxSettings.showFps(context)) { on ->
                    GfxSettings.setShowFps(context, on)
                    fpsChangeListener?.invoke(on)
                },
            )
            addView(
                switchRow(context.getString(R.string.pref_avoid_edges), "avoidEdgesSwitch", GfxSettings.avoidEdges(context)) { on ->
                    GfxSettings.setAvoidEdges(context, on)
                    avoidEdgesChangeListener?.invoke()
                },
            )
            addView(
                switchRow(context.getString(R.string.gfx_unlock_low_res), "unlockLowResSwitch", GfxSettings.unlockLowResolutions(context)) { on ->
                    GfxSettings.setUnlockLowResolutions(context, on)
                    applyResolutionFloor()
                },
            )
            addView(
                switchRow(context.getString(R.string.gfx_sharp_hud), "sharpHudSwitch", GfxSettings.sharpHud(context)) { on ->
                    GfxSettings.setSharpHud(context, on)
                    gfxChangeListener?.invoke()
                },
            )
            addView(
                switchRow(context.getString(R.string.gfx_shader_effects), "shaderEffectsSwitch", GfxSettings.shaderEffects(context)) { on ->
                    GfxSettings.setShaderEffects(context, on)
                    updateGfxEnabled(panel)
                    gfxChangeListener?.invoke()
                },
            )

            addSliderRow(this, opacityLabel, opacitySlider) {
                // The slider rounds to a whole step; put the exact default back, as applyLayout does.
                val exact = TouchControlManager.createDefaultLayout().globalOpacity
                opacitySlider.progress = opacityToProgress(exact)
                layoutData.globalOpacity = exact
                refreshSliderLabels()
                applyControlAppearance()
            }
            addSliderRow(this, resolutionLabel, resolutionSlider) {
                // Setting the progress from code does not fire onStopTrackingTouch, so apply it here.
                val before = layoutData.renderScale
                val default = TouchControlManager.createDefaultLayout().renderScale
                resolutionSlider.progress = renderScaleToProgress(default, resolutionFloor())
                layoutData.renderScale = default
                refreshSliderLabels()
                updateGfxEnabled(panel)
                if (default != before) renderScaleChangeListener?.invoke(default)
            }
            addSliderRow(this, sharpenLabel, sharpenSlider) {
                sharpenSlider.progress = 0
                GfxSettings.setSharpenPercent(context, 0)
                gfxChangeListener?.invoke()
            }
            addSliderRow(this, fxQualityLabel, fxQualitySlider) {
                fxQualitySlider.progress = GfxSettings.DEFAULT_FX_QUALITY
                GfxSettings.setFxQuality(context, GfxSettings.DEFAULT_FX_QUALITY)
                gfxChangeListener?.invoke()
            }
            updateGfxEnabled(panel)

            // Layouts and Reset Layout share a row. The host Activity provides the library (it needs file pickers), so Layouts stays
            // hidden until a host sets one, and Reset then takes the whole row.
            val layoutsButton = brandButton(context.getString(R.string.layouts_button), filled = false).apply {
                tag = "layoutsButton"
                visibility = View.GONE
                setOnClickListener { layoutLibraryRequestListener?.invoke() }
            }
            // Double-tap gated so a stray tap does not wipe work.
            val resetButton = brandButton(resetLabel(), filled = defaultIsNewer()).apply {
                tag = "resetButton"
                setOnClickListener { handleResetTap(this) }
            }
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(8), 0, 0)
                    addView(layoutsButton, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                    addView(
                        FrameLayout(context).apply {
                            addView(resetButton, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                            addView(
                                View(context).apply {
                                    tag = "resetDot"
                                    background = GradientDrawable().apply {
                                        shape = GradientDrawable.OVAL
                                        setColor(Color.WHITE)
                                    }
                                    visibility = View.GONE
                                },
                                LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.END).apply {
                                    topMargin = dp(6)
                                    marginEnd = dp(6)
                                },
                            )
                        },
                        LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                },
            )
        }

        editorScroll = android.widget.ScrollView(context).apply {
            visibility = View.GONE
            // Below the tab strip, scrolling in what is left.
            val d = resources.displayMetrics.density
            layoutParams = LayoutParams((320 * d).toInt(), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply {
                    topMargin = (64 * d).toInt()
                    bottomMargin = (8 * d).toInt()
                }
            addView(editorPanel)
        }

        // The selected control's dialog (Edit page only): docked at the middle of the screen or nearest it (dockNodePanel).
        val density = resources.displayMetrics.density
        nodePanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HudPalette.SURFACE)
            setPadding(24, 24, 24, 24)
            visibility = View.GONE
            isClickable = true // a tap on the panel itself must not fall through and deselect
            layoutParams = LayoutParams((NODE_PANEL_DP * density).toInt(), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
            cachedNodeTitle = TextView(context).apply { setTextColor(Color.WHITE) }.also { addView(it) }
            cachedVisibleSwitch = Switch(context).apply {
                text = "Visible"
                setTextColor(Color.WHITE)
                setOnCheckedChangeListener { _, isChecked ->
                    selectedView?.let {
                        it.node.visible = isChecked
                        it.alpha = if (isChecked) layoutData.globalOpacity else 0.3f // keep visible in edit mode
                    }
                }
            }.also { addView(it) }
            cachedAutoRotateSwitch = Switch(context).apply {
                text = "Auto rotate player"
                setTextColor(Color.WHITE)
                visibility = View.GONE
                setOnCheckedChangeListener { _, isChecked ->
                    selectedView?.node?.autoRotate = isChecked
                    syncFacingLock()
                }
            }.also { addView(it) }
            cachedFloatingSwitch = Switch(context).apply {
                text = "Floating"
                setTextColor(Color.WHITE)
                visibility = View.GONE
                setOnCheckedChangeListener { _, isChecked ->
                    val view = selectedView ?: return@setOnCheckedChangeListener
                    if (view.node.type == ControlType.BUTTON || view.node.isFixed == !isChecked) return@setOnCheckedChangeListener
                    view.node.fixedBase = !isChecked
                    view.invalidate()
                    this@TouchControlOverlay.requestLayout()
                    this@TouchControlOverlay.post { dockNodePanel() }
                }
            }.also { addView(it) }
            cachedAttackSwitch = Switch(context).apply {
                text = "Attack when held"
                setTextColor(Color.WHITE)
                visibility = View.GONE
                setOnCheckedChangeListener { _, isChecked ->
                    selectedView?.node?.takeIf { it.type == ControlType.JOYSTICK_RIGHT }?.aimOnly = !isChecked
                }
            }.also { addView(it) }
            cachedHapticsSwitch = Switch(context).apply {
                text = context.getString(R.string.gfx_haptics)
                setTextColor(Color.WHITE)
                setOnCheckedChangeListener { _, isChecked ->
                    selectedView?.node?.haptics = isChecked
                }
            }.also { addView(it) }
            val scaleLabel = whiteText("Scale").also { cachedScaleLabel = it }
            val scaleSlider = SeekBar(context).apply {
                max = 200 // 0.5x to 2.5x
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        selectedView?.let {
                            it.node.scale = 0.5f + (progress / 100f)
                            scaleLabel.text = scaleText(it.node.scale)
                            requestLayout()
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                    // The control grew or shrank: dock again, so it stays clear of the dialog.
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        post { dockNodePanel() }
                    }
                })
            }.also { cachedScaleSlider = it }
            addSliderRow(this, scaleLabel, scaleSlider) {
                selectedView?.let { view ->
                    val default = TouchControlManager.createDefaultLayout().nodes.firstOrNull { it.id == view.node.id }?.scale ?: 1f
                    scaleSlider.progress = ((default - 0.5f) * 100).roundToInt()
                    view.node.scale = default
                    scaleLabel.text = scaleText(default)
                    requestLayout()
                    post { dockNodePanel() }
                }
            }
        }

        // Top centre while the editor is open.
        tabStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(HudPalette.SURFACE)
            setPadding(8, 8, 8, 8)
            visibility = View.GONE
            isClickable = true
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = (8 * density).toInt() }
            fun tab(label: Int, name: String, onClick: () -> Unit) = Button(context).apply {
                text = context.getString(label)
                tag = name
                setOnClickListener { onClick() }
            }.also { addView(it) }
            tab(R.string.editor_tab_edit, "tabEdit") { showPage(EditorPage.EDIT) }
            tab(R.string.editor_tab_settings, "tabSettings") { showPage(EditorPage.SETTINGS) }
        }

        buildControls()
        addView(editorScroll)
        addView(nodePanel)
        addView(tabStrip)
    }

    private fun resolutionFloor() = TouchControlManager.minRenderScale(GfxSettings.unlockLowResolutions(context))

    private var resolutionSliderRemapping = false

    /**
     * Locking again lifts a scale below the floor back up to it and tells the game; otherwise the scale stays and only the
     * thumb moves.
     */
    private fun applyResolutionFloor() {
        val floor = resolutionFloor()
        val before = layoutData.renderScale
        if (layoutData.renderScale < floor) layoutData.renderScale = floor
        resolutionSliderRemapping = true
        editorPanel.findViewWithTag<SeekBar>("resolutionSlider")?.progress = renderScaleToProgress(layoutData.renderScale, floor)
        resolutionSliderRemapping = false
        refreshSliderLabels()
        updateGfxEnabled(editorPanel)
        if (layoutData.renderScale != before) renderScaleChangeListener?.invoke(layoutData.renderScale)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun whiteText(label: String) = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
    }

    /** Title (with the value) on the left, reset-to-default icon at the far end, slider below. */
    private fun addSliderRow(parent: LinearLayout, title: TextView, slider: SeekBar, onReset: () -> Unit) {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                ImageButton(context).apply {
                    setImageResource(R.drawable.ic_reset)
                    setBackgroundColor(Color.TRANSPARENT)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    contentDescription = context.getString(R.string.reset_default)
                    setOnClickListener { onReset() }
                },
                LinearLayout.LayoutParams(dp(36), dp(36)),
            )
        }
        parent.addView(header)
        parent.addView(slider, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun brandButton(label: String, filled: Boolean) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minWidth = 0
        minHeight = 0
        maxLines = 2
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(10), dp(8), dp(10))
        styleBrandButton(this, filled)
    }

    private fun styleBrandButton(button: Button, filled: Boolean) {
        val pink = context.getColor(R.color.brand_pink)
        button.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            if (filled) setColor(pink) else {
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), pink)
            }
        }
        button.setTextColor(if (filled) Color.WHITE else context.getColor(R.color.brand_pink_text))
    }

    private fun opacityText() = "Opacity: ${(layoutData.globalOpacity * 100).roundToInt()}%"

    private fun resolutionText() = "Resolution: ${(layoutData.renderScale * 100).roundToInt()}%"

    private fun scaleText(scale: Float) = "Scale: ${String.format(Locale.ROOT, "%.1f", scale)}x"

    private fun refreshSliderLabels() {
        editorPanel.findViewWithTag<TextView>("opacityLabel")?.text = opacityText()
        editorPanel.findViewWithTag<TextView>("resolutionLabel")?.text = resolutionText()
    }

    private fun sharpenText(percent: Int): String =
        if (percent <= 0) context.getString(R.string.gfx_sharpen_off) else context.getString(R.string.gfx_sharpen_value, percent)

    private fun fxQualityText(quality: Int): String =
        context.getString(R.string.gfx_fx_quality, resources.getStringArray(R.array.gfx_fx_qualities)[quality])

    /**
     * Sharp HUD needs a scene smaller than the window, so it is greyed out at 100% resolution; the shader effects are while
     * Battery Saver holds them back, and their quality while they are off.
     */
    private fun updateGfxEnabled(panel: LinearLayout) {
        val applies = GfxSettings.sharpHudApplies(layoutData.renderScale)
        panel.findViewWithTag<Switch>("sharpHudSwitch")?.apply {
            isEnabled = applies
            alpha = if (applies) 1f else 0.4f
        }
        val available = !GfxSettings.batterySaver(context)
        val effects = panel.findViewWithTag<Switch>("shaderEffectsSwitch")?.apply {
            isEnabled = available
            alpha = if (available) 1f else 0.4f
        }
        val shaded = available && effects?.isChecked == true
        panel.findViewWithTag<SeekBar>("fxQualitySlider")?.isEnabled = shaded
        panel.findViewWithTag<TextView>("fxQualityLabel")?.alpha = if (shaded) 1f else 0.4f
    }

    private fun buildControls() {
        // A pointer still routed to a discarded view would leave its button or axis held in the native mailbox for good.
        cancelActivePointers()
        controlViews.forEach { removeView(it) }
        controlViews.clear()
        StrafeInput.reset()

        for (node in layoutData.nodes) {
            val view = when (node.type) {
                ControlType.JOYSTICK_LEFT, ControlType.JOYSTICK_RIGHT -> TouchJoystickView(context, node)
                ControlType.BUTTON -> TouchButtonView(context, node)
            }
            addView(view)
            controlViews.add(view)
        }

        applyControlAppearance()
    }

    /**
     * Single source of truth for control visibility and alpha: call on any state change. In edit mode visible controls are
     * boosted to at least [EDIT_MODE_MIN_OPACITY] and hidden ones show faintly; exiting restores the user's opacity.
     */
    /**
     * Outside a level only the joysticks and ESC stay: without a hardware keyboard ESC is the only way out of a menu. The
     * editor shows every button, or they could not be arranged.
     */
    private fun isHiddenByShowButtons(node: ControlNode): Boolean =
        !layoutData.actionBarVisible &&
            !inEditMode &&
            node.type == ControlType.BUTTON &&
            node.id != TouchControlManager.NODE_ESC

    fun onCombatState(state: Int) {
        val show = TouchControlManager.combatButtonsShown(state)
        if (layoutData.actionBarVisible == show) return
        layoutData.actionBarVisible = show
        if (!show) controlViews.filterIsInstance<TouchButtonView>().forEach { it.clearToggle() }
        applyControlAppearance()
    }

    fun toggleControlsEnabled(): Boolean {
        layoutData.controlsEnabled = !layoutData.controlsEnabled
        TouchControlManager.controlsShown = layoutData.controlsEnabled
        editorPanel.findViewWithTag<Switch>("enableSwitch")?.isChecked = layoutData.controlsEnabled
        applyControlAppearance()
        return layoutData.controlsEnabled
    }

    /** The launcher's editor: nothing to play, so the controls are always shown and the switch would do nothing. */
    fun alwaysShowControls() {
        layoutData.controlsEnabled = true
        editorPanel.findViewWithTag<Switch>("enableSwitch")?.visibility = View.GONE
        applyControlAppearance()
    }

    /** [StrafeInput] keeps the player facing where they are while only the left stick moves them. */
    private fun syncFacingLock() {
        StrafeInput.setAutoRotateOff(
            layoutData.controlsEnabled &&
                layoutData.nodes.any { it.type == ControlType.JOYSTICK_LEFT && it.holdFacing },
        )
    }

    private fun applyControlAppearance() {
        val enabled = layoutData.controlsEnabled
        if (!enabled) {
            cancelActivePointers()
            controlViews.filterIsInstance<TouchButtonView>().forEach { it.clearToggle() }
        }
        for (view in controlViews) {
            // The Settings page shows the controls as they play, so opacity and Show Combat Buttons can be judged.
            if (inEditMode && page == EditorPage.EDIT) {
                applyEditModeAppearance(view)
            } else {
                applyPlayModeAppearance(view, enabled)
            }
        }

        // SK must see the pad as connected whenever the controls are enabled, or glfwGetGamepadState reports "no controller" and
        // every touch is dropped.
        NativeBridge.onVirtualGamepadConnected(enabled)
        syncFacingLock()

        // The chrome buttons follow the controls' own opacity, including the editor's boost while arranging.
        val editBoost = inEditMode && page == EditorPage.EDIT
        opacityChangeListener?.invoke(
            if (editBoost) maxOf(layoutData.globalOpacity, EDIT_MODE_MIN_OPACITY) else layoutData.globalOpacity,
        )
        // Editing keeps them on screen regardless, or they could not be repositioned.
        controlsEnabledChangeListener?.invoke(enabled || inEditMode)
    }

    private fun applyEditModeAppearance(view: BaseTouchControl) {
        view.visibility = View.VISIBLE
        val shown = view.node.visible && !isHiddenByShowButtons(view.node)
        view.alpha = if (shown) {
            maxOf(layoutData.globalOpacity, EDIT_MODE_MIN_OPACITY)
        } else {
            EDIT_HIDDEN_OPACITY
        }
    }

    private fun applyPlayModeAppearance(view: BaseTouchControl, enabled: Boolean) {
        val shown = view.node.visible && !isHiddenByShowButtons(view.node)
        // Show Controls off leaves ESC up: it is the way out of a menu, and the eye button is no reason to lose it.
        val up = enabled || view.node.id == TouchControlManager.NODE_ESC
        view.visibility = if (up && shown) View.VISIBLE else View.GONE
        view.alpha = layoutData.globalOpacity
    }

    var opacityChangeListener: ((Float) -> Unit)? = null

    /** The keyboard, gear and eye buttons stay on screen either way. */
    var controlsEnabledChangeListener: ((Boolean) -> Unit)? = null

    val controlsEnabled: Boolean get() = layoutData.controlsEnabled

    // The host Activity applies the render scale (0.5..1.0) to the game surface.
    var renderScaleChangeListener: ((Float) -> Unit)? = null

    /** Setting it reveals the panel's "Layouts" button. */
    var layoutLibraryRequestListener: (() -> Unit)? = null
        set(value) {
            field = value
            editorPanel.findViewWithTag<Button>("layoutsButton")?.visibility =
                if (value != null) View.VISIBLE else View.GONE
        }

    // Sharpening or Sharp HUD changed (read back from GfxSettings), or the FPS counter.
    var gfxChangeListener: (() -> Unit)? = null
    var fpsChangeListener: ((Boolean) -> Unit)? = null

    /** The mouse cursor was switched on or off (read it back from [GfxSettings.showCursor]). */
    var cursorChangeListener: ((Boolean) -> Unit)? = null

    /** "Avoid screen edges" was switched (read it back from [GfxSettings.avoidEdges]); the game re-insets its surface. */
    var avoidEdgesChangeListener: (() -> Unit)? = null

    // Lets the host toggle drag-to-reposition on the chrome buttons.
    var editModeChangeListener: ((Boolean) -> Unit)? = null

    fun currentRenderScale(): Float = layoutData.renderScale

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)

        val w = right - left
        val h = bottom - top

        val baseJoySize = w * 0.135f
        // Same edge length as the chrome icon buttons (the old w*0.067 looked oversized on a phone).
        val baseBtnSize = resources.getDimension(R.dimen.chrome_button_size)

        for (view in controlViews) {
            val node = view.node
            val base = if (node.type == ControlType.BUTTON) baseBtnSize * BUTTON_SIZE_FACTOR else baseJoySize
            val size = base * node.scale

            // A floating stick lives in a square zone around its saved spot (kept on screen) and appears inside it, under the thumb;
            // a fixed one stays at the spot, in a box only a little larger than its circle.
            if (view is TouchJoystickView) {
                val factor = if (node.isFixed) FIXED_REACH_FACTOR else FLOAT_ZONE_FACTOR
                val zone = minOf(size * factor, h * 0.62f, w * 0.36f)
                val zl = (w * node.xPercent - zone / 2f).coerceIn(0f, maxOf(0f, w - zone))
                val zt = (h * node.yPercent - zone / 2f).coerceIn(0f, maxOf(0f, h - zone))
                view.stickRadius = minOf(size / 2f, zone / 2f)
                view.layout(zl.toInt(), zt.toInt(), (zl + zone).toInt(), (zt + zone).toInt())
                continue
            }

            val cx = w * node.xPercent
            val cy = h * node.yPercent

            val l = (cx - size / 2).toInt()
            val t = (cy - size / 2).toInt()
            val r = (cx + size / 2).toInt()
            val b = (cy + size / 2).toInt()

            view.layout(l, t, r, b)
        }

        placeTabStrip(w)
        bringChromeToFront()
        dockNodePanel()
    }

    /** Centred at the top, but clear of the game's chrome row (its right edge is the keyboard button's). */
    private fun placeTabStrip(w: Int) {
        val d = resources.displayMetrics.density
        tabStrip.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val centredLeft = (w - tabStrip.measuredWidth) / 2f
        val chromeRight = w * CHROME_ROW_RIGHT_X + resources.getDimension(R.dimen.chrome_button_size) / 2f + 12 * d
        tabStrip.translationX = maxOf(0f, chromeRight - centredLeft)
    }

    fun toggleEditMode() {
        // Whatever is under a finger stops receiving events across this switch: release it first.
        cancelActivePointers()
        inEditMode = !inEditMode

        if (!inEditMode) {
            TouchControlManager.saveLayout(context, layoutData)
            selectedView = null
        }

        applyPage()
        editModeChangeListener?.invoke(inEditMode)
    }

    fun showPage(next: EditorPage) {
        if (!inEditMode) return
        page = next
        if (next != EditorPage.EDIT) selectView(null)
        applyPage()
    }

    /** Edit: controls draggable plus the selected control's dialog. Settings: controls locked, plus the full panel. */
    private fun applyPage() {
        tabStrip.visibility = if (inEditMode) View.VISIBLE else View.GONE
        tabStrip.findViewWithTag<View>("tabEdit")?.alpha = if (page == EditorPage.EDIT) 1f else 0.55f
        tabStrip.findViewWithTag<View>("tabSettings")?.alpha = if (page == EditorPage.SETTINGS) 1f else 0.55f
        editorScroll.visibility = if (inEditMode && page == EditorPage.SETTINGS) View.VISIBLE else View.GONE
        updateGfxEnabled(editorPanel) // Battery Saver may have changed since

        for (view in controlViews) {
            // Locked, not "playing": both pages keep inEditMode so no touch reaches the game.
            view.inEditMode = inEditMode
            view.outlineVisible = page == EditorPage.EDIT
            view.isSelectedNode = false
            view.invalidate()
        }

        applyControlAppearance()
        updateEditorPanel()
        bringChromeToFront()
    }

    private fun bringChromeToFront() {
        editorScroll.bringToFront()
        nodePanel.bringToFront()
        tabStrip.bringToFront()
    }

    private fun handleResetTap(button: Button) {
        if (resetArmed) {
            removeCallbacks(resetDisarm)
            resetArmed = false
            resetLayout()
        } else {
            resetArmed = true
            button.text = RESET_CONFIRM_LABEL
            styleBrandButton(button, filled = true)
            removeCallbacks(resetDisarm)
            postDelayed(resetDisarm, RESET_CONFIRM_WINDOW_MS)
        }
    }

    private fun resetLayout() = applyLayout(TouchControlManager.createDefaultLayout())

    private fun defaultIsNewer() = layoutData.defaultVersion < TouchControlManager.DEFAULT_LAYOUT_VERSION

    private fun resetLabel() = RESET_LABEL

    private fun updateResetDot() {
        val dot = editorPanel.findViewWithTag<View>("resetDot") ?: return
        if (defaultIsNewer()) {
            dot.visibility = View.VISIBLE
            if (resetDotAnimator == null) {
                resetDotAnimator = android.animation.ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.15f).apply {
                    duration = 700
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    repeatMode = android.animation.ValueAnimator.REVERSE
                    start()
                }
            }
        } else {
            resetDotAnimator?.cancel()
            resetDotAnimator = null
            dot.visibility = View.GONE
        }
    }

    override fun onDetachedFromWindow() {
        StrafeInput.reset()
        removeCallbacks(resetDisarm)
        resetDotAnimator?.cancel()
        resetDotAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateResetDot()
    }

    private fun updateResetButton() {
        updateResetDot()
        if (resetArmed) return
        editorPanel.findViewWithTag<Button>("resetButton")?.let {
            it.text = resetLabel()
            styleBrandButton(it, filled = defaultIsNewer())
        }
    }

    fun currentLayoutSnapshot(): TouchLayoutData =
        layoutData.copy(nodes = layoutData.nodes.map { it.copy() }.toMutableList())

    fun applyLayout(data: TouchLayoutData) {
        val previousRenderScale = layoutData.renderScale
        // Neither belongs to the arrangement: a reset, preset or import does not flip them.
        data.actionBarVisible = layoutData.actionBarVisible
        data.controlsEnabled = layoutData.controlsEnabled
        TouchControlManager.keepHaptics(from = layoutData, to = data)
        layoutData = data
        selectView(null)
        buildControls()
        TouchControlManager.saveLayout(context, layoutData)

        editorPanel.findViewWithTag<Switch>("enableSwitch")?.isChecked = layoutData.controlsEnabled
        // Moving the slider fires its listener, which rounds the opacity to a whole slider step;
        // put the exact value back so a preset or import keeps what it said.
        val exactOpacity = layoutData.globalOpacity
        editorPanel.findViewWithTag<SeekBar>("opacitySlider")?.progress = opacityToProgress(exactOpacity)
        layoutData.globalOpacity = exactOpacity
        editorPanel.findViewWithTag<SeekBar>("resolutionSlider")?.progress =
            renderScaleToProgress(layoutData.renderScale, resolutionFloor())
        refreshSliderLabels()
        updateGfxEnabled(editorPanel)
        // In game this resizes the surface, so only when the scale actually changed: a preset
        // keeps the current one, Reset may not.
        if (layoutData.renderScale != previousRenderScale) {
            renderScaleChangeListener?.invoke(layoutData.renderScale)
        }

        updateResetButton()

        bringChromeToFront()
    }

    /**
     * Pointers that hit no control, in this overlay's space, as ACTION_DOWN/_MOVE/_UP; GameActivity turns them into SK cursor
     * input. The overlay claims every gesture in play mode, so without forwarding a missed tap is lost, and letting the
     * SurfaceView take the gesture would keep any later finger from reaching a control.
     */
    var cursorTouchListener: ((action: Int, x: Float, y: Float, button: Int) -> Unit)? = null

    /**
     * Otherwise the platform routes each pointer straight to the control containing it: [handlePlayTouch] sees only misses,
     * [pointerTargets] stays empty (nothing can release a held control on rebuild), and the cursor works for one finger only.
     */
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // Never in edit mode: the editor panel's sliders and switches need their own touches (controls return false from
        // onTouchEvent while editing, so drags still reach us).
        return !inEditMode
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!inEditMode) {
            return handlePlayTouch(event)
        }
        if (page == EditorPage.SETTINGS) return true

        val action = event.actionMasked

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                var tappedView: BaseTouchControl? = null
                for (i in controlViews.size - 1 downTo 0) {
                    val view = controlViews[i]
                    if (isPointInsideView(event.x, event.y, view)) {
                        tappedView = view
                        break
                    }
                }

                if (tappedView != null) {
                    selectView(tappedView)
                    // Layout coordinates, as the hit test uses: x/y include the view's translation.
                    dX = tappedView.left - event.x
                    dY = tappedView.top - event.y
                } else {
                    selectView(null)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                selectedView?.let { view ->
                    // The saved percent is the only position: also moving the view left a translation the next layout added, so a control
                    // jumped on the next tap.
                    view.node.xPercent = dragPercent(event.x, dX, view.width.toFloat(), width.toFloat())
                    view.node.yPercent = dragPercent(event.y, dY, view.height.toFloat(), height.toFloat())
                    requestLayout()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dockNodePanel()
                return true
            }
        }
        return false
    }

    /**
     * A finger reports 0 (left). A real mouse fills buttonState; reporting its secondary click as left made context menus
     * unreachable.
     */
    private fun glfwButton(event: MotionEvent): Int = when {
        event.buttonState and MotionEvent.BUTTON_SECONDARY != 0 -> 1
        event.buttonState and MotionEvent.BUTTON_TERTIARY != 0 -> 2
        else -> 0
    }

    private fun isPointInsideView(x: Float, y: Float, view: View): Boolean {
        return x >= view.left && x <= view.right && y >= view.top && y <= view.bottom
    }

    /**
     * event.x/y are pointer 0's whatever the action, so testing every finger there meant no button could be pressed while
     * a thumb held a joystick, and a release hit whichever control held pointer 0 (stuck buttons). Android's dispatch would
     * hand a whole gesture to one child, hence manual per-pointer routing.
     */
    private fun handlePlayTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                val x = event.getX(index)
                val y = event.getY(index)

                // A stick's view is its zone, found by position like any control; later buttons lying over it win the touch.
                val target = controlViews.lastOrNull { view ->
                    view.visibility == View.VISIBLE && isPointInsideView(x, y, view)
                }
                if (target != null && pointerTargets.indexOfValue(target) >= 0) {
                    // A second finger on a held control is swallowed rather than clicking through into the game world.
                    return true
                }
                // Capture only if the control took the press: a joystick refuses a touch in its box but outside its circle, which should
                // still reach the game cursor.
                if (target != null && dispatchToControl(target, MotionEvent.ACTION_DOWN, event, index)) {
                    pointerTargets.put(id, target)
                } else if (cursorPointerId == MotionEvent.INVALID_POINTER_ID) {
                    cursorPointerId = id
                    cursorX = x
                    cursorY = y
                    cursorIsMouse = event.getToolType(index) == MotionEvent.TOOL_TYPE_MOUSE
                    if (cursorIsMouse) {
                        mouseButtons = 0
                        syncMouseButtons(event.buttonState, x, y)
                    } else {
                        cursorButton = glfwButton(event)
                        if (layoutData.controlsEnabled) StrafeInput.setTapping(true)
                        cursorTouchListener?.invoke(MotionEvent.ACTION_DOWN, x, y, cursorButton)
                    }
                }
                // Always claim the gesture: handing a miss to the SurfaceView would keep later fingers from reaching a control.
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                for (index in 0 until event.pointerCount) {
                    val id = event.getPointerId(index)
                    val target = pointerTargets.get(id)
                    if (target != null) {
                        dispatchToControl(target, MotionEvent.ACTION_MOVE, event, index)
                    } else if (id == cursorPointerId) {
                        cursorX = event.getX(index)
                        cursorY = event.getY(index)
                        if (cursorIsMouse) {
                            syncMouseButtons(event.buttonState, event.getX(index), event.getY(index))
                        }
                        cursorTouchListener?.invoke(
                            MotionEvent.ACTION_MOVE, event.getX(index), event.getY(index),
                            cursorButton,
                        )
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                val target = pointerTargets.get(id)
                if (target != null) {
                    pointerTargets.remove(id)
                    dispatchToControl(target, MotionEvent.ACTION_UP, event, index)
                } else if (id == cursorPointerId) {
                    cursorPointerId = MotionEvent.INVALID_POINTER_ID
                    if (cursorIsMouse) {
                        syncMouseButtons(0, event.getX(index), event.getY(index))
                        cursorIsMouse = false
                    } else {
                        cursorTouchListener?.invoke(
                            MotionEvent.ACTION_UP, event.getX(index), event.getY(index),
                            cursorButton,
                        )
                        StrafeInput.setTapping(false)
                    }
                    StrafeInput.reassert()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelActivePointers()
                return true
            }
        }
        return false
    }

    /** Single-pointer event in the control's own space, so getX(actionIndex) inside the control is always that pointer. */
    private fun dispatchToControl(
        view: BaseTouchControl,
        action: Int,
        event: MotionEvent,
        pointerIndex: Int,
    ): Boolean {
        val copy = MotionEvent.obtain(
            event.downTime,
            event.eventTime,
            action,
            event.getX(pointerIndex) - view.left - view.translationX,
            event.getY(pointerIndex) - view.top - view.translationY,
            event.metaState,
        )
        val handled = view.dispatchTouchEvent(copy)
        copy.recycle()
        return handled
    }

    private fun cancelActivePointers() {
        // Every control, not just those we hold a pointer for: one can be mid-press from a touch the platform delivered directly.
        controlViews.forEach { dispatchCancel(it) }
        pointerTargets.clear()
        if (cursorPointerId != MotionEvent.INVALID_POINTER_ID) {
            cursorPointerId = MotionEvent.INVALID_POINTER_ID
            if (cursorIsMouse) {
                syncMouseButtons(0, cursorX, cursorY)
                cursorIsMouse = false
            } else {
                cursorTouchListener?.invoke(MotionEvent.ACTION_UP, cursorX, cursorY, cursorButton)
                StrafeInput.setTapping(false)
            }
        }
    }

    /** A button change while another is held is a generic motion event; ignored unless the mouse is the cursor. */
    fun onMouseButtonChange(buttonState: Int, x: Float, y: Float) {
        if (cursorIsMouse) syncMouseButtons(buttonState, x, y)
    }

    private fun syncMouseButtons(buttonState: Int, x: Float, y: Float) {
        cursorX = x
        cursorY = y
        val now = mouseButtonMask(buttonState)
        val (pressed, released) = mouseButtonChanges(mouseButtons, now)
        mouseButtons = now
        for (button in 0..2) {
            if (released and (1 shl button) != 0) {
                cursorTouchListener?.invoke(MotionEvent.ACTION_UP, x, y, button)
            }
            if (pressed and (1 shl button) != 0) {
                cursorTouchListener?.invoke(MotionEvent.ACTION_DOWN, x, y, button)
            }
        }
    }

    private fun dispatchCancel(view: BaseTouchControl) {
        val copy = MotionEvent.obtain(
            0L, 0L, MotionEvent.ACTION_CANCEL, 0f, 0f, 0,
        )
        view.dispatchTouchEvent(copy)
        copy.recycle()
    }

    private fun selectView(view: BaseTouchControl?) {
        selectedView?.isSelectedNode = false
        selectedView?.invalidate()

        selectedView = view

        selectedView?.isSelectedNode = true
        selectedView?.invalidate()

        updateEditorPanel()
    }

    private fun updateEditorPanel() {
        val nodeTitle = cachedNodeTitle ?: return
        val visibleSwitch = cachedVisibleSwitch ?: return
        val scaleSlider = cachedScaleSlider ?: return

        val selected = selectedView
        if (selected != null && inEditMode && page == EditorPage.EDIT) {
            val node = selected.node
            nodeTitle.text = "Settings: ${node.label.ifEmpty { node.id }}"
            visibleSwitch.isChecked = node.visible
            cachedAutoRotateSwitch?.apply {
                visibility = if (node.type == ControlType.JOYSTICK_LEFT) View.VISIBLE else View.GONE
                isChecked = node.autoRotate
            }
            cachedFloatingSwitch?.apply {
                visibility = if (node.type == ControlType.BUTTON) View.GONE else View.VISIBLE
                isChecked = !node.isFixed
            }
            cachedAttackSwitch?.apply {
                visibility = if (node.type == ControlType.JOYSTICK_RIGHT) View.VISIBLE else View.GONE
                isChecked = !node.aimOnly
            }
            cachedHapticsSwitch?.isChecked = node.haptics
            scaleSlider.progress = ((node.scale - 0.5f) * 100).roundToInt()
            cachedScaleLabel?.text = scaleText(node.scale)
            nodePanel.visibility = View.VISIBLE
            dockNodePanel()
        } else {
            nodePanel.visibility = View.GONE
        }
    }

    private fun dockNodePanel() {
        if (selectedView == null) return
        if (nodePanel.visibility != View.VISIBLE || width == 0 || height == 0) return
        val d = resources.displayMetrics.density
        nodePanel.measure(
            MeasureSpec.makeMeasureSpec((NODE_PANEL_DP * d).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val reserved = listOf(
            Box(
                tabStrip.left + tabStrip.translationX,
                0f,
                tabStrip.right + tabStrip.translationX,
                64 * d,
            ),
            Box(width - 140 * d, 0f, width.toFloat(), 80 * d),
        )
        val control = selectedView ?: return
        val (x, y) = DialogDock.place(
            screenW = width.toFloat(),
            screenH = height.toFloat(),
            dialogW = nodePanel.measuredWidth.toFloat(),
            dialogH = nodePanel.measuredHeight.toFloat(),
            avoid = Box(
                control.left + control.translationX,
                control.top + control.translationY,
                control.right + control.translationX,
                control.bottom + control.translationY,
            ),
            reserved = reserved,
            margin = 12 * d,
            gap = 12 * d,
        )
        nodePanel.translationX = x
        nodePanel.translationY = y
    }

    companion object {
        private const val NODE_PANEL_DP = 240

        /** Fraction of the width (the keyboard button's centre, GameActivity.CHROME_KEYBOARD_X). */
        private const val CHROME_ROW_RIGHT_X = 0.4068f
        private const val RESET_LABEL = "Reset Layout"
        private const val RESET_CONFIRM_LABEL = "Tap again to confirm"
        private const val RESET_CONFIRM_WINDOW_MS = 2500L

        // In edit mode visible controls show at least this opaque, even at a very low global opacity.
        private const val EDIT_MODE_MIN_OPACITY = 0.85f

        private const val FLOAT_ZONE_FACTOR = 1.5f
        private const val FIXED_REACH_FACTOR = 1.25f

        private const val BUTTON_SIZE_FACTOR = 0.8f

        private const val EDIT_HIDDEN_OPACITY = 0.3f

        private val MIN_OPACITY = TouchControlManager.MIN_OPACITY

        private fun progressToOpacity(progress: Int): Float =
            MIN_OPACITY + (progress / 100f) * (1f - MIN_OPACITY)

        private fun opacityToProgress(opacity: Float): Int =
            (((opacity - MIN_OPACITY) / (1f - MIN_OPACITY)) * 100f).toInt().coerceIn(0, 100)

        private fun progressToRenderScale(progress: Int, floor: Float): Float =
            floor + (progress / 100f) * (1f - floor)

        private fun renderScaleToProgress(scale: Float, floor: Float): Int =
            (((scale - floor) / (1f - floor)) * 100f).roundToInt().coerceIn(0, 100)
    }
}

/** Android's mouse button bits as GLFW button bits: bit 0 left, 1 right, 2 middle. */
internal fun mouseButtonMask(buttonState: Int): Int {
    var mask = 0
    if (buttonState and MotionEvent.BUTTON_PRIMARY != 0) mask = mask or 1
    if (buttonState and MotionEvent.BUTTON_SECONDARY != 0) mask = mask or 2
    if (buttonState and MotionEvent.BUTTON_TERTIARY != 0) mask = mask or 4
    return mask
}

/** The (newly pressed, newly released) button masks going from [previous] to [now]. */
internal fun mouseButtonChanges(previous: Int, now: Int): Pair<Int, Int> =
    Pair(now and previous.inv(), previous and now.inv())
