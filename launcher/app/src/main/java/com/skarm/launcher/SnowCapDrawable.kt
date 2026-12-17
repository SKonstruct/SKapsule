package com.skarm.launcher

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable

/** A line of settled snow on a rounded view's top edge: white along the top, fading away down the corners. */
class SnowCapDrawable(private val radius: Float, density: Float) : Drawable() {

    private val path = Path()
    private val box = RectF()
    private val inset = density * 1.1f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }
    private val bandExtra = 2f * density

    override fun onBoundsChange(bounds: Rect) {
        box.set(bounds)
        box.inset(inset, inset)
        val r = minOf(radius, box.height() / 2f)
        path.rewind()
        path.addRoundRect(box, r, r, Path.Direction.CW)
        paint.shader = LinearGradient(0f, box.top, 0f, box.top + r + bandExtra, 0xF2FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
