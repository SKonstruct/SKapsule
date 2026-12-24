package com.skarm.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator

/**
 * The launcher's opening: the glyph on the ground (the system splash shows the same picture), looping while the home
 * screen settles (news in, 1.5 s at most). Then the home screen's own logo, which is what has been looping, flies to its
 * place beside the title, its pieces lock together, the title slides out from behind it and the other controls rise.
 * Once per process; recreation (rotation) skips it.
 */
internal class LauncherSplash(
    private val activity: Activity,
    private val root: ViewGroup,
    private val logo: BrandLogoView,
    private val title: View,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val content = root.getChildAt(0) as ViewGroup
    private val row = logo.parent as ViewGroup
    private val block = row.parent as ViewGroup
    private val blocker = View(activity).apply { isClickable = true }
    private val ground = ColorDrawable(activity.getColor(R.color.brand_splash))
    private val targets: List<View> = (children(content) - block) + (children(block) - row)
    private val originalAlpha = targets.map { it.alpha }
    private var animator: ValueAnimator? = null
    private var time = 0f
    private var ready = false
    private var minimumDone = false
    private var finished = false

    // Every frame, not once: the news card and an update banner move the logo's place while it is still on its way.
    private val place = ViewTreeObserver.OnPreDrawListener {
        pose()
        true
    }

    fun start() {
        played = true
        activity.addContentView(blocker, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.background = ground
        clipping(false)
        targets.forEach { it.alpha = 0f }
        title.alpha = 0f
        logo.startLoop()
        root.viewTreeObserver.addOnPreDrawListener(place)
        handler.postDelayed({ minimumDone = true; reveal() }, MIN_MS)
        handler.postDelayed({ markReady() }, MAX_MS)
    }

    fun markReady() {
        ready = true
        reveal()
    }

    fun cancel() = finish()

    private fun reveal() {
        if (finished || animator != null || !ready || !minimumDone) return
        logo.playDock()
        val density = activity.resources.displayMetrics.density
        targets.sortedBy { top(it) }.forEachIndexed { rank, view ->
            view.translationY = 18 * density
            view.scaleX = 0.94f
            view.scaleY = 0.94f
            view.animate().alpha(restingAlpha(view)).translationY(0f).scaleX(1f).scaleY(1f)
                .setStartDelay(CONTROLS_MS + 60L * rank).setDuration(420).setInterpolator(EXPO_OUT)
                .withEndAction { view.alpha = restingAlpha(view) }.start()
        }
        val total = maxOf(BrandLogoView.DOCK_MS, TITLE_MS + TITLE_SLIDE_MS)
        animator = ValueAnimator.ofFloat(0f, total.toFloat()).apply {
            duration = total
            interpolator = LinearInterpolator()
            addUpdateListener {
                time = it.animatedValue as Float
                if (time >= CONTROLS_MS) removeBlocker()
                root.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finish()
            })
            start()
        }
    }

    private fun pose() {
        if (finished || logo.width == 0) return
        val slot = Rect(0, 0, logo.width, logo.height)
        root.offsetDescendantRectToMyCoords(logo, slot)
        // The activity sets the launch button's alpha whenever its state changes.
        if (time < CONTROLS_MS) targets.forEach { it.alpha = 0f }
        val fly = (time / BrandLogoView.DOCK_FLY_MS).coerceIn(0f, 1f)
        // Up first, then across and down in size, so the way there is a curve.
        logo.translationX = (root.width / 2f - slot.exactCenterX()) * (1 - ACROSS.getInterpolation(fly))
        logo.translationY = (root.height / 2f - slot.exactCenterY()) * (1 - UP.getInterpolation(fly))
        val big = START_WIDTH_DP * activity.resources.displayMetrics.density / logo.width
        val scale = big + (1 - big) * ACROSS.getInterpolation(fly)
        logo.scaleX = scale
        logo.scaleY = scale
        ground.alpha = (255 * (1 - (time - 260) / 380).coerceIn(0f, 1f)).toInt()

        // Out from behind the glyph: nothing of the title is drawn left of the glyph's edge.
        val out = EXPO_OUT.getInterpolation(((time - TITLE_MS) / TITLE_SLIDE_MS).coerceIn(0f, 1f))
        val gap = title.left - logo.right
        val hidden = (title.width + gap) * (1 - out)
        title.alpha = if (time >= TITLE_MS) 1f else 0f
        title.translationX = -hidden
        title.clipBounds = Rect((hidden - gap).toInt().coerceAtLeast(0), 0, title.width, title.height)
    }

    /** Also the way out of every interruption: the logo and the title are in place and whole. */
    private fun finish() {
        if (finished) return
        finished = true
        val revealed = animator != null
        handler.removeCallbacksAndMessages(null)
        root.viewTreeObserver.removeOnPreDrawListener(place)
        animator?.removeAllListeners()
        animator?.cancel()
        logo.stop()
        for (view in listOf(logo, title)) {
            view.alpha = 1f
            view.translationX = 0f
            view.translationY = 0f
            view.scaleX = 1f
            view.scaleY = 1f
        }
        title.clipBounds = null
        content.background = null
        clipping(true)
        removeBlocker()
        if (!revealed) targets.forEach { it.alpha = restingAlpha(it) }
    }

    private fun removeBlocker() {
        (blocker.parent as? ViewGroup)?.removeView(blocker)
    }

    private fun clipping(on: Boolean) {
        for (group in listOf(row, block, content)) {
            group.clipChildren = on
            group.clipToPadding = on
        }
    }

    private fun top(view: View): Int = view.top + if (view.parent === block) block.top else 0

    /** The launch button's alpha belongs to the activity's enabled state. */
    private fun restingAlpha(view: View) =
        if (view.id == R.id.btn_launch) (if (view.isEnabled) 1f else 0.5f) else originalAlpha[targets.indexOf(view)]

    companion object {
        private const val MIN_MS = 900L
        private const val MAX_MS = 1500L
        private const val START_WIDTH_DP = 90
        private const val TITLE_MS = 900L
        private const val TITLE_SLIDE_MS = 600L
        private const val CONTROLS_MS = 1050L
        private val EXPO_OUT = PathInterpolator(0.16f, 1f, 0.3f, 1f)
        private val ACROSS = PathInterpolator(0.65f, 0f, 0.2f, 1f)
        private val UP = PathInterpolator(0.45f, 0f, 0.15f, 1f)
        private var played = false

        private fun children(group: ViewGroup): List<View> = (0 until group.childCount).map { group.getChildAt(it) }

        /** Not while animations are off (the system setting or the battery saver) and not twice in one process. */
        fun shouldPlay(): Boolean = !played && ValueAnimator.areAnimatorsEnabled()
    }
}
