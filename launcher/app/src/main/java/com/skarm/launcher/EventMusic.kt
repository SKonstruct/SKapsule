package com.skarm.launcher

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * The running event's own music, looped behind the launcher from the moment its effects start until the game draws its
 * first frame. The launcher and the game screen are two processes, so the launcher hands over [startedAt] and [join]
 * carries on from the same second. Main thread only.
 */
object EventMusic {
    private const val TAG = "EventMusic"
    private const val PREFS_NAME = "launcher_prefs"
    private const val KEY_VOLUME = "event_music_volume"
    private const val DEFAULT_VOLUME = 50
    private const val FADE_IN_MS = 2500L
    private const val FADE_OUT_MS = 1500L
    /** Between two screens of the app, or the launcher and the game. */
    private const val SWITCH_MS = 700L
    private const val STEP_MS = 40L

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var ready = false
    private var ending = false
    private var level = 0f
    private var target = 0f
    private var release: (() -> Unit)? = null

    fun volume(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_VOLUME, DEFAULT_VOLUME)

    fun setVolume(context: Context, percent: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putInt(KEY_VOLUME, percent).apply()
        if (percent == 0) return stop()
        target = gain(percent)
        if (player != null && !ending) fade(200)
    }

    /** Loudness is heard roughly as the square of the amplitude's percentage. */
    private fun gain(percent: Int) = (percent / 100f) * (percent / 100f)

    /** Call when a launcher screen comes up: plays [kind]'s music, or fades out when it has none. */
    fun sync(context: Context, kind: EventTheme.Kind?) {
        val percent = volume(context)
        if (kind == null || percent == 0) return stop()
        target = gain(percent)
        if (player != null && !ending) return comeBack()
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // Never over the player's own music.
        if (player == null && audio.isMusicActive) return
        open(context, kind, 0, FADE_IN_MS)
    }

    /** When the music began, for [join]; 0 while it is not playing. */
    fun startedAt(): Long = player?.takeIf { ready && !ending }?.let { SystemClock.elapsedRealtime() - it.currentPosition } ?: 0

    /** The game process takes over what the launcher was playing. */
    fun join(context: Context, kind: EventTheme.Kind, startedAt: Long, percent: Int) {
        if (startedAt == 0L || percent == 0) return
        target = gain(percent)
        if (player != null) comeBack() else open(context, kind, startedAt, SWITCH_MS)
    }

    /** The screen went away. Another one of the app usually follows and calls [sync] or [comeBack] at once. */
    fun leave() {
        handler.removeCallbacks(pause)
        if (player != null && !ending) handler.postDelayed(pause, SWITCH_MS)
    }

    fun comeBack() {
        handler.removeCallbacks(pause)
        val player = player ?: return
        if (ending || !ready) return
        if (!player.isPlaying) player.start()
        fade(SWITCH_MS)
    }

    fun stop() {
        handler.removeCallbacks(pause)
        if (player == null || ending) return
        ending = true
        target = 0f
        if (ready) fade(FADE_OUT_MS) else close()
    }

    private val pause = Runnable {
        val keep = target
        target = 0f
        fade(SWITCH_MS)
        target = keep
    }

    private fun open(context: Context, kind: EventTheme.Kind, startedAt: Long, fadeMs: Long) {
        close()
        val app = context.applicationContext
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val next = MediaPlayer()
        player = next
        try {
            app.resources.openRawResourceFd(kind.music).use { next.setDataSource(it) }
            next.setAudioAttributes(attributes)
            next.isLooping = true
            next.setVolume(0f, 0f)
            next.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "player error $what/$extra")
                close()
                true
            }
            next.setOnPreparedListener {
                if (player !== next) return@setOnPreparedListener
                ready = true
                if (!takeFocus(app, attributes)) return@setOnPreparedListener close()
                if (startedAt > 0) next.seekTo(((SystemClock.elapsedRealtime() - startedAt) % next.duration).toInt())
                next.start()
                fade(fadeMs)
            }
            next.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "cannot play the event music", e)
            close()
        }
    }

    private fun takeFocus(context: Context, attributes: AudioAttributes): Boolean {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change -> if (change < 0) stop() }, handler).build()
        release = { audio.abandonAudioFocusRequest(request) }
        return audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /** By hand: animators do nothing while the system's animations are off. At silence the player pauses, or closes when it is [ending]. */
    private fun fade(ms: Long) {
        handler.removeCallbacksAndMessages(FADE)
        val from = level
        val to = target
        val begin = SystemClock.uptimeMillis()
        val step = object : Runnable {
            override fun run() {
                val t = ((SystemClock.uptimeMillis() - begin) / ms.toFloat()).coerceAtMost(1f)
                level = from + (to - from) * t
                player?.setVolume(level, level)
                when {
                    t < 1f -> handler.postAtTime(this, FADE, SystemClock.uptimeMillis() + STEP_MS)
                    ending -> close()
                    to == 0f -> player?.pause()
                }
            }
        }
        step.run()
    }

    private val FADE = Any()

    private fun close() {
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        release?.invoke()
        release = null
        ready = false
        ending = false
        level = 0f
    }
}
