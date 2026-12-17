package com.skarm.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.core.graphics.ColorUtils

/**
 * The brand glyph (res/raw/brand_logo.svg, four pieces) drawn by hand: it assembles in, loops as a wave while something
 * loads, and lifts away. Same motion rules on both apps: 80 ms stagger, expo-out, 94% to 100%, one flash, no bounce or glow.
 */
class BrandLogoView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private class Piece(val outline: Path, val fill: Path) {
        var alpha = 1f
        var drop = 0f
        var scale = 1f
    }

    private val pieces: List<Piece> = parse(context)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OUTLINE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FILL }
    private var flash = 0f
    private val running = ArrayList<Animator>()
    private var looping = false

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val d = resources.displayMetrics.density
        setMeasuredDimension(
            resolveSize((DEFAULT_WIDTH_DP * d).toInt(), widthSpec),
            resolveSize((DEFAULT_WIDTH_DP * BOX_H / BOX_W * d).toInt(), heightSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val k = minOf(width / BOX_W, height / BOX_H)
        val ox = (width - BOX_W * k) / 2
        val oy = (height - BOX_H * k) / 2
        fillPaint.color = ColorUtils.blendARGB(FILL, FLASH, flash)
        for (p in pieces) {
            if (p.alpha <= 0f) continue
            canvas.save()
            canvas.translate(ox, oy + p.drop * height)
            canvas.scale(k, k)
            // About the glyph's own centre.
            canvas.scale(p.scale, p.scale, BOX_W / 2, BOX_H / 2)
            val a = (p.alpha * 255).toInt()
            outlinePaint.alpha = a
            fillPaint.alpha = a
            canvas.drawPath(p.outline, outlinePaint)
            canvas.drawPath(p.fill, fillPaint)
            canvas.restore()
        }
    }

    /** Pieces drop in one after another, flash once, then [done] runs. */
    fun playIntro(done: (() -> Unit)? = null) {
        stop()
        pieces.forEach { it.alpha = 0f }
        pieces.forEachIndexed { i, p ->
            run(ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ENTER_MS
                startDelay = i * STAGGER_MS
                interpolator = EXPO_OUT
                addUpdateListener {
                    val t = it.animatedValue as Float
                    p.drop = -DROP * (1 - t)
                    p.scale = 0.94f + 0.06f * t
                    p.alpha = minOf(1f, it.animatedFraction * ENTER_MS / FADE_MS)
                    invalidate()
                }
            })
        }
        flash(delay = (pieces.size - 1) * STAGGER_MS + ENTER_MS, done = done)
    }

    /** The wave: each piece dims and returns in turn, forever, until [stop] (or the view is hidden). */
    fun startLoop() {
        looping = true
        pieces.forEach { it.alpha = 1f; it.drop = 0f; it.scale = 1f }
        run(ValueAnimator.ofFloat(0f, 1f).apply {
            duration = LOOP_MS.toLong()
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val ms = it.animatedFraction * LOOP_MS
                pieces.forEachIndexed { i, p ->
                    val t = (((ms - i * 120f) % LOOP_MS) + LOOP_MS) % LOOP_MS / LOOP_MS
                    p.alpha = when {
                        t < 0.25f -> 1f - 0.65f * (t / 0.25f) * (t / 0.25f)
                        t < 0.55f -> 0.35f + 0.65f * (1f - (1f - (t - 0.25f) / 0.3f).let { u -> u * u })
                        else -> 1f
                    }
                }
                invalidate()
            }
        })
    }

    /** One flash, then the pieces lift away and fade from the top; [done] runs when the last is gone. */
    fun playExit(done: (() -> Unit)? = null) {
        stop()
        flash(delay = 0, done = null)
        pieces.forEachIndexed { i, p ->
            run(ValueAnimator.ofFloat(0f, 1f).apply {
                duration = EXIT_MS
                startDelay = FLASH_MS + i * STAGGER_MS
                interpolator = AccelerateInterpolator(1f)
                addUpdateListener {
                    val t = it.animatedValue as Float
                    p.alpha = 1f - t
                    p.drop = -LIFT * t
                    invalidate()
                }
                if (i == pieces.size - 1) addListener(onEnd { done?.invoke() })
            })
        }
    }

    /** Ends every animation and shows the whole glyph. */
    fun stop() {
        looping = false
        for (a in running.toList()) { a.removeAllListeners(); a.cancel() }
        running.clear()
        pieces.forEach { it.alpha = 1f; it.drop = 0f; it.scale = 1f }
        flash = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    // A looping animator on a hidden view would keep ticking on the UI thread under the game.
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible && looping) {
            for (a in running.toList()) { a.removeAllListeners(); a.cancel() }
            running.clear()
        }
    }

    private fun flash(delay: Long, done: (() -> Unit)?) {
        run(ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = FLASH_MS
            startDelay = delay
            interpolator = LinearInterpolator()
            addUpdateListener { flash = it.animatedValue as Float; invalidate() }
            if (done != null) addListener(onEnd { done() })
        })
    }

    private fun run(a: ValueAnimator) {
        running += a
        a.start()
    }

    private fun onEnd(block: () -> Unit) = object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) = block()
    }

    private companion object {
        const val BOX_W = 798f
        const val BOX_H = 1105f
        const val DEFAULT_WIDTH_DP = 90f
        const val STAGGER_MS = 80L
        const val ENTER_MS = 520L
        const val FADE_MS = 300f
        const val FLASH_MS = 160L
        const val EXIT_MS = 300L
        const val LOOP_MS = 1400f
        const val DROP = 0.16f
        const val LIFT = 0.12f
        val OUTLINE = Color.parseColor("#963F6E")
        val FILL = Color.parseColor("#AB4A81")
        val FLASH = Color.parseColor("#FFDBF0")
        val EXPO_OUT = PathInterpolator(0.16f, 1f, 0.3f, 1f)

        private val outlineRe = Regex("""<path fill="(#[0-9A-Fa-f]{6})" d="([^"]+)"""")
        private val pointRe = Regex("""([ML])\s*(-?[\d.]+)[, ](-?[\d.]+)""")

        // Eight polygons: four outlines, then the four fills, in the same piece order.
        fun parse(context: Context): List<Piece> {
            val svg = context.resources.openRawResource(R.raw.brand_logo).bufferedReader().use { it.readText() }
            val paths = outlineRe.findAll(svg).map { m ->
                Path().apply {
                    pointRe.findAll(m.groupValues[2]).forEach { p ->
                        val x = p.groupValues[2].toFloat()
                        val y = p.groupValues[3].toFloat()
                        if (p.groupValues[1] == "M") moveTo(x, y) else lineTo(x, y)
                    }
                    close()
                }
            }.toList()
            return (0 until paths.size / 2).map { Piece(paths[it], paths[it + paths.size / 2]) }
        }
    }
}
