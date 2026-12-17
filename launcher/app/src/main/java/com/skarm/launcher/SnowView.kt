package com.skarm.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Choreographer
import android.view.Surface
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Falling snow behind the UI. Flakes fall along the phone's gravity (tilt the phone and the snow slides with it), wrap
 * round the screen edges and are drawn in three batched `drawPoints` calls, so a frame allocates nothing. It only runs
 * between [resume] and [pause], while attached and visible.
 */
class SnowView(context: Context) : View(context), SensorEventListener {

    private val density = resources.displayMetrics.density
    private val count = 90
    private val px = FloatArray(count)
    private val py = FloatArray(count)
    private val vx = FloatArray(count)
    private val vy = FloatArray(count)
    private val speed = FloatArray(count)
    private val phase = FloatArray(count)
    private val points = Array(BUCKETS) { FloatArray(count / BUCKETS * 2 + 2) }
    private val paints = Array(BUCKETS) { b ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            alpha = 110 + b * 55
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (1.6f + b * 1.1f) * density
        }
    }

    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gravitySensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelerometer: Sensor? = gravitySensor ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Gravity in screen axes, as a fraction of 1 g (x right, y down).
    private var gx = 0f
    private var gy = 1f
    private var wanted = false
    private var running = false
    private var lastNanos = 0L
    private var clock = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        for (i in 0 until count) {
            speed[i] = (0.8f + Random.nextFloat() * 0.4f) * (38f + (i % BUCKETS) * 26f) * density
            phase[i] = Random.nextFloat() * 6.2832f
        }
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            step(frameTimeNanos)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    val flakeCount get() = count
    val isRunning get() = running
    fun flakeX(i: Int) = px[i]
    fun flakeY(i: Int) = py[i]
    fun flakeRadius(i: Int) = paints[i % BUCKETS].strokeWidth / 2

    fun resume() {
        wanted = true
        update()
    }

    fun pause() {
        wanted = false
        update()
    }

    private fun update() {
        val should = wanted && isAttachedToWindow && windowVisibility == VISIBLE && width > 0
        if (should == running) return
        running = should
        if (should) {
            lastNanos = 0L
            accelerometer?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            Choreographer.getInstance().postFrameCallback(frame)
        } else {
            sensors.unregisterListener(this)
            Choreographer.getInstance().removeFrameCallback(frame)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        update()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        update()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        update()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        for (i in 0 until count) {
            px[i] = Random.nextFloat() * w
            py[i] = Random.nextFloat() * h
        }
        update()
    }

    override fun onSensorChanged(event: SensorEvent) {
        // The sensors report the reaction to gravity (up when the phone stands upright), in the device's axes.
        val rx = event.values[0] / SensorManager.GRAVITY_EARTH
        val ry = event.values[1] / SensorManager.GRAVITY_EARTH
        val (dx, dy) = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> ry to rx
            Surface.ROTATION_180 -> rx to -ry
            Surface.ROTATION_270 -> -ry to -rx
            else -> -rx to ry
        }
        val k = if (gravitySensor != null) 0.5f else 0.15f
        gx += (dx - gx) * k
        gy += (dy - gy) * k
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun step(nanos: Long) {
        val dt = if (lastNanos == 0L) 0f else min((nanos - lastNanos) / 1e9f, 0.05f)
        lastNanos = nanos
        clock += dt
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f) return

        // Lying flat leaves almost no gravity in the screen's plane; the snow then still drifts down.
        val m = hypot(gx, gy)
        val dirX = gx
        val dirY = gy + max(0f, 0.3f - m)
        val sway = 14f * density
        val follow = min(1f, dt * 3f)
        lengths.fill(0)
        for (i in 0 until count) {
            val s = speed[i]
            vx[i] += (dirX * s - vx[i]) * follow
            vy[i] += (dirY * s - vy[i]) * follow
            val wobble = sin(clock * 1.3f + phase[i]) * sway
            px[i] += (vx[i] - dirY * wobble) * dt
            py[i] += (vy[i] + dirX * wobble) * dt
            if (px[i] < -8f) px[i] += w + 16f else if (px[i] > w + 8f) px[i] -= w + 16f
            if (py[i] < -8f) py[i] += h + 16f else if (py[i] > h + 8f) py[i] -= h + 16f
            val b = i % BUCKETS
            val out = points[b]
            out[lengths[b]++] = px[i]
            out[lengths[b]++] = py[i]
        }
    }

    private val lengths = IntArray(BUCKETS)

    override fun onDraw(canvas: Canvas) {
        for (b in 0 until BUCKETS) canvas.drawPoints(points[b], 0, lengths[b], paints[b])
    }

    private companion object {
        const val BUCKETS = 3
    }
}
