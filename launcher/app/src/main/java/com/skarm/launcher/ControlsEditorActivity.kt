package com.skarm.launcher

import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import com.skarm.launcher.databinding.ActivityControlsEditorBinding
import com.skarm.launcher.touch.TouchControlOverlay

/**
 * The same overlay the game uses, in edit mode over a plain backdrop, so controls can be arranged without booting the
 * JVM. Landscape, because layouts are percentages of the landscape surface; full-screen without insets, as the game
 * hosts it ("avoid screen edges" applies to its surface only).
 */
class ControlsEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityControlsEditorBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityControlsEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        enableImmersiveMode()

        // After layout: the overlay positions controls from its measured bounds, so earlier would arrange them against zero.
        val overlay = binding.touchOverlay
        val openSettings = intent.getBooleanExtra(EXTRA_SETTINGS_PAGE, false)
        overlay.alwaysShowControls()
        overlay.doOnLayout {
            if (!overlay.isEditing) overlay.toggleEditMode()
            if (openSettings) overlay.showPage(TouchControlOverlay.EditorPage.SETTINGS)
        }

        // Created here, not lazily: file pickers register with this Activity's result registry before STARTED.
        val layoutLibrary = LayoutLibraryController(this, overlay)
        overlay.layoutLibraryRequestListener = { layoutLibrary.show() }

        binding.btnDone.setOnClickListener { finishEditing() }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = finishEditing()
            },
        )
    }

    /** Leaving edit mode writes the layout, so it must happen once before the activity goes, however the user leaves. */
    private fun finishEditing() {
        if (binding.touchOverlay.isEditing) binding.touchOverlay.toggleEditMode()
        finish()
    }

    override fun onPause() {
        // Save on the way out for paths that skip finishEditing (recents, a call, Home).
        if (!isFinishing && binding.touchOverlay.isEditing) {
            binding.touchOverlay.toggleEditMode()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // ...and back in, or the editor returns as an inert play-mode overlay.
        val overlay = binding.touchOverlay
        if (!overlay.isEditing) {
            overlay.doOnLayout { if (!overlay.isEditing) overlay.toggleEditMode() }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    private fun enableImmersiveMode() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        /** Open on the Settings page instead of the Edit page (the launcher's Graphics Settings). */
        const val EXTRA_SETTINGS_PAGE = "com.skarm.launcher.SETTINGS_PAGE"
    }
}
