package com.skarm.launcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * A frosted card over [SnowView]: a mostly opaque fill hides the sharp flakes behind it and soft, enlarged copies of
 * the ones under the card are drawn in their place. While the snow runs it asks [owner] to redraw each frame, and stops
 * when the card is no longer drawn.
 */
class GlassDrawable(
    private val snow: SnowView,
    private val owner: View,
    radiusDp: Float,
    private val insetDp: Float = 0f,
    private val outline: Boolean = true,
    private val cap: Boolean = false,
) : Drawable() {

    private val density = owner.resources.displayMetrics.density
    private val radius = radiusDp * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC262626.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x33FFFFFF
    }
    private val capLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }
    private val soft = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 150 }
    private val box = RectF()
    private val clip = Path()
    private val here = IntArray(2)
    private val there = IntArray(2)

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        val inset = insetDp * density
        box.set(bounds.left.toFloat(), bounds.top + inset, bounds.right.toFloat(), bounds.bottom - inset)
        clip.rewind()
        clip.addRoundRect(box, minOf(radius, box.height() / 2f), minOf(radius, box.height() / 2f), Path.Direction.CW)
        // Snow settled on the top edge: white along the top, fading away down the corners.
        val band = minOf(radius, box.height() / 2f) + 2f * density
        capLine.shader = LinearGradient(0f, box.top, 0f, box.top + band, 0xF2FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(clip, fill)
        if (snow.isRunning) {
            owner.getLocationInWindow(here)
            snow.getLocationInWindow(there)
            val dx = (there[0] - here[0]).toFloat()
            val dy = (there[1] - here[1]).toFloat()
            canvas.save()
            canvas.clipPath(clip)
            for (i in 0 until snow.flakeCount) {
                val x = snow.flakeX(i) + dx
                val y = snow.flakeY(i) + dy
                val r = snow.flakeRadius(i) * 4f
                if (x < -r || y < -r || x > box.right + r || y > box.bottom + r) continue
                canvas.drawBitmap(dot, null, tmp.apply { set(x - r, y - r, x + r, y + r) }, soft)
            }
            canvas.restore()
            owner.postInvalidateOnAnimation()
        }
        if (outline) canvas.drawPath(clip, line)
        if (cap) canvas.drawPath(clip, capLine)
    }

    private val tmp = RectF()

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        // One soft white dot, shared: a radial fade from opaque to clear.
        val dot: Bitmap by lazy {
            val size = 48
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = RadialGradient(size / 2f, size / 2f, size / 2f, 0xFFFFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
                }
                Canvas(it).drawCircle(size / 2f, size / 2f, size / 2f, paint)
            }
        }
    }
}
