package com.skarm.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import androidx.annotation.RequiresApi
import androidx.core.graphics.createBitmap
import androidx.viewpager2.widget.ViewPager2

/** How the news card turns from one event to the next. The same rule and cases as iOS's SKNewsMotion.h, which has no [FADE]. */
enum class NewsMotion {
    /** One wave carries picture and text. */
    WAVE,

    /** They fade: no shaders before Android 13. */
    FADE,

    /** The plain slide, to spare the battery. */
    SLIDE,

    /** At once; only a finger still slides the pages. */
    STILL;

    /** Pages stay where they are and change in place. */
    val inPlace get() = this == WAVE || this == FADE

    companion object {
        fun of(animations: Boolean, batterySaver: Boolean, shaders: Boolean): NewsMotion = when {
            !animations -> STILL
            batterySaver -> SLIDE
            shaders -> WAVE
            else -> FADE
        }

        // Not ValueAnimator.areAnimatorsEnabled(): battery saver turns that off too.
        fun now(context: Context): NewsMotion = of(
            animations = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f,
            batterySaver = GfxSettings.batterySaver(context),
            shaders = Build.VERSION.SDK_INT >= 33,
        )
    }
}

/**
 * The picture behind the news card's pages, which carry only the text. Both follow the pager's position and nothing else, so
 * the timer and a finger play the same change. The wave is SKradle's (its `eventart.frag`): it pushes the old event ahead of
 * it and lets the new one settle behind it. An event without a picture leaves the card's ground.
 */
class NewsArtView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs), ViewPager2.PageTransformer {

    /** Chosen while the card rests and kept until it rests again. */
    private var motion = NewsMotion.now(context)

    private val pictures = HashMap<String, Bitmap>()
    private var before: String? = null
    private var after: String? = null
    private var progress = 0f

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val crop = Matrix()
    private val wave = if (Build.VERSION.SDK_INT >= 33) Wave() else null

    /** The pictures of the page on the left and the one after it, and how far the pager is between them (0 until 1). */
    fun place(before: String?, after: String?, progress: Float) {
        if (this.progress == 0f || progress == 0f) motion = NewsMotion.now(context)
        this.before = before
        this.after = after
        this.progress = progress
        invalidate()
    }

    fun setPicture(url: String, bitmap: Bitmap?) {
        pictures[url] = bitmap ?: return
        if (progress == 0f && url == before) {
            alpha = 0f
            animate().alpha(1f).setDuration(300)
        }
        invalidate()
    }

    /** The pages' part of the change. */
    override fun transformPage(page: View, position: Float) {
        val moving = position > -1f && position < 1f && position != 0f
        val arriving = position > 0f
        val at = if (arriving) 1f - position else -position
        page.translationX = if (moving && motion.inPlace) -position * page.width else 0f
        page.alpha = if (moving && motion == NewsMotion.FADE) shown(at, arriving) else 1f
        if (Build.VERSION.SDK_INT >= 33 && wave != null) {
            page.setRenderEffect(if (moving && motion == NewsMotion.WAVE) wave.text(page, at, arriving) else null)
        }
    }

    /** One text is gone before the other comes: two at once cannot be read. */
    private fun shown(at: Float, arriving: Boolean) = if (arriving) (at * 2f - 1f).coerceAtLeast(0f) else (1f - at * 2f).coerceAtLeast(0f)

    override fun onDraw(canvas: Canvas) {
        val old = pictures[before]
        val new = pictures[after]
        when {
            progress == 0f -> draw(canvas, old)

            motion == NewsMotion.WAVE && Build.VERSION.SDK_INT >= 33 && wave != null && canvas.isHardwareAccelerated ->
                wave.draw(canvas, old, new)

            motion.inPlace -> {
                // Under a picture that covers it, the old one stays whole, or the card would show through halfway.
                draw(canvas, old, alpha = if (new == null) 1f - progress else 1f)
                draw(canvas, new, alpha = progress)
            }

            else -> {
                draw(canvas, old, left = -progress * width)
                draw(canvas, new, left = (1f - progress) * width)
            }
        }
    }

    private fun draw(canvas: Canvas, bitmap: Bitmap?, left: Float = 0f, alpha: Float = 1f) {
        if (bitmap == null) return
        val scale = maxOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        crop.setScale(scale, scale)
        crop.postTranslate((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f)
        paint.alpha = (alpha * 255).toInt()
        canvas.save()
        canvas.translate(left, 0f)
        canvas.clipRect(0, 0, width, height)
        canvas.drawBitmap(bitmap, crop, paint)
        canvas.restore()
    }

    @RequiresApi(33)
    private inner class Wave {
        private val shader = RuntimeShader(FRONT + PICTURES)
        private val words = RuntimeShader(FRONT + TEXT)
        private val paint = Paint().also { it.shader = shader }
        private val none = createBitmap(1, 1)

        fun draw(canvas: Canvas, old: Bitmap?, new: Bitmap?) {
            bind("before", old ?: none)
            bind("after", new ?: none)
            shader.setFloatUniform("size", width.toFloat(), height.toFloat())
            shader.setFloatUniform("progress", progress)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }

        private fun bind(name: String, bitmap: Bitmap) {
            val picture = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            picture.filterMode = BitmapShader.FILTER_MODE_LINEAR
            shader.setInputShader(name, picture)
            shader.setFloatUniform("${name}Size", bitmap.width.toFloat(), bitmap.height.toFloat())
        }

        fun text(page: View, at: Float, arriving: Boolean): RenderEffect {
            words.setFloatUniform("size", page.width.toFloat(), page.height.toFloat())
            words.setFloatUniform("progress", at)
            words.setFloatUniform("arriving", if (arriving) 1f else 0f)
            return RenderEffect.createRuntimeShaderEffect(words, "page")
        }
    }

    private companion object {
        // Keep the three in step with iOS's SKNewsArt.m. At progress 0 and 1 they leave picture and text as they are.
        const val FRONT = """
            uniform float2 size;
            uniform float progress;

            const float TAU = 6.28318530718;
            const float SOFT = 0.34;
            const float SWING = 0.10;
            const float2 PUSH = float2(0.16, 0.0);

            float passedAt(float2 uv) {
                float swing = 0.065 * sin(TAU * (uv.y * 0.80 + progress * 0.70))
                    + 0.035 * sin(TAU * (uv.y * 1.90 - progress * 1.10));
                float front = mix(-SOFT - SWING, 1.0 + SWING, progress);
                return 1.0 - smoothstep(front, front + SOFT, 1.0 - uv.x + swing);
            }

            float crestAt(float passed) { return 4.0 * passed * (1.0 - passed); }

            float2 rippleAt(float2 uv, float crest) {
                return float2(0.0, 0.018 * crest * sin(TAU * (uv.x * 1.5 + uv.y + progress)));
            }
        """

        const val PICTURES = """
            uniform shader before;
            uniform shader after;
            uniform float2 beforeSize;
            uniform float2 afterSize;

            float2 cover(float2 uv, float2 picture, float zoom) {
                float box = size.x / size.y;
                float ratio = picture.x / picture.y;
                float2 part = box > ratio ? float2(1.0, ratio / box) : float2(box / ratio, 1.0);
                return clamp((uv - 0.5) * part / zoom + 0.5, 0.002, 0.998) * picture;
            }

            half4 main(float2 at) {
                float2 uv = at / size;
                float passed = passedAt(uv);
                float crest = crestAt(passed);
                float2 ripple = rippleAt(uv, crest);
                half4 old = before.eval(cover(uv + PUSH * passed + ripple, beforeSize, 1.0 + 0.06 * passed));
                half4 fresh = after.eval(cover(uv - PUSH * (1.0 - passed) + ripple, afterSize, 1.0 + 0.12 * (1.0 - passed)));
                half4 c = mix(old, fresh, half(passed));
                c.rgb += c.a * half(0.10 * crest) * (1.0 - c.rgb);
                return c;
            }
        """

        // The old text is gone where the crest is highest and the new one comes after it.
        const val TEXT = """
            uniform shader page;
            uniform float arriving;

            half4 main(float2 at) {
                float2 uv = at / size;
                float passed = passedAt(uv);
                float2 ripple = rippleAt(uv, crestAt(passed));
                float2 from = arriving > 0.5 ? uv - PUSH * (1.0 - passed) : uv + PUSH * passed;
                float shown = arriving > 0.5 ? smoothstep(0.5, 1.0, passed) : 1.0 - smoothstep(0.0, 0.5, passed);
                return page.eval((from + ripple) * size) * half(shown);
            }
        """
    }
}
