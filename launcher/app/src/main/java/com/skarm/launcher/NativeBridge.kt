package com.skarm.launcher

import android.view.Surface

object NativeBridge {

    init {
        // gl4es first so libsklauncher's dlopen("libgl4es.so") returns the existing handle; loadLibrary picks the ABI from jniLibs/.
        System.loadLibrary("gl4es")
        System.loadLibrary("sklauncher")
    }

    external fun onSurfaceCreated(surface: Surface)
    external fun onSurfaceChanged(width: Int, height: Int)

    /** cpp/skgfx.c. */
    external fun setGfxConfig(enabled: Boolean, scale: Float, sharpen: Float, hud: Boolean, nativeWidth: Int, nativeHeight: Int)

    /** Turning them on also engages the offscreen path. */
    external fun setGfxFx(on: Boolean)

    /** 0 low to 3 ultra ([GfxSettings.fxQuality]). */
    external fun setGfxFxQuality(quality: Int)

    external fun frameCount(): Long
    external fun onSurfaceDestroyed()

    /**
     * JVM init is async on its own pthread. Empty [cacioDir] or [frenchpressJar] disables it; [binDir] (the xdg-open shim
     * symlink) is prepended to PATH; [credFile] is frenchpress's FRENCHPRESS_CRED_FILE.
     */
    /** Process-wide like the JVM: a recreated GameActivity must neither restart it nor show the overlay over a running game. */
    @Volatile var jvmStarted = false

    @Volatile var renderReady = false

    /** Call before [startJvm]. */
    external fun setWebLogin(user: String, pass: String)

    external fun startJvm(
        jreHome: String,
        classpath: String,
        libPath: String,
        appFiles: String,
        cacioDir: String,
        frenchpressJar: String,
        credFile: String,
        binDir: String,
        screenWidth: Int,
        screenHeight: Int,
        maxHeapMb: Int,
    )

    /**
     * [action] 0 down, 1 move, 2 up; [x],[y] framebuffer pixels (y-down); [button] GLFW (0 left, 1 right, 2 middle).
     */
    external fun onTouchEvent(action: Int, x: Int, y: Int, button: Int)

    /** One notch of the wheel; positive is up. SK reads discrete ticks, not pixels. */
    external fun onScroll(ticks: Int)

    external fun onGamepadConnected(connected: Boolean)

    /** SK treats the pad as connected while this or a physical pad is on, so touch writes survive without a real controller. */
    external fun onVirtualGamepadConnected(connected: Boolean)

    external fun onGamepadButton(index: Int, pressed: Boolean)

    external fun onGamepadAxis(index: Int, value: Float)

    /** A key transition. key = GLFW keycode; action 1=press, 2=repeat, 0=release. */
    external fun onKeyEvent(key: Int, action: Int, mods: Int)

    external fun onCharInput(codepoint: Int)

    // Invoked from native, not Kotlin: the bootstrap jar and frenchpress run in SK's loader and cannot see app classes, so
    // progress and Steam-auth status reach the Activity through native.

    interface BootListener {
        fun onLaunchStatus(message: String)
        fun onRenderReady()

        /** The JVM thread gave up before the game started; [message] says why, for users. */
        fun onBootFailed(message: String)
    }

    @Volatile
    private var bootListener: BootListener? = null

    fun setBootListener(listener: BootListener?) {
        bootListener = listener
    }

    @JvmStatic
    fun onLaunchStatus(message: String) {
        bootListener?.onLaunchStatus(message)
    }

    @JvmStatic
    fun onBootFailed(message: String) {
        bootListener?.onBootFailed(message)
    }

    @JvmStatic
    fun onRenderReady() {
        renderReady = true
        bootListener?.onRenderReady()
    }

    // The bootstrap rewrites the game's place config so it learns when a level is entered or left.

    /** No report yet, or the hook could not be installed: the combat buttons then follow Show Controls alone. */
    const val COMBAT_UNKNOWN = -1
    const val COMBAT_OUT = 0
    const val COMBAT_IN = 1

    @Volatile
    var combatState: Int = COMBAT_UNKNOWN
        private set

    @Volatile
    var combatListener: ((Int) -> Unit)? = null

    @JvmStatic
    fun onCombatState(state: Int) {
        combatState = if (state == COMBAT_IN || state == COMBAT_OUT) state else COMBAT_UNKNOWN
        combatListener?.invoke(combatState)
    }

    // Window-cursor art (RGBA pixels, hotspot) from the bootstrap's GLFW shim goes via native to GameActivity, which draws it
    // if the user switched the cursor on. [rgba] is null when no art is selected.

    interface CursorListener {
        fun onCursorImage(width: Int, height: Int, rgba: ByteArray?, hotX: Int, hotY: Int)
    }

    private class CursorArt(val width: Int, val height: Int, val rgba: ByteArray?, val hotX: Int, val hotY: Int)

    private val cursorLock = Any()
    private var cursorListener: CursorListener? = null
    private var cursorArt: CursorArt? = null

    /** Replayed to a newly attached listener (activity recreated). */
    fun setCursorListener(listener: CursorListener?) {
        val replay = synchronized(cursorLock) {
            cursorListener = listener
            cursorArt
        }
        if (listener != null && replay != null) listener.onCursorImage(replay.width, replay.height, replay.rgba, replay.hotX, replay.hotY)
    }

    @JvmStatic
    fun onCursorImage(width: Int, height: Int, rgba: ByteArray?, hotX: Int, hotY: Int) {
        val listener = synchronized(cursorLock) {
            cursorArt = CursorArt(width, height, rgba, hotX, hotY)
            cursorListener
        }
        listener?.onCursorImage(width, height, rgba, hotX, hotY)
    }

    /** Editor mode: the Swing windows as ARGB pixels, drawn over the game surface. */
    interface AwtFrameListener {
        fun onAwtFrame(width: Int, height: Int, argb: IntArray)
    }

    @Volatile
    var awtFrameListener: AwtFrameListener? = null

    @JvmStatic
    fun onAwtFrame(width: Int, height: Int, argb: IntArray) {
        awtFrameListener?.onAwtFrame(width, height, argb)
    }

    // frenchpress brackets its auth with steamKeepAlive(true/false) (SkBootstrap.nativeSteamKeepAlive -> sklauncher.c). While
    // active, a foreground service keeps :game alive while the user tabs out to approve. Routed through the application
    // Context: the Activity's surface is destroyed during that tab-out.

    @Volatile
    private var appContext: android.content.Context? = null

    fun attachContext(ctx: android.content.Context) {
        appContext = ctx.applicationContext
    }

    @JvmStatic
    fun steamKeepAlive(active: Boolean) {
        val ctx = appContext ?: return
        val intent = android.content.Intent(ctx, SteamAuthService::class.java)
        try {
            if (active) ctx.startForegroundService(intent) else ctx.stopService(intent)
        } catch (t: Throwable) {
            // A denied background start must not crash the login thread; degrade to the kill-prone path.
            android.util.Log.w("NativeBridge", "steamKeepAlive($active) failed", t)
        }
    }

    // frenchpress's login thread shows the challenge via showSignIn (again on rotation) and polls signInCancelled; none of it
    // blocks.

    interface SignInListener {
        fun onShowSignIn(url: String, modules: String)

        /** [kind] is "credentials", "guard-device" or "guard-email"; [detail] is why the last credentials were refused, or the masked email; [retry] marks a refused Guard code. */
        fun onShowSignInForm(kind: String, detail: String?, retry: Boolean)

        fun onHideSignIn()
    }

    private val signInLock = Any()
    private var signInListener: SignInListener? = null
    private var activeSignIn: Pair<String, String>? = null
    private var activeForm: Triple<String, String?, Boolean>? = null

    @Volatile
    private var cancelRequested = false

    // Username/password sign-in state, in memory only; each value is handed over once and dropped.
    @Volatile
    private var passwordRequested = false
    private var pendingCredentials: String? = null
    private var pendingGuardCode: String? = null

    /** Replayed to a newly attached listener (activity recreated). */
    fun setSignInListener(listener: SignInListener?) {
        val (qr, form) = synchronized(signInLock) {
            signInListener = listener
            activeSignIn to activeForm
        }
        if (listener == null) return
        if (form != null) listener.onShowSignInForm(form.first, form.second, form.third)
        else if (qr != null) listener.onShowSignIn(qr.first, qr.second)
    }

    @JvmStatic
    fun showSignIn(url: String, modules: String) {
        val listener = synchronized(signInLock) {
            if (activeSignIn == null) cancelRequested = false
            activeSignIn = url to modules
            // A refresh the login thread sent before it saw the switch must not replace the password form.
            if (passwordRequested) return
            activeForm = null
            signInListener
        }
        listener?.onShowSignIn(url, modules)
    }

    /** Native (login thread) -> a username/password form; anything typed for the last one is dropped. */
    @JvmStatic
    fun showSignInForm(kind: String, detail: String, retry: Boolean) {
        val shown = detail.ifEmpty { null }
        val listener = synchronized(signInLock) {
            if (activeSignIn == null && activeForm == null) cancelRequested = false
            pendingCredentials = null
            pendingGuardCode = null
            activeForm = Triple(kind, shown, retry)
            signInListener
        }
        listener?.onShowSignInForm(kind, shown, retry)
    }

    @JvmStatic
    fun hideSignIn() {
        val listener = synchronized(signInLock) {
            activeSignIn = null
            activeForm = null
            passwordRequested = false
            pendingCredentials = null
            pendingGuardCode = null
            signInListener
        }
        listener?.onHideSignIn()
    }

    @JvmStatic
    fun signInPasswordRequested(): Boolean = passwordRequested

    @JvmStatic
    fun takeSignInCredentials(): String? = synchronized(signInLock) {
        pendingCredentials.also { pendingCredentials = null }
    }

    @JvmStatic
    fun takeSignInGuardCode(): String? = synchronized(signInLock) {
        pendingGuardCode.also { pendingGuardCode = null }
    }

    /** Not a cancel. */
    fun setPasswordSignInRequested(requested: Boolean) {
        synchronized(signInLock) {
            passwordRequested = requested
            pendingCredentials = null
            pendingGuardCode = null
        }
    }

    fun submitSignInCredentials(username: String, password: String) {
        synchronized(signInLock) { pendingCredentials = "${username.filter { it != '\n' && it != '\r' }}\n$password" }
    }

    fun submitSignInGuardCode(code: String) {
        synchronized(signInLock) { pendingGuardCode = code }
    }

    @JvmStatic
    fun signInCancelled(): Boolean = cancelRequested

    fun cancelSignIn() {
        cancelRequested = true
    }
}
