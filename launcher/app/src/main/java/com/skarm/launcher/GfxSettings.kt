package com.skarm.launcher

import android.content.Context
import android.os.PowerManager
import java.io.File
import java.util.Properties

/**
 * FPS counter, sharpening and Sharp HUD, next to the resolution slider (in the touch layout). The pure helpers keep the
 * game surface and input mapping in step with the native pass (cpp/skgfx.c formulas). Set from the launcher (main
 * process) and the in-game panel (`:game`); SharedPreferences is cached per process and one side would overwrite the
 * other with a stale copy, so a small file read fresh and replaced atomically is used instead.
 */
object GfxSettings {
    private const val FILE_NAME = "gfx_settings.properties"
    private const val KEY_FPS = "fps"
    private const val KEY_CURSOR = "cursor"
    private const val KEY_HAPTICS = "haptics"
    private const val KEY_AVOID_EDGES = "avoid_edges"
    private const val KEY_SHARPEN = "sharpen"
    private const val KEY_SHARP_HUD = "hud"
    private const val KEY_SHADER_EFFECTS = "fx"
    private const val KEY_FX_QUALITY = "fx_quality"
    private const val KEY_UNLOCK_LOW_RES = "unlock_low_res"

    const val MAX_SHARPEN = 100

    /** Low, medium, high, ultra: `skgfx_fx_quality` in skgfx.h. */
    const val MAX_FX_QUALITY = 3
    const val DEFAULT_FX_QUALITY = 0

    /** At or above this the scene fills the window, so Sharp HUD has nothing to separate. */
    private const val FULL_SCALE = 0.999f

    fun showFps(context: Context): Boolean = read(context).getProperty(KEY_FPS)?.toBooleanStrictOrNull() ?: true

    fun setShowFps(context: Context, show: Boolean) = write(context, KEY_FPS, show.toString())

    /** On by default: it shows where a tap will land. */
    fun showCursor(context: Context): Boolean = read(context).getProperty(KEY_CURSOR)?.toBooleanStrictOrNull() ?: true

    fun setShowCursor(context: Context, show: Boolean) = write(context, KEY_CURSOR, show.toString())

    /** Keeps the shader effects, the event effects and haptics off, whatever their switches say. */
    fun batterySaver(context: Context): Boolean = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode

    /** Every control at once; each also has its own switch ([com.skarm.launcher.touch.ControlNode.haptics]). */
    fun haptics(context: Context): Boolean = read(context).getProperty(KEY_HAPTICS)?.toBooleanStrictOrNull() ?: true

    fun setHaptics(context: Context, on: Boolean) = write(context, KEY_HAPTICS, on.toString())

    /**
     * In this file, not launcher_prefs: the game process switches it from the editor and the launcher reads it across
     * processes. A value saved in launcher_prefs still counts until this one is written.
     */
    fun avoidEdges(context: Context): Boolean = read(context).getProperty(KEY_AVOID_EDGES)?.toBooleanStrictOrNull()
        ?: context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE).getBoolean("avoid_screen_edges", false)

    fun setAvoidEdges(context: Context, on: Boolean) = write(context, KEY_AVOID_EDGES, on.toString())

    fun sharpenPercent(context: Context): Int = (read(context).getProperty(KEY_SHARPEN)?.toIntOrNull() ?: 0).coerceIn(0, MAX_SHARPEN)

    fun setSharpenPercent(context: Context, percent: Int) = write(context, KEY_SHARPEN, percent.coerceIn(0, MAX_SHARPEN).toString())

    fun sharpHud(context: Context): Boolean = read(context).getProperty(KEY_SHARP_HUD)?.toBooleanStrictOrNull() ?: false

    fun setSharpHud(context: Context, on: Boolean) = write(context, KEY_SHARP_HUD, on.toString())

    /** Off by default and experimental; need OpenGL ES 3 or the depth-texture extensions, else nothing happens. */
    fun shaderEffects(context: Context): Boolean = read(context).getProperty(KEY_SHADER_EFFECTS)?.toBooleanStrictOrNull() ?: false

    fun setShaderEffects(context: Context, on: Boolean) = write(context, KEY_SHADER_EFFECTS, on.toString())

    /** How much the shader effects do; low by default, and each step costs more GPU time. */
    fun fxQuality(context: Context): Int = fxQuality(read(context).getProperty(KEY_FX_QUALITY))

    fun fxQuality(stored: String?): Int = (stored?.toIntOrNull() ?: DEFAULT_FX_QUALITY).coerceIn(0, MAX_FX_QUALITY)

    fun setFxQuality(context: Context, quality: Int) = write(context, KEY_FX_QUALITY, quality.coerceIn(0, MAX_FX_QUALITY).toString())

    /**
     * The slider stops at 60%: below about 578 px of surface height the game's UI does not lay out (unless Sharp HUD keeps
     * the HUD full size). This allows 30%.
     */
    fun unlockLowResolutions(context: Context): Boolean = read(context).getProperty(KEY_UNLOCK_LOW_RES)?.toBooleanStrictOrNull() ?: false

    fun setUnlockLowResolutions(context: Context, on: Boolean) = write(context, KEY_UNLOCK_LOW_RES, on.toString())

    fun sharpHudApplies(scale: Float): Boolean = scale < FULL_SCALE

    /** Offscreen when sharpening, Sharp HUD or the shader effects are on, else into a surface the compositor upscales. */
    fun usesOffscreen(scale: Float, sharpenPercent: Int, sharpHud: Boolean, shaderEffects: Boolean = false): Boolean = sharpenPercent > 0 || (sharpHud && sharpHudApplies(scale)) || shaderEffects

    /**
     * The window's size with Sharp HUD (its own full-size layer), else the scene's. The shader effects never change it
     * (skgfx.h, "the size rule").
     */
    fun gameSize(width: Int, height: Int, scale: Float, sharpHud: Boolean): Pair<Int, Int> = if (sharpHud && sharpHudApplies(scale)) {
        Pair(width, height)
    } else {
        Pair(scaled(width, scale), scaled(height, scale))
    }

    /** As the native pass rounds it: per mille, half up, at least 1. */
    fun scaled(size: Int, scale: Float): Int {
        val perMille = (scale.coerceIn(0.25f, 1f) * 1000f + 0.5f).toInt()
        return ((size.toLong() * perMille + 500) / 1000).toInt().coerceAtLeast(1)
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)

    private fun read(context: Context): Properties = Properties().apply {
        runCatching { file(context).inputStream().use(::load) }
    }

    private fun write(context: Context, key: String, value: String) {
        val properties = read(context).apply { setProperty(key, value) }
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        runCatching {
            tmp.outputStream().use { properties.store(it, null) }
            if (!tmp.renameTo(target)) tmp.delete()
        }
    }
}
