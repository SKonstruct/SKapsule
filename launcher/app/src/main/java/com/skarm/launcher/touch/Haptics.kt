package com.skarm.launcher.touch

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/** Touch-control feedback. Goes through the view, so the system "touch feedback" setting is honoured and no permission is needed. */
object Haptics {
    /** [com.skarm.launcher.GfxSettings.haptics], read once: presses are frequent and the setting is a file. Read when the overlay is built; the launcher sidebar owns the switch. */
    @Volatile var enabled = true

    fun press(view: View) = perform(view, HapticFeedbackConstants.VIRTUAL_KEY)

    fun toggle(view: View, on: Boolean) = perform(
        view,
        when {
            Build.VERSION.SDK_INT >= 34 -> if (on) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF
            else -> HapticFeedbackConstants.VIRTUAL_KEY
        },
    )

    fun engage(view: View) = perform(
        view,
        if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.GESTURE_START else HapticFeedbackConstants.KEYBOARD_TAP,
    )

    fun charged(view: View) = perform(view, HapticFeedbackConstants.LONG_PRESS)

    fun chargeTick(view: View) = perform(view, HapticFeedbackConstants.CLOCK_TICK)

    fun fire(view: View) = perform(
        view,
        if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK,
    )

    private fun perform(view: View, kind: Int) {
        if (enabled) view.performHapticFeedback(kind)
    }
}
