package com.skarm.launcher

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/** Invisible 1px view that receives IME input for SK, which draws its own text fields; the SurfaceView cannot host an InputConnection without subclassing. */
class ImeBridgeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // VISIBLE_PASSWORD: no composing region, so the IME commits each character directly. Action Done maps to Enter so login forms submit.
        outAttrs.inputType =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return SkInputConnection(this)
    }
}

/** Printable text as key press, char, key release (as a desktop keyboard sends it); backspace/enter/delete as key transitions. No local Editable: SK owns the text-field state. */
private class SkInputConnection(view: View) : BaseInputConnection(view, false) {

    // Code points typed for the IME's current composing text; a swipe or CJK keyboard resends the whole word each time.
    private var composingLength = 0

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        replaceComposing(text)
        composingLength = 0
        return true
    }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        replaceComposing(text)
        composingLength = text?.let { Character.codePointCount(it, 0, it.length) } ?: 0
        return true
    }

    override fun finishComposingText(): Boolean {
        composingLength = 0
        return true
    }

    private fun replaceComposing(text: CharSequence?) {
        repeat(composingLength) { tapKey(GLFW_KEY_BACKSPACE) }
        text?.codePoints()?.forEach { if (it == '\n'.code || it == '\r'.code) tapKey(GLFW_KEY_ENTER) else typeChar(it) }
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        repeat(beforeLength) { tapKey(GLFW_KEY_BACKSPACE) }
        repeat(afterLength) { tapKey(GLFW_KEY_DELETE) }
        return true
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> tapKey(GLFW_KEY_BACKSPACE)

            KeyEvent.KEYCODE_FORWARD_DEL -> tapKey(GLFW_KEY_DELETE)

            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> tapKey(GLFW_KEY_ENTER)

            else -> {
                val u = event.unicodeChar
                if (u != 0) typeChar(u)
            }
        }
        return true
    }

    override fun performEditorAction(editorAction: Int): Boolean {
        tapKey(GLFW_KEY_ENTER) // Done/Go/Send -> submit
        return true
    }

    /**
     * The game's text fields act on text (a live search) at key release; the character alone shows up but does nothing until
     * Enter or Backspace. Text with no key (accents, emoji) goes as the character only.
     */
    private fun typeChar(codePoint: Int) {
        val key = GlfwKeys.keyFor(codePoint)
        if (key == GlfwKeys.UNKNOWN) {
            NativeBridge.onCharInput(codePoint)
            return
        }
        val mods = if (GlfwKeys.shifted(codePoint)) GlfwKeys.MOD_SHIFT else 0
        NativeBridge.onKeyEvent(key, 1, mods)
        NativeBridge.onCharInput(codePoint)
        NativeBridge.onKeyEvent(key, 0, mods)
    }

    private fun tapKey(glfwKey: Int) {
        NativeBridge.onKeyEvent(glfwKey, 1, 0)
        NativeBridge.onKeyEvent(glfwKey, 0, 0)
    }

    private companion object {
        // GLFW keycodes (mirror sklauncher.c / GameActivity.glfwKeyCode).
        const val GLFW_KEY_ENTER = 257
        const val GLFW_KEY_BACKSPACE = 259
        const val GLFW_KEY_DELETE = 261
    }
}
