package com.skarm.launcher

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.hardware.input.InputManager
import android.net.LocalServerSocket
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.Log
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.ceil
import kotlin.math.floor
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import com.skarm.launcher.databinding.ActivityGameBinding
import com.skarm.launcher.touch.TouchControlManager
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * In-game host. Owns the SurfaceView that the EGL/GLES2 context will be
 * created on. Hosts SK via the embedded JRE 25; rendering is routed through
 * libgl4es.so. Single visible UI element is a small "Exit" button.
 */
open class GameActivity :
    AppCompatActivity(),
    SurfaceHolder.Callback,
    NativeBridge.BootListener,
    NativeBridge.SignInListener,
    NativeBridge.CursorListener {

    private lateinit var binding: ActivityGameBinding
    private lateinit var surface: SurfaceView
    private var jvmKicked = false
    private lateinit var loginMode: LauncherActivity.LoginMode
    private var webUser: String = ""
    private var webPass: String = ""
    private var loginHost: String = ""
    private var dismissing = false

    /**
     * True for the first Steam sign-in (GameSignInActivity): the QR is shown in portrait, and the
     * screen turns landscape once the sign-in is over and the game is about to start.
     */
    protected open fun startsInPortrait() = false
    private var portraitPhase = false
    private var signInDialog: AlertDialog? = null
    private var signInImage: ImageView? = null
    private var signInUrl: String = ""

    /** The username/password form that takes the QR dialog's place; [kind] says which one it is. */
    private class SignInForm(
        val kind: String,
        val message: TextView,
        val username: EditText?,
        val password: EditText?,
        val code: EditText?,
    )

    private var signInForm: SignInForm? = null

    /** The brand dark look of the sign-in dialogs (themes.xml), the same whatever the system theme. */
    private val signInTheme by lazy { ContextThemeWrapper(this, R.style.ThemeOverlay_SKapsule_SignIn) }
    private var signInUsernameText = ""

    // Boot failure handling. The overlay is dismissed only by SK's first frame, so a game that
    // never starts used to leave it on the last status forever ("Starting Java runtime",
    // "Validating 75%"). Either native reports the failure, or no status change for
    // BOOT_STALL_MS does.
    private var bootFailed = false
    private var bootDialog: AlertDialog? = null
    private val bootHandler = Handler(Looper.getMainLooper())
    private val bootWatchdog = Runnable {
        if (binding.bootOverlay.visibility != View.VISIBLE || dismissing || bootFailed) return@Runnable
        // The Steam sign-in QR can legitimately sit unanswered.
        if (signInDialog != null) kickBootWatchdog() else failBoot(getString(R.string.boot_timeout), stalled = true)
    }
    private val memoryLogger = object : Runnable {
        override fun run() {
            LogExporter.logMemory(this@GameActivity)
            bootHandler.postDelayed(this, MEMORY_LOG_INTERVAL_MS)
        }
    }

    // xdg-open shim: PATH dir handed to the JVM, and the socket SK's link clicks
    // are relayed over. See setupUrlOpener().
    private var binDir: String = ""
    private var urlServer: LocalServerSocket? = null

    // Tap-to-confirm for opening links: the first tap of a URL only shows a
    // prompt; a second tap of the same URL within the window actually opens it,
    // so an accidental tap (esp. once on-screen controls exist) can't yank the
    // user out to the browser. See openUrl()/shouldOpenNow().
    private var pendingUrl: String? = null
    private var pendingAtMs: Long = 0L

    // Render-scale (resolution slider) state. The framebuffer is decoupled from the
    // SurfaceView via holder.setFixedSize; the compositor upscales the smaller buffer
    // so the HUD/UI grows. fullSurface* is the native (unscaled) surface size, captured
    // from the first surfaceChanged before any fixed size is applied; currentBuffer* is
    // the size the buffer is actually running at (== the values pushed to native).
    private var renderScale = 1.0f
    private var fullSurfaceWidth = 0
    private var fullSurfaceHeight = 0
    private var currentBufferWidth = 0
    private var currentBufferHeight = 0
    private var fixedSizeApplied = false

    // Graphics settings (GfxSettings), kept in step with the native pass (cpp/skgfx.c). When the
    // offscreen path is on the surface stays native-sized and the pass does the scaling.
    private var sharpenPercent = 0
    private var sharpHud = false
    private var shaderEffects = false
    private var offscreenPath = false

    // FPS counter: the swap hook counts frames, this reads the count twice a second.
    private var fpsLastCount = 0L
    private var fpsLastMs = 0L
    private val fpsTicker = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val frames = NativeBridge.frameCount()
            if (fpsLastMs != 0L && now > fpsLastMs) {
                val fps = ((frames - fpsLastCount) * 1000.0 / (now - fpsLastMs)).roundToInt()
                binding.fpsCounter.text = getString(R.string.gfx_fps, fps)
            }
            fpsLastCount = frames
            fpsLastMs = now
            bootHandler.postDelayed(this, FPS_WINDOW_MS)
        }
    }

    // Drag-to-reposition for the chrome buttons (gear/keyboard), active only while
    // the touch overlay is in Edit Layout mode. A press that stays put is treated as
    // a normal tap; a press that moves past the slop repositions and persists.
    private val chromeDragListener = object : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0f
        private var startY = 0f
        private var moved = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = v.x
                    startY = v.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > CHROME_DRAG_SLOP || abs(dy) > CHROME_DRAG_SLOP)) moved = true
                    if (moved) {
                        val parent = v.parent as View
                        v.x = (startX + dx).coerceIn(0f, (parent.width - v.width).toFloat())
                        v.y = (startY + dy).coerceIn(0f, (parent.height - v.height).toFloat())
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        saveChromePosition(v)
                    } else {
                        // Below the slop: it was a tap, so run the button's action.
                        when (v.id) {
                            binding.btnEditLayout.id -> binding.touchOverlay.toggleEditMode()
                            binding.btnKeyboard.id -> toggleSoftKeyboard()
                            binding.btnToggleButtons.id ->
                                refreshButtonsToggleIcon(binding.touchOverlay.toggleButtonsVisible())
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> if (moved) saveChromePosition(v)
            }
            return true
        }
    }

    private lateinit var inputManager: InputManager
    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshGamepadPresence()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshGamepadPresence()
        override fun onInputDeviceChanged(deviceId: Int) = refreshGamepadPresence()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        enableImmersiveMode()

        binding = ActivityGameBinding.inflate(layoutInflater)
        setContentView(binding.root)

        surface = binding.gameSurface

        // Recreated over a running game: SK's first frame has already happened and will not be
        // announced again, so the overlay would otherwise stay up for good.
        if (NativeBridge.renderReady) {
            binding.bootOverlay.visibility = View.GONE
            dismissing = true
        }

        applyAvoidEdges()

        surface.holder.addCallback(this)
        wireTouchInput()

        // Receive boot-phase status (getdown progress, Steam auth) routed from the
        // JVM via native. The overlay is visible by default (covers the black gap)
        // and shows "Starting Java runtime…" until the first status arrives.
        NativeBridge.setBootListener(this)
        NativeBridge.setCursorListener(this)
        // The Steam sign-in QR routes here too; frenchpress polls for Cancel while it shows.
        NativeBridge.setSignInListener(this)

        inputManager = getSystemService(INPUT_SERVICE) as InputManager
        inputManager.registerInputDeviceListener(deviceListener, null)
        refreshGamepadPresence()

        binding.btnKeyboard.setOnClickListener { toggleSoftKeyboard() }
        binding.btnEditLayout.setOnClickListener { binding.touchOverlay.toggleEditMode() }

        // Layout presets and export/import, from the in-game editor too. Created here, not
        // lazily: the file pickers register with this Activity's result registry, which only
        // accepts registrations before STARTED. Presets live in a file both processes read fresh.
        val layoutLibrary = LayoutLibraryController(this, binding.touchOverlay)
        binding.touchOverlay.layoutLibraryRequestListener = { layoutLibrary.show() }

        // Resolution slider: apply the persisted scale on launch, and re-apply live.
        renderScale = binding.touchOverlay.currentRenderScale()
        binding.touchOverlay.renderScaleChangeListener = { scale ->
            renderScale = scale
            applyRenderScale()
        }
        sharpenPercent = GfxSettings.sharpenPercent(this)
        sharpHud = GfxSettings.sharpHud(this)
        shaderEffects = GfxSettings.shaderEffects(this)
        binding.touchOverlay.gfxChangeListener = {
            sharpenPercent = GfxSettings.sharpenPercent(this)
            sharpHud = GfxSettings.sharpHud(this)
            shaderEffects = GfxSettings.shaderEffects(this)
            applyRenderScale()
        }
        binding.touchOverlay.fpsChangeListener = { show -> setFpsVisible(show) }
        binding.touchOverlay.cursorChangeListener = { refreshCursorVisible() }
        binding.touchOverlay.avoidEdgesChangeListener = { applyAvoidEdges() }
        setFpsVisible(GfxSettings.showFps(this))
        binding.root.doOnLayout { positionFpsCounter() }
        surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionFpsCounter() }

        // Let the gear/keyboard buttons be dragged while Edit Layout mode is active.
        migrateChromeLayoutOnce()
        binding.touchOverlay.editModeChangeListener = { editing -> setChromeEditMode(editing) }
        // The editor switch and the eye button drive the same setting, so each has to
        // follow the other.
        binding.touchOverlay.buttonsVisibleChangeListener = { visible ->
            refreshButtonsToggleIcon(visible)
        }
        binding.touchOverlay.controlsEnabledChangeListener = { enabled ->
            setChromeControlsVisible(enabled)
            refreshControlsToggleIcon(binding.touchOverlay.controlsEnabled)
        }
        setChromeControlsVisible(binding.touchOverlay.controlsEnabled)
        binding.btnToggleControls.setOnClickListener {
            refreshControlsToggleIcon(binding.touchOverlay.toggleControlsEnabled())
        }
        refreshControlsToggleIcon(binding.touchOverlay.controlsEnabled)
        binding.btnToggleButtons.setOnClickListener {
            refreshButtonsToggleIcon(binding.touchOverlay.toggleButtonsVisible())
        }
        refreshButtonsToggleIcon(binding.touchOverlay.buttonsVisible)
        binding.root.doOnLayout { applyChromePositions() }

        binding.touchOverlay.opacityChangeListener = { opacity ->
            val minOpacity = 0.2f
            val finalOpacity = Math.max(opacity, minOpacity)
            binding.btnKeyboard.alpha = finalOpacity
            binding.btnEditLayout.alpha = finalOpacity
            binding.btnToggleButtons.alpha = finalOpacity
            binding.btnToggleControls.alpha = finalOpacity
        }

        // Initially trigger the opacity listener to set the correct starting opacity
        binding.touchOverlay.opacityChangeListener?.invoke(
            com.skarm.launcher.touch.TouchControlManager.loadLayout(this).globalOpacity,
        )

        // Make SK's News/wiki/forum links open the system browser. Done before
        // startJvm (in surfaceChanged) so binDir is ready to thread into PATH.
        binDir = setupUrlOpener()

        // Android Back must go through the exit-confirm dialog, not silently finish
        // the activity (which would strand the JVM + audio in the :game process).
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = confirmExit()
            },
        )

        portraitPhase = startsInPortrait()
        loginMode = runCatching {
            LauncherActivity.LoginMode.valueOf(
                intent.getStringExtra(LauncherActivity.EXTRA_LOGIN_MODE).orEmpty(),
            )
        }.getOrDefault(LauncherActivity.LoginMode.Web)
        webUser = intent.getStringExtra(LauncherActivity.EXTRA_WEB_USER).orEmpty()
        webPass = intent.getStringExtra(LauncherActivity.EXTRA_WEB_PASS).orEmpty()
        loginHost = intent.getStringExtra(LauncherActivity.EXTRA_LOGIN_HOST).orEmpty()
    }

    /**
     * Re-assert immersive mode on coming back into focus.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveMode()
            applyChromePositions()
        }
    }

    /**
     * Hides the status + navigation bars until a swipe shows them temporarily.
     */
    private fun enableImmersiveMode() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    /**
     * Routes touches on the game surface to the native input queue as plain
     * mouse events (UI/cursor navigation; gameplay movement is the gamepad's
     * job). Only the primary pointer is tracked — SK's UI is a single cursor.
     * MotionEvent coords are in the SurfaceView's pixel space; when the resolution
     * slider shrinks the framebuffer (holder.setFixedSize) that no longer equals the
     * buffer, so scale view pixels to buffer pixels before pushing.
     */
    private fun wireTouchInput() {
        // The overlay claims every gesture so that each finger can be routed to the
        // control it landed on, and forwards the pointer that hit no control back here
        // as the game cursor. Nothing is left for a SurfaceView touch listener to see.
        binding.touchOverlay.cursorTouchListener = ::pushCursorTouch
    }

    /**
     * Pushes one cursor event. Coordinates arrive in the overlay's space; the SurfaceView
     * can be inset from it ("Avoid screen edges" sets margins on the surface only), and
     * the framebuffer can be smaller than the view (the resolution slider calls
     * holder.setFixedSize), so translate then scale before pushing.
     */
    private fun pushCursorTouch(action: Int, overlayX: Float, overlayY: Float, button: Int) {
        placeCursor(overlayX, overlayY)
        val viewX = overlayX - surface.left
        val viewY = overlayY - surface.top
        val (gameWidth, gameHeight) = gameSize()
        val sx = if (surface.width > 0 && gameWidth > 0) gameWidth.toFloat() / surface.width else 1f
        val sy = if (surface.height > 0 && gameHeight > 0) gameHeight.toFloat() / surface.height else 1f
        val x = (viewX * sx).toInt()
        val y = (viewY * sy).toInt()
        when (action) {
            MotionEvent.ACTION_DOWN -> NativeBridge.onTouchEvent(TOUCH_DOWN, x, y, button)
            MotionEvent.ACTION_MOVE -> NativeBridge.onTouchEvent(TOUCH_MOVE, x, y, button)
            MotionEvent.ACTION_UP -> NativeBridge.onTouchEvent(TOUCH_UP, x, y, button)
        }
    }

    // --- gamepad ---

    /** True if any connected input device exposes a gamepad/joystick source. */
    private fun refreshGamepadPresence() {
        val present = InputDevice.getDeviceIds().any { id ->
            val dev = InputDevice.getDevice(id) ?: return@any false
            val s = dev.sources
            (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        }
        NativeBridge.onGamepadConnected(present)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // SOURCE_DPAD alone is not enough: Android tags ordinary keyboards with it because
        // their arrow keys map to KEYCODE_DPAD_*, so testing for it swallowed the arrows
        // before handleKeyboard could translate them to GLFW 262-265.
        val fromPad = event.isFromSource(InputDevice.SOURCE_GAMEPAD)
        if (fromPad) {
            // L2/R2 reported as buttons (some pads) -> drive the trigger axes.
            val triggerAxis = when (event.keyCode) {
                KeyEvent.KEYCODE_BUTTON_L2 -> GP_AXIS_LTRIGGER
                KeyEvent.KEYCODE_BUTTON_R2 -> GP_AXIS_RTRIGGER
                else -> -1
            }
            if (triggerAxis >= 0) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    NativeBridge.onGamepadAxis(triggerAxis, 1f)
                } else if (event.action == KeyEvent.ACTION_UP) {
                    NativeBridge.onGamepadAxis(triggerAxis, -1f)
                }
                return true
            }
            val idx = gamepadButtonIndex(event.keyCode)
            if (idx >= 0) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) NativeBridge.onGamepadButton(idx, true)
                    KeyEvent.ACTION_UP -> NativeBridge.onGamepadButton(idx, false)
                }
                return true
            }
        }
        if (handleKeyboard(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /**
     * Routes physical/soft/adb keyboard input to SK. A mapped key emits a GLFW
     * key transition; printable presses also emit the typed character. Order
     * matters: the key event goes first so SK's consumed-flag coordination can
     * suppress the char when a bound gameplay key (e.g. W) eats the key press,
     * while leaving text-entry chars to insert normally. Returns true only for
     * keys we actually translated, so Back/volume/etc. keep default behavior.
     */
    private fun handleKeyboard(event: KeyEvent): Boolean {
        // Don't double-handle real gamepads (handled above). Keyboards also report
        // SOURCE_DPAD, so that flag must not be part of the test.
        if (event.isFromSource(InputDevice.SOURCE_GAMEPAD)) return false

        val glfwKey = glfwKeyCode(event.keyCode)
        val ch = event.unicodeChar
        val printable = ch != 0 && (ch.toChar().isLetterOrDigit() || !ch.toChar().isISOControl())
        if (glfwKey < 0 && !printable) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (glfwKey >= 0) {
                    NativeBridge.onKeyEvent(
                        glfwKey,
                        if (event.repeatCount == 0) 1 else 2,
                        glfwModifiers(event.metaState),
                    )
                }
                if (printable) NativeBridge.onCharInput(ch)
            }
            KeyEvent.ACTION_UP -> {
                if (glfwKey >= 0) NativeBridge.onKeyEvent(glfwKey, 0, glfwModifiers(event.metaState))
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        // A real mouse's wheel arrives here, not through the touch dispatch. SK reads
        // discrete ticks, so round away from zero rather than truncating a partial notch
        // to nothing.
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            event.action == MotionEvent.ACTION_SCROLL
        ) {
            val ticks = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (ticks != 0f) {
                NativeBridge.onScroll(if (ticks > 0) ceil(ticks).toInt() else floor(ticks).toInt())
            }
            return true
        }
        // A button pressed or released while another is held is not a touch event; it is the
        // only place the second button of a held pair shows up.
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS ||
                event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE)
        ) {
            binding.touchOverlay.onMouseButtonChange(event.buttonState, event.x, event.y)
            return true
        }
        // A mouse moving with no button down is a hover, which never reaches the overlay's
        // touch handling; without this SK's cursor only follows the mouse while it is held.
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            event.actionMasked == MotionEvent.ACTION_HOVER_MOVE
        ) {
            pushCursorTouch(MotionEvent.ACTION_MOVE, event.x, event.y, 0)
            return true
        }
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
            event.action == MotionEvent.ACTION_MOVE
        ) {
            processJoystick(event)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    /** Reads the standard axes off a joystick MotionEvent and pushes normalized values. */
    private fun processJoystick(e: MotionEvent) {
        NativeBridge.onGamepadAxis(GP_AXIS_LEFT_X, deadzone(e.getAxisValue(MotionEvent.AXIS_X)))
        NativeBridge.onGamepadAxis(GP_AXIS_LEFT_Y, deadzone(e.getAxisValue(MotionEvent.AXIS_Y)))
        // Right stick is Z/RZ on the vast majority of Android controllers.
        NativeBridge.onGamepadAxis(GP_AXIS_RIGHT_X, deadzone(e.getAxisValue(MotionEvent.AXIS_Z)))
        NativeBridge.onGamepadAxis(GP_AXIS_RIGHT_Y, deadzone(e.getAxisValue(MotionEvent.AXIS_RZ)))
        // Triggers: Android reports 0..1 (LTRIGGER/RTRIGGER or BRAKE/GAS); GLFW wants
        // -1 at rest .. +1 fully pressed.
        val lt = max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rt = max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
        NativeBridge.onGamepadAxis(GP_AXIS_LTRIGGER, lt * 2f - 1f)
        NativeBridge.onGamepadAxis(GP_AXIS_RTRIGGER, rt * 2f - 1f)
        // D-pad delivered as a hat axis on many controllers -> the four dpad buttons.
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        NativeBridge.onGamepadButton(GP_BTN_DPAD_LEFT, hx < -0.5f)
        NativeBridge.onGamepadButton(GP_BTN_DPAD_RIGHT, hx > 0.5f)
        NativeBridge.onGamepadButton(GP_BTN_DPAD_UP, hy < -0.5f)
        NativeBridge.onGamepadButton(GP_BTN_DPAD_DOWN, hy > 0.5f)
    }

    private fun deadzone(v: Float): Float = if (abs(v) < AXIS_DEADZONE) 0f else v

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setMessage(R.string.exit_confirm_message)
            .setPositiveButton(R.string.exit_confirm_yes) { _, _ -> shutdownGame() }
            .setNegativeButton(R.string.exit_confirm_no, null)
            // Neutral button captures+shares the log right where a hang/crash bit,
            // without forcing the user to back all the way out to the launcher.
            .setNeutralButton(R.string.share_logs) { _, _ -> LogExporter.captureAndShare(this) }
            .show()
    }

    /**
     * Fully tears down the game. GameActivity runs in its own ":game" process with
     * the embedded JVM (and OpenAL audio) on a non-daemon thread, behind a one-shot
     * native init that can't be restarted in-process. So a confirmed exit kills the
     * process: audio stops and the next launch starts clean. The launcher lives in a
     * separate process and is unaffected. (Home/recents still background us normally,
     * preserving multitasking — only an explicit Exit/Back-confirm kills.)
     */
    private fun shutdownGame() {
        finishAndRemoveTask()
        Process.killProcess(Process.myPid())
    }

    /** Pops (or dismisses) the soft keyboard, routed to SK via [ImeBridgeView]. */
    private fun toggleSoftKeyboard() {
        val ime = binding.imeBridge
        val controller = WindowCompat.getInsetsController(window, ime)
        val visible = ViewCompat.getRootWindowInsets(ime)
            ?.isVisible(WindowInsetsCompat.Type.ime()) ?: false
        if (visible) {
            controller.hide(WindowInsetsCompat.Type.ime())
        } else {
            ime.requestFocus()
            controller.show(WindowInsetsCompat.Type.ime())
        }
    }

    // --- Chrome button (gear/keyboard) repositioning ---

    @SuppressLint("ClickableViewAccessibility")
    private fun setChromeEditMode(editing: Boolean) {
        val listener = if (editing) chromeDragListener else null
        binding.btnEditLayout.setOnTouchListener(listener)
        binding.btnKeyboard.setOnTouchListener(listener)
        binding.btnToggleButtons.setOnTouchListener(listener)
        binding.btnToggleControls.setOnTouchListener(listener)
    }

    private fun saveChromePosition(v: View) {
        val parent = v.parent as View
        if (parent.width == 0 || parent.height == 0) return
        val key = chromeKey(v) ?: return
        getSharedPreferences(CHROME_PREFS, MODE_PRIVATE).edit()
            .putFloat("${key}_x", v.x / parent.width)
            .putFloat("${key}_y", v.y / parent.height)
            .apply()
    }

    /**
     * "Show Controls" hides the keyboard and combat-buttons toggles too -- both only act on the touch
     * controls. The gear and the Show Controls button are left alone: they are the way back to turning
     * the controls on again.
     */
    private fun setChromeControlsVisible(enabled: Boolean) {
        val visibility = if (enabled) View.VISIBLE else View.GONE
        binding.btnKeyboard.visibility = visibility
        binding.btnToggleButtons.visibility = visibility
    }

    /** Sword while the combat buttons are shown, shield while they are hidden. */
    private fun refreshButtonsToggleIcon(visible: Boolean) {
        binding.btnToggleButtons.setImageResource(
            if (visible) R.drawable.ic_sword else R.drawable.ic_shield,
        )
    }

    private fun refreshControlsToggleIcon(enabled: Boolean) {
        binding.btnToggleControls.setImageResource(
            if (enabled) R.drawable.ic_eye else R.drawable.ic_eye_off,
        )
    }

    /**
     * Clears saved chrome positions once, when the row changed shape.
     *
     * The buttons went from two wide text buttons to three squares sitting close together;
     * anyone who already had positions saved would keep the old spread-out layout and never
     * see the new arrangement.
     */
    private fun migrateChromeLayoutOnce() {
        val prefs = getSharedPreferences(CHROME_PREFS, MODE_PRIVATE)
        if (prefs.getInt(CHROME_LAYOUT_VERSION_KEY, 0) >= CHROME_LAYOUT_VERSION) return
        prefs.edit().clear().putInt(CHROME_LAYOUT_VERSION_KEY, CHROME_LAYOUT_VERSION).apply()
    }

    /**
     * Default row: ESC, gear, Show Controls, combat buttons, keyboard on one line, at fixed centres (the CHROME_* fractions). Saved
     * positions are top-left fractions because that is what [positionChrome] applies, while the defaults are
     * centres, like the control nodes, so they are converted here.
     */
    private fun applyChromePositions() {
        val parent = binding.btnEditLayout.parent as? View ?: return
        if (parent.width == 0 || parent.height == 0) return

        val half = resources.getDimension(R.dimen.chrome_button_size) / 2f
        val topY = CHROME_Y - half / parent.height

        positionChrome(binding.btnEditLayout, CHROME_GEAR_X - half / parent.width, topY)
        positionChrome(binding.btnToggleControls, CHROME_CONTROLS_X - half / parent.width, topY)
        positionChrome(binding.btnToggleButtons, CHROME_COMBAT_X - half / parent.width, topY)
        positionChrome(binding.btnKeyboard, CHROME_KEYBOARD_X - half / parent.width, topY)
    }

    private fun positionChrome(v: View, defaultX: Float, defaultY: Float) {
        val parent = v.parent as? View ?: return
        if (parent.width == 0 || parent.height == 0 || v.width == 0) return
        val key = chromeKey(v) ?: return
        val prefs = getSharedPreferences(CHROME_PREFS, MODE_PRIVATE)
        val fx = prefs.getFloat("${key}_x", defaultX)
        val fy = prefs.getFloat("${key}_y", defaultY)
        v.x = (fx * parent.width).coerceIn(0f, (parent.width - v.width).toFloat())
        v.y = (fy * parent.height).coerceIn(0f, (parent.height - v.height).toFloat())
    }

    private fun chromeKey(v: View): String? = when (v.id) {
        binding.btnEditLayout.id -> "gear"
        binding.btnKeyboard.id -> "kb"
        binding.btnToggleButtons.id -> "combat"
        binding.btnToggleControls.id -> "controls"
        else -> null
    }

    /**
     * Wires up the xdg-open shim so SK's News/wiki/forum links reach the system
     * browser. SK is a desktop game and execs "xdg-open <url>", which Android
     * lacks — so we drop a symlink named `xdg-open` (pointing at the packaged
     * libxdgopen.so executable) into a bin dir we put on the JVM's PATH, and the
     * shim relays each URL over a local socket back here. Returns the bin dir to
     * prepend to PATH, or "" if setup fails (links then no-op, as before).
     */
    private fun setupUrlOpener(): String = try {
        val dir = File(filesDir, "bin").apply { mkdirs() }
        val link = File(dir, "xdg-open")
        // nativeLibraryDir path changes across app updates, so recreate the link.
        link.delete()
        Os.symlink(
            File(applicationInfo.nativeLibraryDir, "libxdgopen.so").absolutePath,
            link.absolutePath,
        )
        startUrlServer()
        dir.absolutePath
    } catch (t: Throwable) {
        Log.e(TAG, "xdg-open shim setup failed; links will no-op", t)
        ""
    }

    /**
     * Accepts URL relays from the xdg-open shim on a daemon thread. Each
     * connection carries one newline-terminated URL; the socket lives in the
     * abstract namespace (same-uid only). Closed in onDestroy, which makes
     * accept() throw and ends the loop.
     */
    private fun startUrlServer() {
        val server = LocalServerSocket(URL_SOCKET_NAME)
        urlServer = server
        Thread({
            while (true) {
                val client = try {
                    server.accept()
                } catch (e: IOException) {
                    Log.w(TAG, "url server closed or accept failed", e)
                    break
                }
                try {
                    // The abstract socket namespace has no permissions, so any app could connect:
                    // accept only our own uid, never wait on a silent client, and bound the line.
                    if (client.peerCredentials.uid != Process.myUid()) {
                        Log.w(TAG, "xdg-open relay: rejected a connection from another uid")
                        continue
                    }
                    client.soTimeout = URL_RELAY_TIMEOUT_MS
                    val url = readBoundedLine(client.inputStream.bufferedReader(), URL_RELAY_MAX_CHARS)
                        ?.trim().orEmpty()
                    if (url.isNotEmpty()) openUrl(url)
                } catch (e: IOException) {
                    Log.w(TAG, "xdg-open relay read failed", e)
                } finally {
                    runCatching { client.close() }
                }
            }
        }, "xdg-open-server").apply { isDaemon = true }.start()
    }

    /**
     * Opens a URL relayed from the xdg-open shim after second tap confirms.
     */
    private fun openUrl(url: String) {
        runOnUiThread {
            val uri = Uri.parse(url)
            val uriScheme = uri.scheme?.lowercase()
            if (uriScheme != "http" && uriScheme != "https") {
                Log.w(TAG, "unexpected uri scheme (expected http or https)")
                return@runOnUiThread
            }
            if (shouldOpenNow(url)) {
                pendingUrl = null
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (e: ActivityNotFoundException) {
                    Log.i(TAG, "no browser available to open uri")
                }
            } else {
                // First tap (or window elapsed): arm the confirm and prompt.
                pendingUrl = url
                pendingAtMs = SystemClock.uptimeMillis()
                Toast.makeText(this, getString(R.string.url_confirm, url), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Only open a URL when the same URL was tapped twice within ~3s
     */
    private fun shouldOpenNow(url: String): Boolean =
        url == pendingUrl && SystemClock.uptimeMillis() - pendingAtMs < URL_CONFIRM_WINDOW_MS

    // --- SurfaceHolder.Callback ---
    override fun surfaceCreated(holder: SurfaceHolder) {
        NativeBridge.onSurfaceCreated(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // The first report (and any before a fixed size is applied) is the native,
        // unscaled surface size — the baseline the render scale multiplies.
        if (!fixedSizeApplied) {
            fullSurfaceWidth = width
            fullSurfaceHeight = height
        }
        currentBufferWidth = width
        currentBufferHeight = height
        // Not while the screen is portrait: that size is not the game's, and a render scale applied
        // to it would freeze the wrong baseline. The landscape surface that follows sets it.
        if (!portraitPhase) applyGfxConfig()
        NativeBridge.onSurfaceChanged(width, height)
        if (!jvmKicked && NativeBridge.jvmStarted) {
            // The JVM outlived the previous Activity; starting it again is a no-op and re-staging
            // the jars under it is not. Its sign-in is long over, so nothing would end the portrait phase.
            jvmKicked = true
            endPortraitPhase()
        }
        if (!jvmKicked) {
            jvmKicked = true
            NativeBridge.jvmStarted = true
            Log.i(TAG, "Launching SK (loginMode=$loginMode)")
            // Tell the launcher there's now something worth sharing (cross-process
            // marker; the launcher enables its Share Logs button on next resume).
            LogExporter.markLaunchAttempted(this)
            prelaunchProblem()?.let { problem ->
                failBoot(problem)
                return
            }
            kickBootWatchdog()
            bootHandler.postDelayed(memoryLogger, MEMORY_LOG_INTERVAL_MS)
            // java.library.path / LD_LIBRARY_PATH = JRE's lib (libjvm, libGL via
            // gl4es) + LWJGL natives + the app's extracted nativeLibraryDir. The
            // last entry lets the exec'd jspawnhelper find libc++_shared.so and
            // keeps cacio's getenv("LD_LIBRARY_PATH") non-null (see sklauncher.c).
            val libPath = listOf(
                File(JreInstaller.homeDir(this), "lib").absolutePath,
                LwjglInstaller.libDir(this).absolutePath,
                applicationInfo.nativeLibraryDir,
            ).joinToString(":")
            // Classpath: SK bootstrap (getdown + sk-bootstrap) first, then LWJGL.
            val classpath = listOf(
                SkInstaller.bootstrapClasspath(this),
                LwjglInstaller.classpath(this),
            ).filter { it.isNotEmpty() }.joinToString(":")
            // Re-stage the cacio AWT bridge so a rebuilt jar always propagates.
            val cacioDir = CacioInstaller.stage(this).absolutePath
            // Activate frenchpress (Steam-login shim) only in Steam mode. An explicit
            // Play(Web) must do web login even if a Steam refresh token is stored on
            // disk — and frenchpress's CredentialStore token has priority over the
            // empty-username web fallback, so it would re-use the token if loaded. Not
            // putting it on the classpath for Web sidesteps that, non-destructively
            // (the token is preserved for the next Play(Steam)).
            val steam = loginMode == LauncherActivity.LoginMode.Steam
            val frenchpressJar: String
            val credFile: String
            if (steam) {
                FrenchpressInstaller.stage(this) // re-stage so a rebuilt jar propagates
                frenchpressJar = FrenchpressInstaller.jar(this).absolutePath
                credFile = FrenchpressInstaller.credFile(this).absolutePath
            } else {
                frenchpressJar = ""
                credFile = ""
            }
            // Writable HOME for the JVM (user.home + java.util.prefs roots, set in
            // sklauncher.c). Kept outside the getdown-managed sk/ tree so updates
            // never wipe persisted settings. Pre-create so FileSystemPreferences
            // (whose failure mode is a missing parent dir) can lock/flush.
            val home = File(filesDir, "home")
            File(home, ".userPrefs").mkdirs()
            File(home, ".systemPrefs").mkdirs()
            // Seed default SK prefs (Compatibility + LOW, cull_transients, and
            // anonymous_logon=false for web-account login) into SK's "projectx" node
            // on first launch only. Path = userRoot (home/.userPrefs, see
            // sklauncher.c) + the JDK's appended .java/.userPrefs.
            PrefsInstaller.seedDefaults(File(home, ".userPrefs/.java/.userPrefs"))
            val metrics = resources.displayMetrics
            // The game is landscape whatever the screen is while the sign-in is showing.
            val sw = maxOf(metrics.widthPixels, metrics.heightPixels)
            val sh = minOf(metrics.widthPixels, metrics.heightPixels)
            if (webUser.isNotEmpty() && webPass.isNotEmpty()) NativeBridge.setWebLogin(webUser, webPass)
            // Which server the login is for; SkBootstrap withholds it if the game is set up for another.
            // Set every launch: this process can outlive one.
            if (loginHost.isNotEmpty()) Os.setenv("SK_LOGIN_HOST", loginHost, true) else Os.unsetenv("SK_LOGIN_HOST")
            NativeBridge.startJvm(
                jreHome = JreInstaller.homeDir(this).absolutePath,
                classpath = classpath,
                libPath = libPath,
                appFiles = filesDir.absolutePath,
                cacioDir = cacioDir,
                frenchpressJar = frenchpressJar,
                credFile = credFile,
                binDir = binDir,
                screenWidth = sw,
                screenHeight = sh,
                maxHeapMb = intent.getIntExtra(LauncherActivity.EXTRA_MAX_HEAP_MB, 0)
                    .takeIf { it > 0 } ?: RamSettings.get(this),
            )
        }
        // Apply the persisted (or last-set) render scale now that the baseline size
        // is known. No-ops when already at the target size, so it won't loop on the
        // surfaceChanged that setFixedSize itself triggers.
        if (!portraitPhase) applyRenderScale()
    }

    /** Tells the native pass what the settings are; it tells the game its size if that changed. */
    private fun applyGfxConfig() {
        if (fullSurfaceWidth == 0 || fullSurfaceHeight == 0) return
        offscreenPath = GfxSettings.usesOffscreen(renderScale, sharpenPercent, sharpHud, shaderEffects)
        NativeBridge.setGfxFx(shaderEffects)
        NativeBridge.setGfxConfig(
            offscreenPath, renderScale, sharpenPercent / 100f, sharpHud, fullSurfaceWidth, fullSurfaceHeight,
        )
    }

    /** What the game believes its window size is: the buffer itself, or what the offscreen pass reports. */
    private fun gameSize(): Pair<Int, Int> =
        if (offscreenPath && fullSurfaceWidth > 0) {
            GfxSettings.gameSize(fullSurfaceWidth, fullSurfaceHeight, renderScale, sharpHud, shaderEffects)
        } else {
            Pair(currentBufferWidth, currentBufferHeight)
        }

    /**
     * "Avoid screen edges" keeps the game clear of the camera cutout and rounded corners on the left and right
     * only. The game keeps the full height: the system bars are hidden in immersive mode, and cropping vertically
     * would shrink the playfield for no benefit. Live: the editor's Settings page switches it in game.
     */
    private fun applyAvoidEdges() {
        if (GfxSettings.avoidEdges(this)) {
            ViewCompat.setOnApplyWindowInsetsListener(surface) { view, insets ->
                val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                var left = maxOf(cutout.left, systemBars.left)
                var right = maxOf(cutout.right, systemBars.right)

                // API 31+: also account for rounded display corners
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    val windowInsets = view.rootWindowInsets
                    if (windowInsets != null) {
                        val topLeft = windowInsets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)
                        val topRight = windowInsets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT)
                        val bottomLeft = windowInsets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)
                        val bottomRight = windowInsets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT)

                        // We use a small inset (e.g. radius / 3) to clear rounded corner overlap safely
                        val tl = (topLeft?.radius ?: 0) / 3
                        val tr = (topRight?.radius ?: 0) / 3
                        val bl = (bottomLeft?.radius ?: 0) / 3
                        val br = (bottomRight?.radius ?: 0) / 3

                        left = maxOf(left, maxOf(tl, bl))
                        right = maxOf(right, maxOf(tr, br))
                    }
                }

                val lp = view.layoutParams as android.widget.FrameLayout.LayoutParams
                lp.setMargins(left, 0, right, 0)
                view.layoutParams = lp
                insets
            }
            ViewCompat.requestApplyInsets(surface)
        } else {
            ViewCompat.setOnApplyWindowInsetsListener(surface, null)
            (surface.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let {
                it.setMargins(0, 0, 0, 0)
                surface.layoutParams = it
            }
        }
        binding.root.post { layoutCursor() }
    }

    // --- the game's own mouse cursor ---
    // The art is whatever the game selected as its window cursor (NativeBridge.CursorListener). It is drawn at the
    // game's cursor point, which a touch, a trackpad and an external mouse all move, and only while the setting is on.
    // Sized in game pixels scaled to the surface, so it keeps the proportions it has in the game's own UI.
    private var cursorBitmap: Bitmap? = null
    private var cursorHotX = 0
    private var cursorHotY = 0
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorSeen = false

    override fun onCursorImage(width: Int, height: Int, rgba: ByteArray?, hotX: Int, hotY: Int) {
        val bitmap = if (rgba != null && width > 0 && height > 0 && rgba.size == width * height * 4) {
            val pixels = IntArray(width * height) { i ->
                val o = i * 4
                ((rgba[o + 3].toInt() and 0xFF) shl 24) or ((rgba[o].toInt() and 0xFF) shl 16) or
                    ((rgba[o + 1].toInt() and 0xFF) shl 8) or (rgba[o + 2].toInt() and 0xFF)
            }
            Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        } else {
            null
        }
        runOnUiThread {
            cursorBitmap = bitmap
            cursorHotX = hotX
            cursorHotY = hotY
            binding.mouseCursor.setImageBitmap(bitmap)
            layoutCursor()
        }
    }

    private fun placeCursor(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        cursorSeen = true
        layoutCursor()
    }

    /** Size, position and visibility from the art, the last pointer point and the setting. */
    private fun layoutCursor() {
        val view = binding.mouseCursor
        val bitmap = cursorBitmap
        val show = GfxSettings.showCursor(this) && cursorSeen && bitmap != null
        view.visibility = if (show) View.VISIBLE else View.GONE
        updateSystemPointer(show)
        if (!show || bitmap == null) return
        val (gameWidth, gameHeight) = gameSize()
        val sx = if (surface.width > 0 && gameWidth > 0) surface.width.toFloat() / gameWidth else 1f
        val sy = if (surface.height > 0 && gameHeight > 0) surface.height.toFloat() / gameHeight else 1f
        val width = (bitmap.width * sx).toInt().coerceAtLeast(1)
        val height = (bitmap.height * sy).toInt().coerceAtLeast(1)
        val lp = view.layoutParams
        if (lp.width != width || lp.height != height) {
            lp.width = width
            lp.height = height
            view.layoutParams = lp
        }
        view.translationX = cursorX - cursorHotX * sx
        view.translationY = cursorY - cursorHotY * sy
    }

    private fun refreshCursorVisible() = layoutCursor()

    /** A mouse brings its own pointer; while the game's cursor is drawn, hide it so there is only one. */
    private fun updateSystemPointer(gameCursorShown: Boolean) {
        val icon = if (gameCursorShown) android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL) else null
        // Every view that can resolve its own pointer (the clickable chrome buttons would show a hand) and the
        // window's decor view, so One UI's own pointer has nothing left to draw over the game's.
        window.decorView.pointerIcon = icon
        binding.root.pointerIcon = icon
        surface.pointerIcon = icon
        binding.touchOverlay.pointerIcon = icon
        listOf(binding.btnEditLayout, binding.btnToggleControls, binding.btnToggleButtons, binding.btnKeyboard)
            .forEach { it.pointerIcon = icon }
    }

    private fun setFpsVisible(show: Boolean) {
        bootHandler.removeCallbacks(fpsTicker)
        binding.fpsCounter.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            fpsLastMs = 0L
            bootHandler.post(fpsTicker)
        }
    }

    /** Top-left corner of what the game fills, clear of the camera cutout and any avoid-edges margin. */
    private fun positionFpsCounter() {
        val cutout = ViewCompat.getRootWindowInsets(binding.root)?.getInsets(WindowInsetsCompat.Type.displayCutout())
        val gap = (3 * resources.displayMetrics.density).toInt()
        val lp = binding.fpsCounter.layoutParams as android.widget.FrameLayout.LayoutParams
        // Top centre of the game surface: the gravity centres it between these margins.
        val left = max(surface.left, cutout?.left ?: 0)
        val right = max(binding.root.width - surface.right, cutout?.right ?: 0)
        val top = (cutout?.top ?: 0) + gap
        if (lp.leftMargin != left || lp.rightMargin != right || lp.topMargin != top) {
            lp.setMargins(left, top, right, 0)
            binding.fpsCounter.layoutParams = lp
        }
    }

    /**
     * Decouples the framebuffer from the SurfaceView so the game renders at
     * [renderScale] × the native size and the compositor upscales it — the HUD/UI
     * grows without a game restart. A scale of 1.0 restores the native buffer.
     */
    private fun applyRenderScale() {
        if (fullSurfaceWidth == 0 || fullSurfaceHeight == 0) return
        // The native pass first, so the game hears about its new size once, not once per half of the change.
        applyGfxConfig()
        // With the offscreen path the surface stays native-sized: the pass does the scaling (and the
        // sharpening) on its way to the window, instead of the compositor.
        val factor = if (offscreenPath) 1f else renderScale
        val targetW = max(1, (fullSurfaceWidth * factor).roundToInt())
        val targetH = max(1, (fullSurfaceHeight * factor).roundToInt())
        if (targetW == currentBufferWidth && targetH == currentBufferHeight) return
        fixedSizeApplied = true
        surface.holder.setFixedSize(targetW, targetH)
    }

    /**
     * Checks, and where possible repairs, what the JVM is about to load. HotSpot skips a
     * classpath jar it cannot open without a word, and the first sign is then a
     * NoClassDefFoundError and a game that never starts.
     */
    private fun prelaunchProblem(): String? {
        // Always re-stage: an app update must replace it, and a copy killed halfway is a broken jar.
        runCatching {
            SkInstaller.stageBootstrapJar(this)
            if (!SkInstaller.isUsableJar(SkInstaller.getdownJar(this))) SkInstaller.stageGetdownJar(this)
        }.onFailure {
            Log.e(TAG, "Could not stage the bootstrap jars", it)
            return getString(R.string.boot_error_stage)
        }
        // Getdown trusts a resource's marker file and never re-hashes, so a damaged game jar or
        // an empty unpacked tree is otherwise only found by the game dying in its config code.
        SkInstaller.repairGameJars(this)
        SkInstaller.repairUnpackedResources(this)
        val lwjgl = LwjglInstaller.classpath(this)
        val bad = SkInstaller.unusableJars(SkInstaller.bootstrapClasspath(this)) +
            SkInstaller.unusableJars(lwjgl)
        if (bad.isEmpty() && lwjgl.isNotEmpty()) return null
        Log.e(TAG, "Unusable classpath jars: " + bad.joinToString { "${it.name} (${it.length()} bytes)" } +
            if (lwjgl.isEmpty()) " [no LWJGL jars staged]" else "")
        // The launcher unpacks LWJGL again the next time it starts.
        LwjglInstaller.invalidate(this)
        return getString(R.string.boot_error_files)
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun kickBootWatchdog() {
        bootHandler.removeCallbacks(bootWatchdog)
        bootHandler.postDelayed(bootWatchdog, BOOT_STALL_MS)
    }

    /**
     * Says why the game will not start, instead of leaving the overlay on its last status.
     * [stalled] marks the watchdog case, where the boot may only be slow, so it can keep waiting.
     */
    private fun failBoot(raw: String, stalled: Boolean = false) {
        // The bootstrap sends the user-facing line first and, when it has one, the error behind it
        // on the next line. Only the first line is shown; both go to the log and the report.
        val message = raw.substringBefore('\n')
        val cause = raw.substringAfter('\n', "")
        val reported = if (cause.isEmpty()) message else "$message ($cause)"
        runOnUiThread {
            if (bootFailed || isFinishing || isDestroyed) return@runOnUiThread
            if (dismissing) {
                // The game was already up, so this is not a boot failure. Its render loop is gone
                // though, so the frame on screen is frozen for good: say so rather than leave it.
                Log.e(TAG, "Game stopped after starting: $reported")
                CrashReporting.report("game_stopped", reported)
                bootFailed = true
                bootDialog = AlertDialog.Builder(this)
                    .setTitle(R.string.game_stopped_title)
                    .setMessage(R.string.game_stopped_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.share_logs, null)
                    .setNegativeButton(R.string.exit_confirm_yes) { _, _ -> shutdownGame() }
                    .create().also { dialog ->
                        dialog.show()
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            LogExporter.captureAndShare(this)
                        }
                    }
                return@runOnUiThread
            }
            bootFailed = true
            bootHandler.removeCallbacks(bootWatchdog)
            Log.e(TAG, "Boot failed: $reported")
            binding.bootStatus.text = message
            // A stall with no connection is the user's network, not a fault in the game's updater.
            if (!stalled || isOnline()) CrashReporting.report(if (stalled) "boot_timeout" else "boot_failed", reported)
            val builder = AlertDialog.Builder(this)
                .setTitle(R.string.boot_failed_title)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton(R.string.share_logs, null)
                .setNegativeButton(R.string.exit_confirm_yes) { _, _ -> shutdownGame() }
            if (stalled) {
                builder.setNeutralButton(R.string.boot_keep_waiting) { _, _ ->
                    bootFailed = false
                    kickBootWatchdog()
                }
            }
            bootDialog = builder.create().also { dialog ->
                dialog.show()
                // Sharing must not dismiss the dialog, or the screen is left with nothing to tap.
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    LogExporter.captureAndShare(this)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        LogExporter.logMemory(this, "trim level=$level")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        NativeBridge.onSurfaceDestroyed()
    }

    override fun onDestroy() {
        if (::inputManager.isInitialized) {
            inputManager.unregisterInputDeviceListener(deviceListener)
        }
        runCatching { urlServer?.close() }
        urlServer = null
        bootHandler.removeCallbacksAndMessages(null)
        NativeBridge.setBootListener(null)
        NativeBridge.setCursorListener(null)
        NativeBridge.setSignInListener(null)
        // A recreated activity gets the QR replayed; one that is going away takes the sign-in with it.
        if (isFinishing) NativeBridge.cancelSignIn()
        signInDialog?.dismiss()
        signInDialog = null
        signInImage = null
        signInForm = null
        super.onDestroy()
    }

    // --- NativeBridge.BootListener (called from a JVM/native thread) ---

    /**
     * A boot-phase status update (getdown progress, "Waiting for Steam…"). Arrives
     * off the UI thread, so it's marshalled onto it before touching views. Ignored
     * once the overlay has been dismissed, so a late log line can't resurrect it.
     */
    override fun onLaunchStatus(message: String) {
        runOnUiThread {
            if (binding.bootOverlay.visibility == View.VISIBLE && !bootFailed) {
                binding.bootStatus.text = message
                kickBootWatchdog()
            }
        }
    }

    override fun onBootFailed(message: String) = failBoot(message)

    /**
     * SK produced its first frame: dismiss the boot overlay so the game shows
     * through. Marshalled onto the UI thread.
     */
    override fun onRenderReady() {
        runOnUiThread {
            // Slide overlay out to left and mark GONE when done to prevent touch stealing.
            if (dismissing || binding.bootOverlay.visibility != View.VISIBLE) return@runOnUiThread
            dismissing = true
            bootHandler.removeCallbacks(bootWatchdog)
            // A slow boot that the watchdog gave up on can still finish; the game is up, so the
            // dialog has nothing left to say.
            bootDialog?.dismiss()
            bootDialog = null
            bootFailed = false
            binding.bootOverlay.animate()
                .translationX(-binding.bootOverlay.width.toFloat())
                .setDuration(resources.getInteger(android.R.integer.config_mediumAnimTime).toLong())
                .withEndAction { binding.bootOverlay.visibility = View.GONE }
        }
    }

    // --- NativeBridge.SignInListener (called from the JVM login thread) ---

    override fun onShowSignIn(url: String, modules: String) {
        runOnUiThread { showSignInDialog(url, modules) }
    }

    override fun onShowSignInForm(kind: String, detail: String?, retry: Boolean) {
        runOnUiThread { showSignInFormDialog(kind, detail, retry) }
    }

    override fun onHideSignIn() {
        runOnUiThread {
            signInDialog?.dismiss()
            signInDialog = null
            signInImage = null
            signInForm = null
            endPortraitPhase()
        }
    }

    /** The sign-in is over: lock to landscape for the game and put the chrome back where it belongs. */
    private fun endPortraitPhase() {
        if (!portraitPhase) return
        portraitPhase = false
        // The chrome buttons were placed while the screen was portrait; do it again once the
        // rotation has laid the views out.
        binding.root.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                if (right - left > bottom - top) {
                    v.removeOnLayoutChangeListener(this)
                    applyChromePositions()
                }
            }
        })
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    /**
     * The Steam sign-in QR. Steam rotates the challenge while it waits, so a dialog that is
     * already up only swaps its image and link. Cancel, back and tap-outside all end in
     * cancelSignIn(): frenchpress notices on its next poll and continues without Steam.
     */
    private fun showSignInDialog(url: String, modules: String) {
        val grid = QrModules.parse(modules) ?: run {
            Log.w(TAG, "ignoring malformed sign-in QR")
            return
        }
        signInUrl = url
        if (signInForm != null) {
            // A rotated code arrives while the user is at the form: leave it be. If they went back
            // to the QR code, this is the new one.
            if (NativeBridge.signInPasswordRequested()) return
            signInDialog?.dismiss()
            signInDialog = null
            signInForm = null
        }
        val metrics = resources.displayMetrics
        // Landscape leaves little height once the title, message and buttons are counted.
        val qrDp = minOf(SIGN_IN_QR_DP, (metrics.heightPixels / metrics.density - SIGN_IN_CHROME_DP).toInt())
        val scale = QrModules.scaleFor(grid, (qrDp.coerceAtLeast(SIGN_IN_QR_MIN_DP) * metrics.density).toInt())
        val side = QrModules.sidePx(grid, scale)
        val bitmap = Bitmap.createBitmap(QrModules.toPixels(grid, scale), side, side, Bitmap.Config.ARGB_8888)

        signInImage?.let {
            it.setImageBitmap(bitmap)
            return
        }

        val pad = (SIGN_IN_PADDING_DP * resources.displayMetrics.density).toInt()
        val image = ImageView(signInTheme).apply {
            setImageBitmap(bitmap)
            layoutParams = LinearLayout.LayoutParams(side, side)
        }
        val message = TextView(signInTheme).apply {
            setText(R.string.steam_signin_message)
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, 0)
        }
        val content = LinearLayout(signInTheme).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, 0)
            addView(image)
            addView(message)
        }
        signInImage = image
        signInDialog = AlertDialog.Builder(signInTheme)
            .setTitle(R.string.steam_signin_title)
            .setView(ScrollView(signInTheme).apply { addView(content) })
            .setCancelable(true)
            .setPositiveButton(R.string.steam_signin_open_app, null)
            .setNeutralButton(R.string.steam_signin_use_password, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> endSignIn() }
            .setOnCancelListener { endSignIn() }
            .create()
            .also { dialog ->
                dialog.setCanceledOnTouchOutside(false)
                dialog.show()
                // Set after show() so the buttons do not dismiss the QR the user still has to scan.
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { openSteamApp() }
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { usePasswordSignIn() }
            }
    }

    private fun endSignIn() {
        NativeBridge.cancelSignIn()
        signInDialog = null
        signInImage = null
        signInForm = null
    }

    // --- Username and password sign-in, for someone with no second device to show the QR to ---

    private fun usePasswordSignIn() {
        NativeBridge.setPasswordSignInRequested(true)
        showSignInFormDialog("credentials", null, false)
    }

    private fun useQrSignIn() {
        NativeBridge.setPasswordSignInRequested(false)
        signInDialog?.dismiss()
        signInDialog = null
        signInForm = null
        // frenchpress shows a new code in a moment; the old one belonged to a sign-in it dropped.
    }

    private fun signInFormMessage(kind: String, detail: String?, retry: Boolean): String {
        if (kind.startsWith("guard")) {
            val ask = when {
                kind != "guard-email" -> getString(R.string.steam_signin_guard_device)
                detail != null -> getString(R.string.steam_signin_guard_email, detail)
                else -> getString(R.string.steam_signin_guard_email_unknown)
            }
            return if (retry) getString(R.string.steam_signin_code_rejected, ask) else ask
        }
        return when (detail) {
            null -> getString(R.string.steam_signin_credentials_message)
            "password" -> getString(R.string.steam_signin_wrong_password)
            "RateLimitExceeded", "AccountLoginDeniedThrottle" -> getString(R.string.steam_signin_throttled)
            else -> getString(R.string.steam_signin_refused)
        }
    }

    /**
     * The JVM asks for credentials (detail is why the last ones were refused) or a Steam Guard code.
     * Nothing typed is kept: the password is cleared once handed over, and only the account name is
     * remembered, to save retyping it after a refusal.
     */
    private fun showSignInFormDialog(kind: String, detail: String?, retry: Boolean) {
        if (NativeBridge.signInCancelled()) return
        val shown = signInForm
        // The user's own tap already put the form up; the JVM's answer to it must not wipe what they typed.
        if (shown != null && shown.kind == kind && detail == null && !retry &&
            signInDialog?.isShowing == true && (shown.code ?: shown.password)?.isEnabled == true
        ) return
        shown?.username?.text?.toString()?.let { signInUsernameText = it }
        signInDialog?.dismiss()
        signInDialog = null
        signInImage = null

        val guard = kind.startsWith("guard")
        val pad = (SIGN_IN_PADDING_DP * resources.displayMetrics.density).toInt()
        fun field(hint: Int, type: Int, action: Int) = EditText(signInTheme).apply {
            setHint(hint)
            inputType = type
            imeOptions = action or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            maxLines = 1
        }
        val username = if (guard) null else field(
            R.string.steam_signin_username,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            EditorInfo.IME_ACTION_NEXT,
        ).apply {
            setAutofillHints(View.AUTOFILL_HINT_USERNAME)
            setText(signInUsernameText)
        }
        val password = if (guard) null else field(
            R.string.steam_signin_password,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_GO,
        ).apply { setAutofillHints(View.AUTOFILL_HINT_PASSWORD) }
        val code = if (!guard) null else field(
            R.string.steam_signin_code_hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            EditorInfo.IME_ACTION_GO,
        )
        val refused = retry || (!guard && detail != null)
        val message = TextView(signInTheme).apply {
            text = signInFormMessage(kind, detail, retry)
            if (refused) setTextColor(getColor(R.color.brand_error))
            setPadding(0, 0, 0, pad / 2)
        }
        val content = LinearLayout(signInTheme).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(message)
            username?.let(::addView)
            password?.let(::addView)
            code?.let(::addView)
        }
        val form = SignInForm(kind, message, username, password, code)
        signInForm = form
        signInDialog = AlertDialog.Builder(signInTheme)
            .setTitle(R.string.steam_signin_title)
            .setView(ScrollView(signInTheme).apply { addView(content) })
            .setCancelable(true)
            .setPositiveButton(if (guard) R.string.steam_signin_continue else R.string.steam_signin_submit, null)
            .setNeutralButton(R.string.steam_signin_use_qr, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> endSignIn() }
            .setOnCancelListener { endSignIn() }
            .create()
            .also { dialog ->
                dialog.setCanceledOnTouchOutside(false)
                dialog.show()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submitSignInForm(form, dialog) }
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { useQrSignIn() }
                val go = TextView.OnEditorActionListener { _, _, _ ->
                    submitSignInForm(form, dialog)
                    true
                }
                password?.setOnEditorActionListener(go)
                code?.setOnEditorActionListener(go)
                (code ?: if (signInUsernameText.isEmpty()) username else password)?.requestFocus()
            }
    }

    private fun submitSignInForm(form: SignInForm, dialog: AlertDialog) {
        if (form.code != null) {
            val code = form.code.text.toString().trim()
            if (code.isEmpty()) return
            NativeBridge.submitSignInGuardCode(code)
            form.message.setText(R.string.steam_signin_checking_code)
        } else {
            val username = form.username?.text?.toString()?.trim().orEmpty()
            val password = form.password?.text?.toString().orEmpty()
            if (username.isEmpty() || password.isEmpty()) {
                form.message.setText(R.string.steam_signin_enter_both)
                return
            }
            signInUsernameText = username
            NativeBridge.submitSignInCredentials(username, password)
            // Not kept past the hand-over: a refused attempt asks for it again.
            form.password?.text?.clear()
            form.message.setText(R.string.steam_signin_signing_in)
        }
        form.message.setTextColor(getColor(R.color.brand_text_secondary))
        listOfNotNull(form.username, form.password, form.code).forEach { it.isEnabled = false }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
    }

    /**
     * Straight to the Steam app. A plain VIEW of the https link goes to the default browser unless Steam is set to
     * open it, so the app is named; with it missing (or not handling the link) the link goes to whatever can open it.
     */
    private fun openSteamApp() {
        val link = Intent(Intent.ACTION_VIEW, Uri.parse(signInUrl))
        try {
            startActivity(Intent(link).setPackage(STEAM_PACKAGE))
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(link)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.steam_signin_no_app, Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val TAG = "GameActivity"

        private const val STEAM_PACKAGE = "com.valvesoftware.android.steam.community"

        private const val URL_RELAY_TIMEOUT_MS = 2_000
        private const val URL_RELAY_MAX_CHARS = 2_048

        // The QR is drawn at a whole number of pixels per module, so this is a ceiling, not the size.
        private const val SIGN_IN_QR_DP = 260
        private const val SIGN_IN_QR_MIN_DP = 160
        private const val SIGN_IN_CHROME_DP = 250
        private const val SIGN_IN_PADDING_DP = 20

        /** One line of at most [max] chars, or null if it is longer or the stream ends first. */
        internal fun readBoundedLine(reader: java.io.Reader, max: Int): String? {
            val line = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c < 0) return line.toString().takeIf { it.isNotEmpty() }
                if (c == '\n'.code) return line.toString()
                if (line.length >= max) return null
                line.append(c.toChar())
            }
        }

        // No boot status change for this long means the game is not starting.
        private const val BOOT_STALL_MS = 180_000L
        private const val MEMORY_LOG_INTERVAL_MS = 60_000L

        // Abstract-namespace socket the xdg-open shim relays URLs over. Must match
        // SOCK_NAME in cpp/xdgopen.c byte-for-byte.
        const val URL_SOCKET_NAME = "com.skarm.launcher.xdgopen"

        // How long the "tap again to open" confirmation stays armed, roughly the
        // lifetime of the Toast prompt.
        const val URL_CONFIRM_WINDOW_MS = 3000L

        // Repositionable chrome-button positions (fractions of the surface),
        // persisted per button. The defaults are fixed centres on ESC's line, so the row reads
        // ESC, gear, Show Controls, combat buttons, keyboard (the iOS port holds the same numbers, GameViewController.m).
        private const val CHROME_PREFS = "game_chrome_prefs"
        private const val CHROME_LAYOUT_VERSION_KEY = "layout_version"
        private const val CHROME_LAYOUT_VERSION = 5
        private const val CHROME_Y = 0.05f
        private const val CHROME_GEAR_X = 0.2553f
        private const val CHROME_CONTROLS_X = 0.3058f
        private const val CHROME_COMBAT_X = 0.3563f
        private const val CHROME_KEYBOARD_X = 0.4068f

        // Movement past this many pixels turns a chrome-button press into a drag
        // rather than a tap.
        private const val CHROME_DRAG_SLOP = 20f

        // Mirrors the action codes in NativeBridge.onTouchEvent / sklauncher.c
        const val TOUCH_DOWN = 0
        const val TOUCH_MOVE = 1
        const val TOUCH_UP = 2

        // GLFW standard gamepad layout — button indices.
        const val GP_BTN_A = 0
        const val GP_BTN_B = 1
        const val GP_BTN_X = 2
        const val GP_BTN_Y = 3
        const val GP_BTN_LEFT_BUMPER = 4
        const val GP_BTN_RIGHT_BUMPER = 5
        const val GP_BTN_BACK = 6
        const val GP_BTN_START = 7
        const val GP_BTN_GUIDE = 8
        const val GP_BTN_LEFT_THUMB = 9
        const val GP_BTN_RIGHT_THUMB = 10
        const val GP_BTN_DPAD_UP = 11
        const val GP_BTN_DPAD_RIGHT = 12
        const val GP_BTN_DPAD_DOWN = 13
        const val GP_BTN_DPAD_LEFT = 14

        // GLFW standard gamepad layout — axis indices.
        const val GP_AXIS_LEFT_X = 0
        const val GP_AXIS_LEFT_Y = 1
        const val GP_AXIS_RIGHT_X = 2
        const val GP_AXIS_RIGHT_Y = 3
        const val GP_AXIS_LTRIGGER = 4
        const val GP_AXIS_RTRIGGER = 5

        const val AXIS_DEADZONE = 0.15f

        /** Maps an Android gamepad keycode to a GLFW button index, or -1. */
        fun gamepadButtonIndex(keyCode: Int): Int = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> GP_BTN_A
            KeyEvent.KEYCODE_BUTTON_B -> GP_BTN_B
            KeyEvent.KEYCODE_BUTTON_X -> GP_BTN_X
            KeyEvent.KEYCODE_BUTTON_Y -> GP_BTN_Y
            KeyEvent.KEYCODE_BUTTON_L1 -> GP_BTN_LEFT_BUMPER
            KeyEvent.KEYCODE_BUTTON_R1 -> GP_BTN_RIGHT_BUMPER
            KeyEvent.KEYCODE_BUTTON_SELECT -> GP_BTN_BACK
            KeyEvent.KEYCODE_BUTTON_START -> GP_BTN_START
            KeyEvent.KEYCODE_BUTTON_MODE -> GP_BTN_GUIDE
            KeyEvent.KEYCODE_BUTTON_THUMBL -> GP_BTN_LEFT_THUMB
            KeyEvent.KEYCODE_BUTTON_THUMBR -> GP_BTN_RIGHT_THUMB
            KeyEvent.KEYCODE_DPAD_UP -> GP_BTN_DPAD_UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> GP_BTN_DPAD_RIGHT
            KeyEvent.KEYCODE_DPAD_DOWN -> GP_BTN_DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> GP_BTN_DPAD_LEFT
            else -> -1
        }

        /**
         * Maps an Android keycode to a GLFW keycode, or -1 if unmapped. GLFW
         * letter/digit keycodes are uppercase-ASCII; named keys use GLFW's 256+
         * range. Covers gameplay + text-editing keys; printable chars themselves
         * arrive separately via unicodeChar so layout/shift is handled for us.
         */
        fun glfwKeyCode(keyCode: Int): Int = when (keyCode) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
                'A'.code + (keyCode - KeyEvent.KEYCODE_A)
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
                '0'.code + (keyCode - KeyEvent.KEYCODE_0)
            KeyEvent.KEYCODE_SPACE -> 32
            KeyEvent.KEYCODE_APOSTROPHE -> 39
            KeyEvent.KEYCODE_COMMA -> 44
            KeyEvent.KEYCODE_MINUS -> 45
            KeyEvent.KEYCODE_PERIOD -> 46
            KeyEvent.KEYCODE_SLASH -> 47
            KeyEvent.KEYCODE_SEMICOLON -> 59
            KeyEvent.KEYCODE_EQUALS -> 61
            KeyEvent.KEYCODE_LEFT_BRACKET -> 91
            KeyEvent.KEYCODE_BACKSLASH -> 92
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 93
            KeyEvent.KEYCODE_GRAVE -> 96
            KeyEvent.KEYCODE_ESCAPE -> 256
            KeyEvent.KEYCODE_ENTER -> 257
            KeyEvent.KEYCODE_NUMPAD_ENTER -> 257
            KeyEvent.KEYCODE_TAB -> 258
            KeyEvent.KEYCODE_DEL -> 259 // GLFW_KEY_BACKSPACE
            KeyEvent.KEYCODE_INSERT -> 260
            KeyEvent.KEYCODE_FORWARD_DEL -> 261 // GLFW_KEY_DELETE
            KeyEvent.KEYCODE_DPAD_RIGHT -> 262
            KeyEvent.KEYCODE_DPAD_LEFT -> 263
            KeyEvent.KEYCODE_DPAD_DOWN -> 264
            KeyEvent.KEYCODE_DPAD_UP -> 265
            KeyEvent.KEYCODE_PAGE_UP -> 266
            KeyEvent.KEYCODE_PAGE_DOWN -> 267
            KeyEvent.KEYCODE_MOVE_HOME -> 268
            KeyEvent.KEYCODE_MOVE_END -> 269
            KeyEvent.KEYCODE_SHIFT_LEFT -> 340
            KeyEvent.KEYCODE_CTRL_LEFT -> 341
            KeyEvent.KEYCODE_ALT_LEFT -> 342
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 344
            KeyEvent.KEYCODE_CTRL_RIGHT -> 345
            KeyEvent.KEYCODE_ALT_RIGHT -> 346
            KeyEvent.KEYCODE_META_LEFT -> 343
            KeyEvent.KEYCODE_META_RIGHT -> 347

            KeyEvent.KEYCODE_F1 -> 290
            KeyEvent.KEYCODE_F2 -> 291
            KeyEvent.KEYCODE_F3 -> 292
            KeyEvent.KEYCODE_F4 -> 293
            KeyEvent.KEYCODE_F5 -> 294
            KeyEvent.KEYCODE_F6 -> 295
            KeyEvent.KEYCODE_F7 -> 296
            KeyEvent.KEYCODE_F8 -> 297
            KeyEvent.KEYCODE_F9 -> 298
            KeyEvent.KEYCODE_F10 -> 299
            KeyEvent.KEYCODE_F11 -> 300
            KeyEvent.KEYCODE_F12 -> 301

            KeyEvent.KEYCODE_CAPS_LOCK -> 280
            KeyEvent.KEYCODE_SCROLL_LOCK -> 281
            KeyEvent.KEYCODE_NUM_LOCK -> 282
            KeyEvent.KEYCODE_SYSRQ -> 283
            KeyEvent.KEYCODE_BREAK -> 284

            KeyEvent.KEYCODE_NUMPAD_0 -> 320
            KeyEvent.KEYCODE_NUMPAD_1 -> 321
            KeyEvent.KEYCODE_NUMPAD_2 -> 322
            KeyEvent.KEYCODE_NUMPAD_3 -> 323
            KeyEvent.KEYCODE_NUMPAD_4 -> 324
            KeyEvent.KEYCODE_NUMPAD_5 -> 325
            KeyEvent.KEYCODE_NUMPAD_6 -> 326
            KeyEvent.KEYCODE_NUMPAD_7 -> 327
            KeyEvent.KEYCODE_NUMPAD_8 -> 328
            KeyEvent.KEYCODE_NUMPAD_9 -> 329
            KeyEvent.KEYCODE_NUMPAD_DOT -> 330
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 331
            KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 332
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 333
            KeyEvent.KEYCODE_NUMPAD_ADD -> 334
            KeyEvent.KEYCODE_NUMPAD_EQUALS -> 336
            else -> -1
        }

        /** Android meta bits -> GLFW modifier bits, matching iOS's glfw_modifiers(). */
        fun glfwModifiers(metaState: Int): Int {
            var mods = 0
            if (metaState and KeyEvent.META_SHIFT_ON != 0) mods = mods or 0x0001
            if (metaState and KeyEvent.META_CTRL_ON != 0) mods = mods or 0x0002
            if (metaState and KeyEvent.META_ALT_ON != 0) mods = mods or 0x0004
            if (metaState and KeyEvent.META_META_ON != 0) mods = mods or 0x0008
            if (metaState and KeyEvent.META_CAPS_LOCK_ON != 0) mods = mods or 0x0010
            if (metaState and KeyEvent.META_NUM_LOCK_ON != 0) mods = mods or 0x0020
            return mods
        }
    }
}

private const val FPS_WINDOW_MS = 500L
