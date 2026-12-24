package com.skarm.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat

/**
 * Puts the running event's animation behind a screen's UI. The screen's own background moves to the window and the
 * animation sits between the two, so it is never above a view. [active] is also what the screen reads to switch its
 * cards to see-through glass; [onChange] runs when that flips. [onPowerSave] runs when Battery Saver turns on or off.
 */
class EventEffects(
    private val activity: Activity,
    private val onPowerSave: () -> Unit = {},
    private val onChange: (Boolean) -> Unit,
) {

    var active = false
        private set
    private var snow: SnowView? = null
    private var kind: EventTheme.Kind? = null
    private val originals = java.util.WeakHashMap<View, Drawable?>()
    private var rootBackground: Drawable? = null
    private var windowBackground: Drawable? = null

    private val powerSave = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
            onPowerSave()
        }
    }
    private var listening = false

    /** Call from onResume: applies a changed event window or switch, then (re)starts the animation and its music. */
    fun resume() {
        if (!listening) {
            listening = true
            ContextCompat.registerReceiver(
                activity, powerSave, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        refresh()
    }

    /** For a change while the screen is up; ignored in the background, where [resume] will catch up. */
    fun refresh() {
        if (!listening) return
        kind = EventTheme.active(activity)
        val want = kind != null && animationsOn()
        if (want != active) {
            if (want) attach() else detach()
            active = want
            onChange(want)
        }
        snow?.resume()
        EventMusic.sync(activity, kind.takeIf { active })
    }

    /** Gives [view] the frosted-glass background while an event runs, else the plain one from [normalRes] (0 for none). */
    fun glass(view: View, radiusDp: Float, normalRes: Int, ripple: Boolean = false, insetDp: Float = 0f, outline: Boolean = true) {
        val snow = snow
        if (!active || snow == null) {
            if (normalRes == KEEP) view.background = originals[view] else view.setBackgroundResource(normalRes)
            return
        }
        if (normalRes == KEEP && !originals.containsKey(view)) originals[view] = view.background
        val glass = GlassDrawable(snow, view, radiusDp, insetDp, outline, kind?.snowCap == true)
        view.background = if (ripple) RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), glass, null) else glass
    }

    private val caps = java.util.WeakHashMap<View, Drawable>()
    private val watched = java.util.WeakHashMap<View, Boolean>()

    /** Settled snow on [view]'s top edge while an event with snow caps runs, else none. Drawn as an overlay, so the view's own foreground stays. */
    fun cap(view: View, radiusDp: Float) {
        caps.remove(view)?.let { view.overlay.remove(it) }
        if (!active || kind?.snowCap != true) return
        val cap = SnowCapDrawable(radiusDp * view.resources.displayMetrics.density, view.resources.displayMetrics.density)
        caps[view] = cap
        cap.setBounds(0, 0, view.width, view.height)
        view.overlay.add(cap)
        if (watched.put(view, true) == null) {
            view.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> caps[v]?.setBounds(0, 0, r - l, b - t) }
        }
    }

    companion object {
        /** For [glass]: put back the background the view had before the glass. */
        const val KEEP = -1
    }

    fun pause() {
        if (listening) activity.unregisterReceiver(powerSave)
        listening = false
        snow?.pause()
        EventMusic.leave()
    }

    private fun animationsOn(): Boolean = !GfxSettings.batterySaver(activity) &&
        Settings.Global.getFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f

    private fun attach() {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val root = content.getChildAt(0) ?: return
        rootBackground = root.background
        windowBackground = activity.window.decorView.background
        activity.window.setBackgroundDrawable(rootBackground)
        root.background = null
        val view = SnowView(activity)
        content.addView(view, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        snow = view
    }

    private fun detach() {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        snow?.let {
            it.pause()
            content.removeView(it)
        }
        snow = null
        content.getChildAt(0)?.background = rootBackground
        activity.window.setBackgroundDrawable(windowBackground)
    }
}
