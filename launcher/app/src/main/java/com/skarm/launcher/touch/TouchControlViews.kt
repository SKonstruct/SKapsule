package com.skarm.launcher.touch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.skarm.launcher.GameActivity
import com.skarm.launcher.NativeBridge
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

abstract class BaseTouchControl(context: Context, val node: ControlNode) : View(context) {
    var inEditMode: Boolean = false

    var outlineVisible: Boolean = true
    var isSelectedNode: Boolean = false

    private val editPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(10f, 10f), 0f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (inEditMode && outlineVisible) {
            editPaint.color = if (isSelectedNode) Color.YELLOW else Color.GRAY
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), editPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (inEditMode) return false // Overlay handles edit touches
        return handleGameTouch(event)
    }

    abstract fun handleGameTouch(event: MotionEvent): Boolean
}

object HudPalette {
    // Shared neutral HUD palette: dark, semi-transparent, no dynamic-color tint, so it reads as overlay chrome.
    const val SURFACE: Int = 0xB3000000.toInt() // popup panel
    const val BUTTON_IDLE: Int = 0x99202020.toInt() // touch button idle
    const val BUTTON_PRESSED: Int = 0xCC606060.toInt() // touch button pressed/toggled
    const val BUTTON_OUTLINE: Int = 0x47FFFFFF // touch button hairline edge, matches iOS
    const val JOY_BG: Int = 0x66202020.toInt() // joystick base (more transparent)
    const val JOY_KNOB: Int = 0xCC808080.toInt() // joystick knob
}

/**
 * Held, the game keeps the player facing where they are, so the left stick moves them without turning them. Held by the
 * Strafe button's latch, and for the left stick alone while "Auto rotate player" is off (unless the right stick or a tap
 * is aiming, which must be able to turn the player), or after a tap has had a moment to turn the player, so the stick
 * cannot turn them away from what the tap aimed at. One owner for the button, so none releases what another holds.
 */
internal object StrafeInput {
    private val handler = Handler(Looper.getMainLooper())
    private var latched = false
    private var autoRotateOff = false
    private var leftActive = false
    private var rightActive = false
    private var tapDown = false
    private var tapSettled = false
    private var pushed = false

    private val holding: Boolean
        get() = strafeHeld(latched, autoRotateOff, leftActive, rightActive, tapDown, tapSettled)

    private val settleTap = Runnable {
        tapSettled = true
        push()
    }
    private val releaseTap = Runnable {
        tapDown = false
        tapSettled = false
        push()
    }
    private val repush = Runnable { push(force = true) }

    private fun push(force: Boolean = false) {
        val now = holding
        if (!force && now == pushed) return
        pushed = now
        send(now)
    }

    // R3 and the keyboard binding (C) both mean Strafe in the game; sending both reaches it under any control scheme.
    private fun send(down: Boolean) {
        NativeBridge.onGamepadButton(TouchControlManager.GP_BTN_RIGHT_THUMB, down)
        NativeBridge.onKeyEvent(KEY_STRAFE, if (down) 1 else 0, 0)
    }

    fun setLatched(on: Boolean) {
        latched = on
        push()
    }

    fun setAutoRotateOff(on: Boolean) {
        autoRotateOff = on
        push()
    }

    fun setLeftActive(on: Boolean) {
        leftActive = on
        push()
    }

    fun setRightActive(on: Boolean) {
        rightActive = on
        push()
    }

    /** Strafe stays off briefly so the tap can turn the player, and is held after it while the left stick moves them. */
    fun setTapping(on: Boolean) {
        handler.removeCallbacks(releaseTap)
        if (on) {
            handler.removeCallbacks(settleTap)
            tapDown = true
            tapSettled = false
            push()
            handler.postDelayed(settleTap, TAP_SETTLE_MS)
        } else {
            handler.postDelayed(releaseTap, TAP_LINGER_MS)
        }
    }

    fun reset() {
        handler.removeCallbacksAndMessages(null)
        latched = false
        autoRotateOff = false
        leftActive = false
        rightActive = false
        tapDown = false
        tapSettled = false
        push(force = true)
    }

    /**
     * After a menu interaction (a pet or gear change) the game stops treating Strafe as held, but our reported state never
     * changed, so it sees no new press: release for a moment and hold again.
     */
    fun reassert() {
        if (!holding) return
        handler.removeCallbacks(repush)
        send(false)
        handler.postDelayed(repush, REASSERT_GAP_MS)
    }

    private const val KEY_STRAFE = 67 // GLFW_KEY_C
    private const val REASSERT_GAP_MS = 60L
    private const val TAP_SETTLE_MS = 120L
    private const val TAP_LINGER_MS = 250L
}

internal fun strafeHeld(
    latched: Boolean,
    autoRotateOff: Boolean,
    leftActive: Boolean,
    rightActive: Boolean,
    tapDown: Boolean,
    tapSettled: Boolean,
): Boolean = latched || (leftActive && !rightActive && ((autoRotateOff && !tapDown) || tapSettled))

private const val GHOST_ALPHA = 0x30
private const val CHARGE_MS = 400L
private const val CHARGE_TICK_MS = 220L

class TouchJoystickView(context: Context, node: ControlNode) : BaseTouchControl(context, node) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.JOY_BG
        style = Paint.Style.FILL
    }

    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.JOY_KNOB
        style = Paint.Style.FILL
    }

    private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.JOY_BG
        alpha = GHOST_ALPHA
        style = Paint.Style.FILL
    }

    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.JOY_BG
        style = Paint.Style.FILL
    }
    private val zoneOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.BUTTON_OUTLINE
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density
    }

    private var knobX = 0f
    private var knobY = 0f
    private var isDragging = false
    private var pointerId = -1

    val isHeld: Boolean get() = isDragging

    /** The view is the larger square zone the stick moves in, so the overlay says how big the stick inside it is. */
    var stickRadius = 0f

    private fun radius(): Float = if (stickRadius > 0f) stickRadius else min(width, height) / 2f

    // Stick centre inside the view: the middle at rest, then wherever the thumb lands.
    private var baseX = 0f
    private var baseY = 0f

    private val zoneRect = RectF()

    /** Right stick: this press holds the trigger, so its release must let go of it. */
    private var charging = false
    private var charged = false
    private val chargePulse = object : Runnable {
        override fun run() {
            if (!charging || !hasWindowFocus() || !inCombat()) return
            if (charged) Haptics.chargeTick(this@TouchJoystickView) else Haptics.charged(this@TouchJoystickView)
            charged = true
            postDelayed(this, CHARGE_TICK_MS)
        }
    }

    private fun inCombat() = TouchControlManager.combatButtonsShown(NativeBridge.combatState)

    private fun placeBase(x: Float, y: Float): Pair<Float, Float> {
        val r = radius()
        val newX = x.coerceIn(r, maxOf(r, width - r))
        val newY = y.coerceIn(r, maxOf(r, height - r))
        val moved = Pair(newX - baseX, newY - baseY)
        baseX = newX
        baseY = newY
        return moved
    }

    private val axisX = if (node.type == ControlType.JOYSTICK_LEFT) GameActivity.GP_AXIS_LEFT_X else GameActivity.GP_AXIS_RIGHT_X
    private val axisY = if (node.type == ControlType.JOYSTICK_LEFT) GameActivity.GP_AXIS_LEFT_Y else GameActivity.GP_AXIS_RIGHT_Y

    private var releaseAimTask: Runnable? = null
    private var lastReportedX = 0f
    private var lastReportedY = 0f

    override fun onDetachedFromWindow() {
        removeCallbacks(chargePulse)
        // A rebuilt layout replaces this joystick: finish its aim release now, or it fires later and zeroes the new one's aim.
        releaseAimTask?.let {
            removeCallbacks(it)
            it.run()
        }
        releaseAimTask = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetKnob()
    }

    private fun resetKnob() {
        baseX = width / 2f
        baseY = height / 2f
        knobX = baseX
        knobY = baseY
        if (node.type == ControlType.JOYSTICK_RIGHT) {
            releaseAimTask?.let { removeCallbacks(it) }
            // Strafe stays off until the aim hold ends, so the attack keeps the direction it was aimed in.
            val task = Runnable {
                reportAxis(0f, 0f)
                StrafeInput.setRightActive(false)
            }
            releaseAimTask = task
            postDelayed(task, 200)
        } else {
            reportAxis(0f, 0f)
            StrafeInput.setLeftActive(false)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val radius = radius()

        if (node.isFixed) {
            canvas.drawCircle(baseX, baseY, radius, bgPaint)
            canvas.drawCircle(knobX, knobY, radius * 0.4f, knobPaint)
            super.onDraw(canvas)
            return
        }

        // The zone the stick may start in, always shown so the player knows where to put a thumb; the stick appears only under a held thumb.
        zoneRect.set(0f, 0f, width.toFloat(), height.toFloat())
        val corner = min(width, height) * 0.12f
        canvas.drawRoundRect(zoneRect, corner, corner, zonePaint)
        canvas.drawRoundRect(zoneRect, corner, corner, zoneOutlinePaint)
        if (isDragging) {
            canvas.drawCircle(baseX, baseY, radius, bgPaint)
            canvas.drawCircle(knobX, knobY, radius * 0.4f, knobPaint)
        } else {
            canvas.drawCircle(baseX, baseY, radius, ghostPaint)
        }

        super.onDraw(canvas)
    }

    override fun handleGameTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val pointerIndex = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (!isDragging) {
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    // A fixed stick keeps its centre and takes a touch a little outside the circle (the view is larger than it).
                    val reach = if (node.isFixed) min(width, height) / 2f else radius()
                    if (!node.isFixed) placeBase(x, y)
                    val dx = x - baseX
                    val dy = y - baseY

                    if (sqrt((dx * dx + dy * dy).toDouble()) <= reach) {
                        isDragging = true
                        pointerId = event.getPointerId(pointerIndex)
                        Haptics.engage(this)

                        releaseAimTask?.let { removeCallbacks(it) }

                        if (node.type == ControlType.JOYSTICK_LEFT) {
                            StrafeInput.setLeftActive(true)
                        } else {
                            StrafeInput.setRightActive(true)
                        }

                        updateKnob(x, y)

                        // Aim first, so the first attack goes where the thumb landed. SK charges while RT = +1; a quick tap is the primary attack.
                        if (node.type == ControlType.JOYSTICK_RIGHT && !node.aimOnly) {
                            charging = true
                            charged = false
                            NativeBridge.onGamepadAxis(TouchControlManager.AXIS_RTRIGGER, 1f)
                            if (inCombat()) postDelayed(chargePulse, CHARGE_MS)
                        }
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    val index = event.findPointerIndex(pointerId)
                    if (index >= 0) {
                        updateKnob(event.getX(index), event.getY(index))
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (isDragging && event.getPointerId(pointerIndex) == pointerId) {
                    if (charged) Haptics.fire(this)
                    release()
                }
            }

            // A cancel (system gesture, rebuild, edit mode) carries no meaningful pointer: release unconditionally or the drag and RT charge stay asserted.
            MotionEvent.ACTION_CANCEL -> {
                if (isDragging) release()
            }
        }
        return isDragging
    }

    private fun release() {
        isDragging = false
        pointerId = -1
        resetKnob()

        if (charging) {
            charging = false
            charged = false
            removeCallbacks(chargePulse)
            NativeBridge.onGamepadAxis(TouchControlManager.AXIS_RTRIGGER, -1f)
        }
    }

    private fun updateKnob(x: Float, y: Float) {
        val radius = radius()
        val maxDist = radius * 0.6f
        if (maxDist <= 0f) return // degenerate bounds would push NaN into the axis

        var dx = x - baseX
        var dy = y - baseY
        var dist = sqrt((dx * dx + dy * dy).toDouble()).toFloat()

        // The base follows a thumb dragged past its range by the excess, so it never runs out of travel; kept inside the zone.
        if (dist > maxDist && !node.isFixed) {
            val over = dist - maxDist
            val (movedX, movedY) = placeBase(baseX + dx / dist * over, baseY + dy / dist * over)
            dx -= movedX
            dy -= movedY
            dist = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        }

        val centerX = baseX
        val centerY = baseY
        if (dist <= maxDist) {
            knobX = centerX + dx
            knobY = centerY + dy
        } else {
            val angle = atan2(dy.toDouble(), dx.toDouble())
            knobX = centerX + (maxDist * cos(angle)).toFloat()
            knobY = centerY + (maxDist * sin(angle)).toFloat()
        }

        val normX = (knobX - centerX) / maxDist
        val normY = (knobY - centerY) / maxDist

        reportAxis(normX, normY)
        invalidate()
    }

    private fun reportAxis(x: Float, y: Float) {
        lastReportedX = x
        lastReportedY = y
        NativeBridge.onGamepadAxis(axisX, x)
        NativeBridge.onGamepadAxis(axisY, y)
    }
}

class TouchButtonView(context: Context, node: ControlNode) : BaseTouchControl(context, node) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.BUTTON_IDLE
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 40f
    }

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudPalette.BUTTON_OUTLINE
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density
    }

    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    private var isPressedState = false
    private var isToggledOn = false

    private val buttonRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val centerX = width / 2f
        val centerY = height / 2f
        val size = min(width, height).toFloat()

        buttonRect.set(
            centerX - size / 2f,
            centerY - size / 2f,
            centerX + size / 2f,
            centerY + size / 2f,
        )

        val lit = isPressedState || isToggledOn
        bgPaint.color = if (lit) HudPalette.BUTTON_PRESSED else HudPalette.BUTTON_IDLE

        val cornerRadius = size * 0.25f
        canvas.drawRoundRect(buttonRect, cornerRadius, cornerRadius, bgPaint)

        // An icon button is tinted in its colour: a wash over the dark fill, a coloured edge, and the glyph.
        val glyph = ControlGlyphs.forNode(node.id)
        if (glyph != null && glyph.color != ControlGlyphs.COLOR_NEUTRAL) {
            bgPaint.color = withAlpha(glyph.color, if (lit) 0x80 else 0x33)
            canvas.drawRoundRect(buttonRect, cornerRadius, cornerRadius, bgPaint)
        }

        // Hairline edge as on iOS, inset by half the stroke so it sits inside the fill.
        val half = outlinePaint.strokeWidth / 2f
        outlinePaint.color = if (glyph != null && glyph.color != ControlGlyphs.COLOR_NEUTRAL) {
            withAlpha(glyph.color, 0x99)
        } else {
            HudPalette.BUTTON_OUTLINE
        }
        buttonRect.inset(half, half)
        canvas.drawRoundRect(buttonRect, cornerRadius - half, cornerRadius - half, outlinePaint)
        buttonRect.inset(-half, -half)

        if (glyph != null) {
            val glyphSize = size * 0.56f
            val s = glyphSize / ControlGlyphs.GRID
            glyphPaint.color = glyph.color
            canvas.save()
            canvas.translate(centerX - glyphSize / 2f, centerY - glyphSize / 2f)
            canvas.scale(s, s)
            canvas.drawPath(glyph.path, glyphPaint)
            canvas.restore()
        } else if (node.label.isNotEmpty()) {
            // Label scaled with the button, then shrunk to fit so multi-character labels stay inside on small screens.
            val maxWidth = size * 0.85f
            var ts = size * 0.32f
            textPaint.textSize = ts
            val measured = textPaint.measureText(node.label)
            if (measured > maxWidth) {
                ts *= maxWidth / measured
                textPaint.textSize = ts
            }
            val metrics = textPaint.fontMetrics
            val baseline = centerY - (metrics.ascent + metrics.descent) / 2
            canvas.drawText(node.label, centerX, baseline, textPaint)
        }

        super.onDraw(canvas)
    }

    override fun handleGameTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                isPressedState = true
                if (node.isToggle) {
                    isToggledOn = !isToggledOn
                    Haptics.toggle(this, isToggledOn)
                    reportInput(isToggledOn)
                } else {
                    Haptics.press(this)
                    reportInput(true)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                isPressedState = false
                if (!node.isToggle) {
                    reportInput(false)
                } else if (action == MotionEvent.ACTION_CANCEL && isToggledOn) {
                    // The latch has no later release: a cancel (controls hidden, edit mode, layout reset) would leave it held.
                    isToggledOn = false
                    reportInput(false)
                }
                invalidate()
                return true
            }
        }
        return false
    }

    /** For a toggle the screen is about to hide: its latch has no later tap to release it. */
    fun clearToggle() {
        if (!isToggledOn) return
        isToggledOn = false
        reportInput(false)
        invalidate()
    }

    private fun reportInput(pressed: Boolean) {
        when {
            node.isToggle && node.buttonCode == TouchControlManager.GP_BTN_RIGHT_THUMB -> StrafeInput.setLatched(pressed)
            node.keyCode >= 0 -> NativeBridge.onKeyEvent(node.keyCode, if (pressed) 1 else 0, 0)
            node.isAxisTrigger -> NativeBridge.onGamepadAxis(node.buttonCode, if (pressed) 1f else -1f)
            else -> NativeBridge.onGamepadButton(node.buttonCode, pressed)
        }
    }
}
