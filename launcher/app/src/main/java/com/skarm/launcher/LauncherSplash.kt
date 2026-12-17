package com.skarm.launcher

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout

/**
 * The launcher's opening: the glyph on the ground (the system splash shows the same picture), looping while the home
 * screen settles (news in, 1.5 s at most), then it flashes and lifts away as the home controls rise into place.
 * Once per process; recreation (rotation) skips it.
 */
internal class LauncherSplash(private val activity: Activity, content: ViewGroup) {
    private val handler = Handler(Looper.getMainLooper())
    private val overlay = FrameLayout(activity)
    private val logo = BrandLogoView(activity)
    private val targets: List<View> = (0 until content.childCount).map { content.getChildAt(it) }
    private val originalAlpha = targets.map { it.alpha }
    private var ready = false
    private var minimumDone = false
    private var revealed = false

    fun start() {
        played = true
        val density = activity.resources.displayMetrics.density
        overlay.setBackgroundColor(activity.getColor(R.color.brand_splash))
        overlay.isClickable = true
        overlay.addView(logo, FrameLayout.LayoutParams((90 * density).toInt(), (90 * 1105f / 798f * density).toInt(), Gravity.CENTER))
        activity.addContentView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        targets.forEach { it.alpha = 0f }
        logo.startLoop()
        handler.postDelayed({ minimumDone = true; reveal() }, MIN_MS)
        handler.postDelayed({ markReady() }, MAX_MS)
    }

    fun markReady() {
        ready = true
        reveal()
    }

    fun cancel() {
        handler.removeCallbacksAndMessages(null)
        logo.stop()
        if (!revealed) targets.forEachIndexed { i, v -> v.alpha = restingAlpha(v, originalAlpha[i]) }
    }

    private fun reveal() {
        if (revealed || !ready || !minimumDone) return
        revealed = true
        val density = activity.resources.displayMetrics.density
        logo.playExit()
        overlay.animate().alpha(0f).setStartDelay(350).setDuration(300).setInterpolator(AccelerateInterpolator(1f))
            .withEndAction {
                logo.stop()
                (overlay.parent as? ViewGroup)?.removeView(overlay)
            }.start()
        targets.indices.sortedBy { targets[it].top }.forEachIndexed { rank, i ->
            targets[i].apply {
                translationY = 18 * density
                scaleX = 0.94f
                scaleY = 0.94f
                animate().alpha(restingAlpha(this, originalAlpha[i])).translationY(0f).scaleX(1f).scaleY(1f)
                    .setStartDelay(300L + 60L * rank).setDuration(420).setInterpolator(EXPO_OUT).start()
            }
        }
    }

    /** The launch button's alpha belongs to the activity's enabled state. */
    private fun restingAlpha(view: View, recorded: Float) =
        if (view.id == R.id.btn_launch) (if (view.isEnabled) 1f else 0.5f) else recorded

    companion object {
        private const val MIN_MS = 900L
        private const val MAX_MS = 1500L
        private val EXPO_OUT = PathInterpolator(0.16f, 1f, 0.3f, 1f)
        private var played = false

        /** Not under "remove animations" (the animator scale is 0) and not twice in one process. */
        fun shouldPlay(activity: Activity): Boolean =
            !played && Settings.Global.getFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }
}
