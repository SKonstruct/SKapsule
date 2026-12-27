package com.skarm.launcher

import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.animation.doOnEnd
import androidx.core.os.LocaleListCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.progressindicator.CircularProgressIndicatorSpec
import com.google.android.material.progressindicator.IndeterminateDrawable
import com.skarm.launcher.databinding.ActivityLauncherBinding
import com.skarm.launcher.databinding.ItemNewsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt
import kotlin.random.Random

/** Launcher home: web or Steam login; buttons stay disabled until the JRE is unpacked. */
class LauncherActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLauncherBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds only: adb start with the editor's class name, for testing the pack's tools. Silverweave goes the way its button does.
        intent.getStringExtra(EXTRA_EDITOR_CLASS)?.takeIf { applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
            ?.let { editor ->
                window.decorView.post { if (editor == EditorsPack.SILVERWEAVE) openSilverweave() else startEditor(editor) }
            }
        // The launcher's own splash (below) starts from the same picture, so the system one just ends.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) splashScreen.setOnExitAnimationListener { it.remove() }
        binding = ActivityLauncherBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (savedInstanceState == null && LauncherSplash.shouldPlay()) {
            splash = LauncherSplash(this, binding.root, binding.titleLogo, binding.title).also { it.start() }
        }

        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "1.0.0"
        }
        binding.title.text = "SKapsule v$ver"

        binding.btnDonate.setOnClickListener { openUrl(DONATE_URL) }
        setupCredit()

        binding.btnOptions.setOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.END)
        }

        val originalPaddingTop = binding.sidebarContentLayout.paddingTop
        val originalPaddingBottom = binding.sidebarContentLayout.paddingBottom
        val originalPaddingLeft = binding.sidebarContentLayout.paddingLeft
        val originalPaddingRight = binding.sidebarContentLayout.paddingRight
        val sidebarWidth = binding.sidebar.layoutParams.width
        val home = binding.btnOptions.parent as View
        val homePadding = Rect(home.paddingLeft, home.paddingTop, home.paddingRight, home.paddingBottom)

        ViewCompat.setOnApplyWindowInsetsListener(binding.sidebarContentLayout) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())

            val topInset = maxOf(systemBars.top, cutout.top)
            // A tall status bar would lie over the gear and take its taps; in landscape the camera hole sits at a side.
            home.setPadding(
                maxOf(homePadding.left, systemBars.left, cutout.left),
                maxOf(homePadding.top, topInset),
                maxOf(homePadding.right, systemBars.right, cutout.right),
                maxOf(homePadding.bottom, systemBars.bottom, cutout.bottom),
            )
            // The drawer opens from the end edge, so only that edge's inset applies: the other side's (a camera cutout
            // on the left in landscape) is nowhere near it and would only indent the content.
            val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val leftInset = if (rtl) maxOf(systemBars.left, cutout.left) else 0
            val rightInset = if (rtl) 0 else maxOf(systemBars.right, cutout.right)

            view.setPadding(
                originalPaddingLeft + leftInset,
                originalPaddingTop + topInset,
                originalPaddingRight + rightInset,
                originalPaddingBottom, // runs to the bottom edge: no safe-area padding under the last row
            )
            // Wider by that inset, so the rows keep their room; part of the home screen always stays tappable.
            binding.sidebar.updateLayoutParams {
                width = minOf(sidebarWidth + leftInset + rightInset, resources.displayMetrics.widthPixels * 85 / 100)
            }
            insets
        }

        val launcherPrefs = getSharedPreferences("launcher_prefs", MODE_PRIVATE)

        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            val button = when (checkedId) {
                R.id.btn_mode_steam -> binding.btnModeSteam
                R.id.btn_mode_web -> binding.btnModeWeb
                else -> return@addOnButtonCheckedListener
            }
            if (isChecked) {
                button.textSize = 15f
                button.setTypeface(null, android.graphics.Typeface.BOLD)
                button.setBackgroundColor(getColor(R.color.sk_pink))
                button.setTextColor(android.graphics.Color.WHITE)
                val mode = if (checkedId == R.id.btn_mode_steam) "Steam" else "Web"
                launcherPrefs.edit().putString("login_mode", mode).apply()
            } else {
                button.textSize = 13f
                button.setTypeface(null, android.graphics.Typeface.NORMAL)
                button.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                button.setTextColor(android.graphics.Color.parseColor("#A0A0A0"))
            }
        }

        val savedMode = launcherPrefs.getString("login_mode", "Web")
        if (savedMode == "Steam") {
            binding.modeToggleGroup.check(R.id.btn_mode_steam)
            binding.btnModeSteam.textSize = 15f
            binding.btnModeSteam.setTypeface(null, android.graphics.Typeface.BOLD)
            binding.btnModeSteam.setBackgroundColor(getColor(R.color.sk_pink))
            binding.btnModeSteam.setTextColor(android.graphics.Color.WHITE)
            binding.btnModeWeb.textSize = 13f
            binding.btnModeWeb.setTypeface(null, android.graphics.Typeface.NORMAL)
            binding.btnModeWeb.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            binding.btnModeWeb.setTextColor(android.graphics.Color.parseColor("#A0A0A0"))
        } else {
            binding.modeToggleGroup.check(R.id.btn_mode_web)
            binding.btnModeWeb.textSize = 15f
            binding.btnModeWeb.setTypeface(null, android.graphics.Typeface.BOLD)
            binding.btnModeWeb.setBackgroundColor(getColor(R.color.sk_pink))
            binding.btnModeWeb.setTextColor(android.graphics.Color.WHITE)
            binding.btnModeSteam.textSize = 13f
            binding.btnModeSteam.setTypeface(null, android.graphics.Typeface.NORMAL)
            binding.btnModeSteam.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            binding.btnModeSteam.setTextColor(android.graphics.Color.parseColor("#A0A0A0"))
        }

        binding.btnLaunch.setOnClickListener {
            val checkedId = binding.modeToggleGroup.checkedButtonId
            val mode = if (checkedId == R.id.btn_mode_steam) LoginMode.Steam else LoginMode.Web
            if (mode == LoginMode.Steam && ServerStore.selected(this) == null) {
                onPlaySteam()
            } else {
                launchGame(LoginMode.Web)
            }
        }

        binding.sidebarBtnShareLogs.setOnClickListener { LogExporter.captureAndShare(this) }
        binding.sidebarBtnMods.setOnClickListener { startActivity(Intent(this, ModsActivity::class.java)) }
        binding.sidebarBtnSilverweave.setOnClickListener { openSilverweave() }
        // No Apply button: the mods are applied by themselves when the folder changes (syncModsIfNeeded).
        binding.sidebarBtnResetGame.setOnClickListener { resetGameFiles() }
        binding.sidebarBtnOpenFolder.setOnClickListener { openFolder() }
        binding.sidebarBtnEditControls.setOnClickListener { openControlsEditor() }
        binding.sidebarBtnGraphicsSettings.setOnClickListener { openControlsEditor(settingsPage = true) }
        binding.sidebarBtnWebsites.setOnClickListener { startActivity(Intent(this, WebToolsActivity::class.java)) }
        binding.sidebarBtnCheckUpdates.setOnClickListener { checkForUpdateNow() }
        binding.sidebarBtnGithub.setOnClickListener { openUrl("https://github.com/SKonstruct/SKapsule") }
        binding.sidebarBtnLanguage.setOnClickListener { showLanguageDialog() }
        binding.sidebarBtnDiscord.setOnClickListener { openUrl("https://dankware.alwaysdata.net/discord") }
        binding.sidebarBtnLogout.setOnClickListener { onLogout() }
        binding.sidebarBtnWebAccount.setOnClickListener { editWebAccount() }
        binding.serverPick.setOnClickListener { showServers() }
        binding.serverAction.setOnClickListener { editServer(ServerStore.selected(this)) }
        showSelectedServer()

        val crashSwitch = binding.switchCrashReporting
        crashSwitch.isChecked = CrashReporting.isEnabled(this)
        crashSwitch.setOnCheckedChangeListener { _, isChecked ->
            CrashReporting.setEnabled(this, isChecked)
        }

        setUpGraphicsSettings()

        binding.btnRamMinus.setOnClickListener { stepRam(-RamSettings.STEP_MB) }
        binding.btnRamPlus.setOnClickListener { stepRam(RamSettings.STEP_MB) }
        refreshRam()

        // A crashed previous session left a dump: offer to share it once per launch (the button stays available).
        LogExporter.unseenCrash(this)?.let { crash ->
            LogExporter.markCrashSeen(this, crash)
            AlertDialog.Builder(this)
                .setMessage(R.string.share_logs_crash_found)
                .setPositiveButton(R.string.share_logs) { _, _ -> LogExporter.share(this, crash) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        binding.subtitle.setOnClickListener {
            if (ServerStore.selected(this) == null) showPlayerCountBreakdown()
        }
        fetchPlayerCount()
        fetchNews()
        checkForUpdate()
        ensureRuntime()
    }

    /** Share Logs needs something to send: a launch this install or a crash dump. Re-checked on resume (:game writes the marker). */
    override fun onDestroy() {
        splash?.cancel()
        super.onDestroy()
    }

    private val effects: EventEffects = EventEffects(this, onPowerSave = ::refreshGraphicsSettings) { glass ->
        effects.glass(binding.serverSelector, 24f, R.drawable.bg_server_selector)
        // Inset to the buttons' own outline, which already draws the edge.
        effects.glass(binding.modeToggleGroup, 20f, 0, insetDp = 4f, outline = false)
        effects.cap(binding.btnLaunch, 26f)
        effects.cap(binding.btnDonate, 22f)
        effects.cap(binding.newsCard, 12f)
    }

    override fun onPause() {
        effects.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        effects.resume()
        refreshGraphicsSettings()
        setLaunchButtonLoading(false)
        // The game process can have found damaged files and invalidated them; repair before
        // the next Play rather than failing the same way again.
        ensureRuntime()
        syncModsIfNeeded()
        val hasLogs = LogExporter.wasLaunchAttempted(this) || LogExporter.latestCrash(this) != null
        binding.sidebarBtnShareLogs.isEnabled = hasLogs

        val showLogout = FrenchpressInstaller.credFile(this).exists()
        binding.sidebarBtnLogout.visibility = if (showLogout) View.VISIBLE else View.GONE
        binding.sidebarDividerLogout.visibility = if (showLogout) View.VISIBLE else View.GONE
    }

    private fun openFolder() {
        val authority = "$packageName.documents"
        // Straight into the system Files app, on the game folder. Naming its package skips the
        // "open with" sheet that an unaddressed intent brings up; the document id is the folder's path.
        val folderUri = android.provider.DocumentsContract.buildDocumentUri(authority, filesDir.absolutePath)
        for (filesApp in FILES_APPS) {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(folderUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
                        setPackage(filesApp)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    },
                )
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // Not on this device (AOSP and Google builds name it differently); try the next.
            } catch (_: SecurityException) {
            }
        }
        try {
            val rootUri = android.provider.DocumentsContract.buildRootUri(authority, filesDir.absolutePath)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(rootUri, "vnd.android.document/root")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            try {
                val fallbackIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    val rootUri = android.provider.DocumentsContract.buildRootUri(authority, filesDir.absolutePath)
                    putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, rootUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
                startActivity(fallbackIntent)
            } catch (ex: Exception) {
                Toast.makeText(this, R.string.toast_folder_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Guarded on the game being alive: :game keeps its own SharedPreferences cache and in-memory layout, rewritten wholesale
     * when its editor closes, so editing in both silently loses one set. The launcher cannot end that process
     * (killBackgroundProcesses needs a permission with no other use), so the choice is the user's.
     */
    private fun openControlsEditor(settingsPage: Boolean = false) {
        val editor = Intent(this, ControlsEditorActivity::class.java)
            .putExtra(ControlsEditorActivity.EXTRA_SETTINGS_PAGE, settingsPage)
        if (!isGameProcessRunning()) {
            startActivity(editor)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.editor_game_running_title)
            .setMessage(R.string.editor_game_running_message)
            .setPositiveButton(R.string.editor_edit_anyway) { _, _ -> startActivity(editor) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun isGameProcessRunning(): Boolean {
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        // Own processes are always visible to us, whatever the package visibility rules.
        return am.runningAppProcesses.orEmpty().any {
            it.processName == "$packageName:game" &&
                it.importance < android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE
        }
    }

    /** BCP 47 tags with each language's own name. Keep in step with `res/values-*`. */
    private val languages by lazy {
        listOf(
            "en" to R.string.language_name_en, "ar" to R.string.language_name_ar, "de" to R.string.language_name_de,
            "es" to R.string.language_name_es, "et" to R.string.language_name_et, "fr" to R.string.language_name_fr,
            "it" to R.string.language_name_it, "ja" to R.string.language_name_ja, "pl" to R.string.language_name_pl,
            "pt-BR" to R.string.language_name_pt_br, "ru" to R.string.language_name_ru,
            "zh-CN" to R.string.language_name_zh_cn, "zh-TW" to R.string.language_name_zh_tw,
        )
    }

    private fun showLanguageDialog() {
        val names = listOf(getString(R.string.language_follow_system)) + languages.map { getString(it.second) }
        val current = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val checked = languages.indexOfFirst { it.first.equals(current, ignoreCase = true) }.let { if (it < 0) 0 else it + 1 }
        AlertDialog.Builder(this)
            .setTitle(R.string.sidebar_language)
            .setSingleChoiceItems(names.toTypedArray(), checked) { dialog, which ->
                val tags = if (which == 0) "" else languages[which - 1].first
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags))
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** The heart is brand pink and both names are links; 12sp grey, quiet but on the screen every player sees. */
    private fun setupCredit() {
        val built = getString(R.string.credit_built_with)
        val text = built + "\n" + getString(R.string.credit_try_skradle)
        val styled = SpannableString(text)
        val heart = text.indexOf('\u2665')
        if (heart >= 0) {
            // The string follows the heart with U+FE0E (text style), so it takes the colour instead of the red emoji.
            styled.setSpan(
                ForegroundColorSpan(getColor(R.color.sk_pink)), heart, minOf(heart + 2, text.length),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        fun link(name: String, from: Int, url: String) {
            val start = text.indexOf(name, from)
            if (start < 0) return
            styled.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) = openUrl(url)
                    override fun updateDrawState(ds: TextPaint) {
                        ds.color = getColor(R.color.brand_pink_text)
                        ds.isUnderlineText = true
                    }
                },
                start, start + name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        link("SirDank", 0, CREDIT_URL)
        link("SKradle", built.length, SKRADLE_URL)
        binding.credit.text = styled
        binding.credit.movementMethod = LinkMovementMethod.getInstance()
        binding.credit.highlightColor = Color.TRANSPARENT
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.toast_no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    private fun editWebAccount() {
        val saved = WebAccountStore.load(this)
        val pad = (resources.displayMetrics.density * 20).toInt()
        val limit = android.text.InputFilter.LengthFilter(WebAccountStore.MAX_LENGTH)
        val userField = EditText(this).apply {
            hint = getString(R.string.web_account_username)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(limit)
            setText(saved?.username.orEmpty())
        }
        val passField = EditText(this).apply {
            hint = getString(
                if (saved != null) R.string.web_account_password_saved else R.string.web_account_password,
            )
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(limit)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(userField)
            addView(passField)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.web_account_title)
            .setMessage(R.string.web_account_message)
            .setView(layout)
            .setPositiveButton(R.string.web_account_save, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (saved != null) {
            builder.setNeutralButton(R.string.web_account_clear) { _, _ ->
                WebAccountStore.clear(this)
                Toast.makeText(this, R.string.web_account_removed, Toast.LENGTH_SHORT).show()
            }
        }
        val dialog = builder.show()
        // Overridden after show() so a missing field keeps the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val user = userField.text.toString().trim()
            val typed = passField.text.toString()
            val pass = typed.ifEmpty { saved?.password.orEmpty() }
            if (user.isEmpty() || pass.isEmpty()) {
                Toast.makeText(this, R.string.web_account_incomplete, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ok = WebAccountStore.save(this, WebAccountStore.Account(user, pass))
            Toast.makeText(
                this,
                if (ok) R.string.web_account_saved else R.string.web_account_save_failed,
                Toast.LENGTH_SHORT,
            ).show()
            if (ok) dialog.dismiss()
        }
    }

    /**
     * Steam sign-in belongs to Official, so a private server hides the Web/Steam switch and Play uses Web; the saved choice is kept.
     */
    private fun showSelectedServer() {
        val server = ServerStore.selected(this)
        val name = server?.name ?: getString(R.string.servers_official)
        binding.serverName.text = name
        binding.serverPick.contentDescription = getString(R.string.servers_pick_description, name)
        binding.serverAction.setImageResource(if (server == null) R.drawable.ic_add else R.drawable.ic_edit)
        binding.serverAction.contentDescription = getString(if (server == null) R.string.servers_add else R.string.servers_edit)
        binding.modeToggleGroup.visibility = if (server == null) View.VISIBLE else View.GONE
        // The player count is Official's.
        binding.subtitle.text = if (server == null && playerTotal > 0) {
            getString(R.string.subtitle_player_count, playerTotal)
        } else {
            getString(R.string.subtitle_android)
        }
    }

    private fun showServers() {
        val servers = ServerStore.list(this)
        val names = (listOf(getString(R.string.servers_official)) + servers.map { it.name }).toTypedArray()
        val selectedId = ServerStore.selected(this)?.id
        AlertDialog.Builder(this)
            .setTitle(R.string.servers_title)
            .setSingleChoiceItems(names, servers.indexOfFirst { it.id == selectedId } + 1) { dialog, which ->
                ServerStore.select(this, servers.getOrNull(which - 1)?.id)
                showSelectedServer()
                dialog.dismiss()
            }
            .setNeutralButton(R.string.servers_add) { _, _ -> editServer(null) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun editServer(existing: ServerStore.Server?) {
        val pad = (resources.displayMetrics.density * 20).toInt()
        fun field(hint: Int, value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            setHint(hint)
            inputType = InputType.TYPE_CLASS_TEXT or type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS // a variation without the class is not a password field
            setText(value)
        }
        val name = field(R.string.servers_name, existing?.name.orEmpty())
        val host = field(R.string.servers_host, existing?.host.orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        val port = field(R.string.servers_port, (existing?.port ?: ServerConnection.OFFICIAL_PORT).toString(), InputType.TYPE_CLASS_NUMBER)
        val key = field(R.string.servers_key, existing?.publicKey.orEmpty())
        val client = field(R.string.servers_client_url, existing?.clientUrl.orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        val content = field(R.string.servers_content_url, existing?.contentUrl.orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        val savedLogin = existing?.let { ServerStore.credentials(this, it.id) }
        val limit = android.text.InputFilter.LengthFilter(WebAccountStore.MAX_LENGTH)
        val user = field(R.string.servers_username, savedLogin?.username.orEmpty()).apply { filters = arrayOf(limit) }
        val pass = field(
            if (savedLogin != null) R.string.servers_password_saved else R.string.servers_password,
            "",
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
        ).apply { filters = arrayOf(limit) }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            listOf(name, host, port, key, client, content, user, pass).forEach { addView(it) }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) R.string.servers_add else R.string.servers_edit)
            .setMessage(R.string.servers_form_message)
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton(R.string.web_account_save, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (existing != null) {
            builder.setNeutralButton(R.string.servers_delete) { _, _ ->
                ServerStore.delete(this, existing.id)
                showSelectedServer()
            }
        }
        val dialog = builder.show()
        // Overridden after show() so a bad field keeps the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val candidate = ServerStore.Server(
                id = existing?.id ?: ServerStore.newId(),
                name = name.text.toString().trim(),
                host = host.text.toString().trim(),
                port = port.text.toString().trim().toIntOrNull() ?: 0,
                publicKey = key.text.toString().trim(),
                clientUrl = client.text.toString().trim(),
                contentUrl = content.text.toString().trim(),
            )
            val problem = ServerStore.validate(candidate, ServerStore.list(this))
            if (problem != null) {
                Toast.makeText(this, serverProblemText(problem), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val login = user.text.toString().trim()
            val typed = pass.text.toString()
            val password = typed.ifEmpty { savedLogin?.password.orEmpty() }
            // A username needs a password and the other way round; both blank means no saved login.
            if ((login.isEmpty() && typed.isNotEmpty()) || (login.isNotEmpty() && password.isEmpty()) || '\n' in login + typed) {
                Toast.makeText(this, R.string.servers_err_login, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ServerStore.save(this, candidate)
            val saved = ServerStore.saveCredentials(
                this, candidate.id, if (login.isEmpty()) null else WebAccountStore.Account(login, password),
            )
            if (!saved) Toast.makeText(this, R.string.web_account_save_failed, Toast.LENGTH_SHORT).show()
            // A server you just added or edited is the one you mean to play on.
            ServerStore.select(this, candidate.id)
            showSelectedServer()
            dialog.dismiss()
        }
    }

    private fun serverProblemText(problem: ServerStore.Problem): Int = when (problem) {
        ServerStore.Problem.NAME -> R.string.servers_err_name
        ServerStore.Problem.DUPLICATE -> R.string.servers_err_duplicate
        ServerStore.Problem.HOST -> R.string.servers_err_host
        ServerStore.Problem.PORT -> R.string.servers_err_port
        ServerStore.Problem.KEY -> R.string.servers_err_key
        ServerStore.Problem.URL -> R.string.servers_err_url
    }

    private fun onLogout() {
        AlertDialog.Builder(this)
            .setMessage(R.string.logout_confirm_message)
            .setPositiveButton(R.string.logout_confirm_yes) { _, _ ->
                FrenchpressInstaller.clearLogin(this)
                binding.sidebarBtnLogout.visibility = View.GONE
                binding.sidebarDividerLogout.visibility = View.GONE
                Toast.makeText(this, R.string.toast_logged_out, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private var ownsRuntimeInstall = false

    private fun ensureRuntime() {
        // onResume follows onCreate: this instance's own install is already on screen, and waiting would re-run it after a failure.
        // onResume has just switched Launch back on, and a game started now would find half its files.
        if (installingRuntime && ownsRuntimeInstall) {
            setButtonsEnabled(false)
            return
        }
        if (installingRuntime) {
            // Another instance of this screen (recreated mid-install) owns the job. Wait for it
            // instead of starting a second extraction over the same directory.
            setButtonsEnabled(false)
            binding.setupGroup.visibility = View.VISIBLE
            lifecycleScope.launch {
                while (installingRuntime) delay(500)
                ensureRuntime()
            }
            return
        }
        val jreReady = JreInstaller.isInstalled(this)
        val lwjglReady = LwjglInstaller.isInstalled(this)
        val skBootstrapped = SkInstaller.isBootstrapped(this)
        if (jreReady && lwjglReady && skBootstrapped) {
            Log.i(TAG, "Runtime already installed (jre=$jreReady lwjgl=$lwjglReady sk=$skBootstrapped)")
            setButtonsEnabled(true)
            return
        }

        setButtonsEnabled(false)
        binding.setupGroup.visibility = View.VISIBLE
        binding.setupStatus.text = getString(R.string.setup_starting)
        binding.setupSpinner.visibility = View.VISIBLE
        installingRuntime = true
        ownsRuntimeInstall = true

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val report: (String) -> Unit = { msg ->
                        // An instant failure can reach the screen before the last step posted here: the error stays.
                        runOnUiThread { if (ownsRuntimeInstall) binding.setupStatus.text = msg }
                    }
                    if (!jreReady) JreInstaller.install(this@LauncherActivity, report)
                    if (!lwjglReady) LwjglInstaller.install(this@LauncherActivity, report)
                    if (!skBootstrapped) SkInstaller.bootstrap(this@LauncherActivity, report)
                }
                binding.setupGroup.visibility = View.GONE
                setButtonsEnabled(true)
            } catch (t: Throwable) {
                // The screen going away is not a failed install; the work itself ran to the end.
                if (t is kotlinx.coroutines.CancellationException) throw t
                Log.e(TAG, "Runtime install failed", t)
                val offline = CrashReporting.isConnectionProblem(t)
                // Nor is an x86 or 32-bit device, which cannot run the game, a dropped connection or a full disk a defect.
                if (t !is UserActionException && !offline && !CrashReporting.isOutOfStorage(t)) {
                    CrashReporting.report(
                        "runtime_install_failed", t.toString(),
                        mapOf("abis" to android.os.Build.SUPPORTED_ABIS.joinToString()),
                    )
                }
                // A bundled file that cannot be opened means the installed package is damaged
                // or was replaced under a running app; installing again fixes it.
                val hint = if (t is java.io.FileNotFoundException) "\n" + getString(R.string.runtime_reinstall_hint) else ""
                binding.setupSpinner.visibility = View.GONE
                binding.setupStatus.text =
                    if (offline) getString(R.string.mods_download_offline) else getString(R.string.runtime_setup_failed, t.message ?: "", hint)
            } finally {
                installingRuntime = false
                ownsRuntimeInstall = false
            }
        }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.btnLaunch.isEnabled = enabled
        binding.btnLaunch.alpha = if (enabled) 1.0f else 0.5f
    }

    /** The launcher never sees Steam credentials: frenchpress signs in inside the game from its stored token, or shows a QR. */
    private fun onPlaySteam() {
        if (!FrenchpressInstaller.credFile(this).exists()) {
            Toast.makeText(this, R.string.steam_first_launch_hint, Toast.LENGTH_LONG).show()
        }
        launchGame(LoginMode.Steam)
    }

    private fun setLaunchButtonLoading(loading: Boolean) {
        binding.btnLaunch.isEnabled = !loading // a second tap would start a second launch
        if (loading) {
            val spec = CircularProgressIndicatorSpec(this, null).apply {
                indicatorColors = intArrayOf(Color.WHITE)
                trackThickness = (3 * resources.displayMetrics.density).toInt()
                indicatorSize = (20 * resources.displayMetrics.density).toInt()
            }
            val progressDrawable = IndeterminateDrawable.createCircularDrawable(this, spec)
            binding.btnLaunch.icon = progressDrawable
            binding.btnLaunch.iconTint = ColorStateList.valueOf(Color.WHITE)
            binding.btnLaunch.text = getString(R.string.launching)
            binding.btnLaunch.setTextColor(Color.WHITE)
        } else {
            binding.btnLaunch.icon = androidx.core.content.ContextCompat.getDrawable(this, android.R.drawable.ic_media_play)
            binding.btnLaunch.iconTint = ColorStateList.valueOf(Color.WHITE)
            binding.btnLaunch.text = getString(R.string.launch)
            binding.btnLaunch.setTextColor(Color.WHITE)
        }
    }

    /** The launch to continue with once Local network access is answered (see [launchGame]). */
    private var afterLocalNetworkPrompt: (() -> Unit)? = null
    private val localNetworkPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val resume = afterLocalNetworkPrompt
        afterLocalNetworkPrompt = null
        if (granted) resume?.invoke() else showMessage(R.string.servers_title, getString(R.string.servers_local_network_denied))
    }

    private fun launchGame(requested: LoginMode) {
        val chosen = ServerStore.selected(this)
        // Android 17 stops an app that targets it from reaching the local network (a server on a PC
        // at home, the emulator's host) until it is allowed; ask first, then carry on.
        if (chosen != null && Build.VERSION.SDK_INT >= 37 && ServerStore.isLocalNetworkHost(chosen.host) &&
            checkSelfPermission(LOCAL_NETWORK_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            afterLocalNetworkPrompt = { launchGame(requested) }
            localNetworkPermission.launch(LOCAL_NETWORK_PERMISSION)
            return
        }
        setLaunchButtonLoading(true)
        val server = chosen
        // Steam tickets and the saved Spiral Knights account belong to Official; a private
        // server gets the stock logon window instead.
        val mode = if (server != null) LoginMode.Web else requested
        // The running game has config.jar open and takes no new settings (singleTask): this launch only brings it back.
        val gameAlive = isGameProcessRunning()
        lifecycleScope.launch {
            try {
                val pointed = withContext(Dispatchers.IO) {
                    if (gameAlive) return@withContext true
                    SkInstaller.repairGameJars(this@LauncherActivity)
                    ServerConnection.apply(SkInstaller.homeDir(this@LauncherActivity), server)
                }
                if (!pointed && server != null) {
                    setLaunchButtonLoading(false)
                    showMessage(R.string.servers_title, getString(R.string.servers_need_install))
                    return@launch
                }
                // Checked after the edit so a stale Official-bound jar is never left behind either way.
                if (server != null && withContext(Dispatchers.IO) {
                        ServerConnection.updatePending(SkInstaller.homeDir(this@LauncherActivity))
                    }
                ) {
                    setLaunchButtonLoading(false)
                    showMessage(R.string.servers_title, getString(R.string.servers_update_pending))
                    return@launch
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("LauncherActivity", "Could not point the game at the server", e)
                setLaunchButtonLoading(false)
                showMessage(R.string.servers_title, getString(R.string.servers_apply_failed, e.message.orEmpty()))
                return@launch
            }
            val login = withContext(Dispatchers.IO) {
                if (mode != LoginMode.Web) {
                    null
                } else if (server != null) {
                    ServerStore.credentials(this@LauncherActivity, server.id)
                } else {
                    WebAccountStore.load(this@LauncherActivity)
                }
            }
            startGame(mode, login, ServerConnection.desired(server).getValue("server_host"))
        }
    }

    private fun showMessage(title: Int, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun openSilverweave() {
        if (!File(filesDir, "sk/code/projectx-pcode.jar").isFile) {
            Toast.makeText(this, R.string.silverweave_needs_game, Toast.LENGTH_LONG).show()
            return
        }
        if (installingRuntime || !JreInstaller.isInstalled(this) || !LwjglInstaller.isInstalled(this)) {
            Toast.makeText(this, R.string.setup_starting, Toast.LENGTH_SHORT).show()
            return
        }
        val button = binding.sidebarBtnSilverweave
        button.isEnabled = false
        val progress = AlertDialog.Builder(this).setMessage(R.string.silverweave_checking).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                // Offline with a pack already here is fine: the stored one is used.
                val newest = try { EditorsPack.fetchManifest() } catch (e: UserActionException) {
                    if (EditorsPack.installed(this@LauncherActivity) == null) throw e else null
                }
                if (newest != null && newest.jarSha256 != EditorsPack.installed(this@LauncherActivity)?.jarSha256) {
                    EditorsPack.download(this@LauncherActivity, newest) { pct ->
                        runOnUiThread { progress.setMessage(getString(R.string.silverweave_downloading, pct)) }
                    }
                }
                val pack = EditorsPack.installed(this@LauncherActivity) ?: throw UserActionException("The editors were not stored.")
                progress.dismiss()
                if (pack.gameCodeSha256 != EditorsPack.gameCodeSha256(this@LauncherActivity)) {
                    AlertDialog.Builder(this@LauncherActivity)
                        .setTitle(R.string.silverweave_mismatch_title)
                        .setMessage(R.string.silverweave_mismatch_message)
                        .setPositiveButton(R.string.silverweave_open_anyway) { _, _ -> startEditor(EditorsPack.SILVERWEAVE) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    startEditor(EditorsPack.SILVERWEAVE)
                }
            } catch (e: IOException) {
                progress.dismiss()
                Toast.makeText(this@LauncherActivity, getString(R.string.silverweave_failed, e.message), Toast.LENGTH_LONG).show()
            } finally {
                button.isEnabled = true
            }
        }
    }

    private fun startEditor(editorClass: String) {
        startActivity(
            Intent(this, GameActivity::class.java).apply {
                putExtra(EXTRA_LOGIN_MODE, LoginMode.Web.name)
                putExtra(EXTRA_MAX_HEAP_MB, RamSettings.get(this@LauncherActivity))
                putExtra(EXTRA_EDITOR_CLASS, editorClass)
            },
        )
    }

    private fun startGame(mode: LoginMode, login: WebAccountStore.Account?, host: String) {
        // A first Steam sign-in shows its QR in portrait, whatever way this screen is turned, before the game goes landscape.
        val signInFirst = mode == LoginMode.Steam && !FrenchpressInstaller.credFile(this).exists()
        startActivity(
            Intent(this, if (signInFirst) GameSignInActivity::class.java else GameActivity::class.java).apply {
                putExtra(EXTRA_LOGIN_MODE, mode.name)
                putExtra(EXTRA_EVENT_THEME, EventTheme.active(this@LauncherActivity)?.name)
                putExtra(EXTRA_EVENT_MUSIC_START, EventMusic.startedAt())
                putExtra(EXTRA_EVENT_MUSIC_VOLUME, EventMusic.volume(this@LauncherActivity))
                // Passed explicitly: GameActivity runs in :game, and that process can
                // outlive a launch with a stale SharedPreferences cache of this value.
                putExtra(EXTRA_MAX_HEAP_MB, RamSettings.get(this@LauncherActivity))
                if (login != null) {
                    putExtra(EXTRA_WEB_USER, login.username)
                    putExtra(EXTRA_WEB_PASS, login.password)
                    // The game withholds the login unless it is really set up for this server.
                    putExtra(EXTRA_LOGIN_HOST, host)
                }
            },
        )
    }

    /**
     * The Knight Launcher service's own count (as SKradle shows); when it does not answer, Steam's count per server
     * scaled by [PLAYER_ESTIMATE_MULT] and summed, which is why only that fallback has a breakdown.
     */
    private fun fetchPlayerCount() {
        lifecycleScope.launch {
            val service = withContext(Dispatchers.IO) { servicePlayers() }
            var total = service
            if (service > 0) {
                playerCounts = null
            } else {
                val live = withContext(Dispatchers.IO) { steamPlayers(APPID_LIVE) }
                val preview = withContext(Dispatchers.IO) { steamPlayers(APPID_PREVIEW) }
                // Only give up when neither server answered; a dead preview leg must not hide the live number.
                if (live < 0 && preview < 0) return@launch
                playerCounts = Pair(maxOf(live, 0), maxOf(preview, 0))
                total = estimate(maxOf(live, 0)) + estimate(maxOf(preview, 0))
            }
            playerTotal = total
            if (total > 0 && ServerStore.selected(this@LauncherActivity) == null) {
                binding.subtitle.text = getString(R.string.subtitle_player_count, total)
            }
        }
    }

    private fun servicePlayers(): Int = try {
        val conn = (java.net.URL(PLAYER_SERVICE_URL).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            org.json.JSONObject(conn.inputStream.bufferedReader().readText()).optInt("playerCount", -1)
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        -1
    }

    private fun steamPlayers(appId: Int): Int = try {
        val url = java.net.URL(
            "https://api.steampowered.com/ISteamUserStats/GetNumberOfCurrentPlayers/v1/?appid=$appId",
        )
        val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                .getJSONObject("response")
                .optInt("player_count", -1)
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        -1
    }

    private fun estimate(steam: Int): Int = Math.round(steam * PLAYER_ESTIMATE_MULT)

    private var playerCounts: Pair<Int, Int>? = null
    private var playerTotal = 0

    private fun showPlayerCountBreakdown() {
        val (live, preview) = playerCounts ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.player_count_title)
            .setMessage(
                getString(
                    R.string.player_count_breakdown,
                    live, estimate(live), preview, estimate(preview),
                ),
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun localVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
    } catch (e: Exception) {
        "0.0.0"
    }

    /**
     * Asks GitHub now (not the six-hour cache) and always answers, unlike the quiet startup check; also forgets "skip this
     * version".
     */
    private fun checkForUpdateNow() {
        val button = binding.sidebarBtnCheckUpdates
        button.isEnabled = false
        Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val release = AppUpdater.fetchLatest(this@LauncherActivity, force = true)
            button.isEnabled = true
            if (release == null) {
                Toast.makeText(this@LauncherActivity, R.string.update_check_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            val localVer = localVersion()
            val cmp = AppUpdater.compareVersions(localVer, release.version)
            when {
                cmp < 0 -> {
                    AppUpdater.clearSkippedVersion(this@LauncherActivity)
                    binding.drawerLayout.closeDrawer(GravityCompat.END)
                    showUpdateBanner(release)
                    showUpdateDialog(release)
                }

                cmp == 0 -> {
                    // A stale answer may have painted the title as a development build.
                    binding.title.text = "SKapsule v$localVer"
                    binding.title.setTextColor(Color.WHITE)
                    Toast.makeText(
                        this@LauncherActivity, getString(R.string.update_up_to_date, localVer), Toast.LENGTH_LONG,
                    ).show()
                }

                else -> Toast.makeText(
                    this@LauncherActivity, getString(R.string.update_dev_build, localVer, release.version),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun checkForUpdate() {
        lifecycleScope.launch {
            val release = AppUpdater.fetchLatest(this@LauncherActivity) ?: return@launch
            val localVer = localVersion()

            when {
                AppUpdater.compareVersions(localVer, release.version) < 0 -> {
                    if (AppUpdater.skippedVersion(this@LauncherActivity) != release.version) {
                        showUpdateBanner(release)
                    }
                }

                AppUpdater.compareVersions(localVer, release.version) > 0 ->
                    showDevBuildIndicator(localVer)
            }
        }
    }

    /**
     * Swipeable carousel: with several events it starts on a random one and rotates every [NewsFeed.ROTATE_INTERVAL_MS]. The
     * first event is repeated after the last so the slide wraps forward, swapped for the real first page once it settles.
     * The card stays gone when there is nothing to show; sliding runs only while the screen is started.
     */
    private var splash: LauncherSplash? = null

    private fun fetchNews() {
        lifecycleScope.launch {
            val events = NewsFeed.fetch(this@LauncherActivity)
            EventTheme.update(this@LauncherActivity, events)
            effects.refresh()
            if (events.isEmpty()) {
                splash?.markReady()
                return@launch
            }
            binding.newsCard.visibility = View.VISIBLE

            val pager = binding.newsPager
            pager.adapter = NewsAdapter(events)
            pager.isUserInputEnabled = events.size > 1
            val start = Random.nextInt(events.size)
            pager.setPageTransformer(binding.newsArt)
            pager.setCurrentItem(start + newsLead(events.size), false)
            binding.newsArt.place(events[start].imageUrl, null, 0f)
            showNewsDots(events.size, start)
            splash?.markReady()

            val restart = Channel<Unit>(Channel.CONFLATED)
            var dragged = false
            pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                    val next = if (positionOffset > 0f) events[newsEvent(position + 1, events.size)].imageUrl else null
                    binding.newsArt.place(events[newsEvent(position, events.size)].imageUrl, next, positionOffset)
                    showNewsDots(events.size, newsEvent(position + positionOffset.roundToInt(), events.size))
                }

                override fun onPageScrollStateChanged(state: Int) {
                    when (state) {
                        ViewPager2.SCROLL_STATE_DRAGGING -> if (!pager.isFakeDragging) {
                            dragged = true
                            restart.trySend(Unit)
                        }

                        ViewPager2.SCROLL_STATE_IDLE -> {
                            if (events.size > 1) {
                                if (pager.currentItem == events.size + 1) pager.setCurrentItem(1, false)
                                if (pager.currentItem == 0) pager.setCurrentItem(events.size, false)
                            }
                            if (dragged) restart.trySend(Unit)
                            dragged = false
                        }
                    }
                }
            })

            // Each banner is requested once per feed load, in this scope rather than the slide
            // loop's so a stop/start does not abandon it, and a failing one is not retried every
            // slide. Text never waits on it.
            val width = binding.newsCard.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            for (url in events.mapNotNull { it.imageUrl }.toSet()) {
                launch { binding.newsArt.setPicture(url, NewsFeed.image(this@LauncherActivity, url, width)) }
            }
            if (events.size == 1) return@launch

            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    // Null when the interval ran out; a signal instead means a drag restarted it.
                    val timedOut = withTimeoutOrNull(NewsFeed.ROTATE_INTERVAL_MS) { restart.receive() } == null
                    if (timedOut && pager.scrollState == ViewPager2.SCROLL_STATE_IDLE) {
                        turnNewsPage(pager)
                    }
                }
            }
        }
    }

    private fun turnNewsPage(pager: ViewPager2) {
        val motion = NewsMotion.now(this)
        if (motion == NewsMotion.STILL) {
            // No scrolling, so nothing would swap the copy of the first event for the real one.
            pager.setCurrentItem(pager.currentItem % binding.newsDots.childCount + 1, false)
            return
        }
        if (!motion.inPlace || !pager.beginFakeDrag()) {
            pager.setCurrentItem(pager.currentItem + 1, true)
            return
        }
        // The pager's own slide is over in a third of the time the wave takes.
        var done = 0f
        ValueAnimator.ofFloat(0f, pager.width.toFloat()).apply {
            duration = NEWS_TURN_MS
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val at = it.animatedValue as Float
                // A finger takes the page over.
                if (pager.fakeDragBy(done - at)) done = at else cancel()
            }
            doOnEnd { if (pager.isFakeDragging) pager.endFakeDrag() }
            start()
        }
    }

    private fun showNewsDots(count: Int, selected: Int) {
        val dots = binding.newsDots
        if (dots.childCount == count && dots.tag == selected) return
        dots.tag = selected
        dots.visibility = if (count > 1) View.VISIBLE else View.GONE
        if (dots.childCount != count) {
            dots.removeAllViews()
            val size = (6 * resources.displayMetrics.density).toInt()
            val gap = (3 * resources.displayMetrics.density).toInt()
            repeat(count) {
                dots.addView(
                    View(this),
                    LinearLayout.LayoutParams(size, size).apply {
                        marginStart = gap
                        marginEnd = gap
                    },
                )
            }
        }
        for (i in 0 until dots.childCount) {
            dots.getChildAt(i).background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (i == selected) NEWS_DOT_ON else NEWS_DOT_OFF)
            }
        }
    }

    private fun newsLead(count: Int) = if (count > 1) 1 else 0

    private fun newsEvent(position: Int, count: Int) = (position - newsLead(count) + count) % count

    /** One page per event; with several, a copy of the last before and of the first after, so a swipe wraps both ways. */
    private inner class NewsAdapter(private val events: List<NewsFeed.Event>) : RecyclerView.Adapter<NewsAdapter.Page>() {
        inner class Page(val views: ItemNewsBinding) : RecyclerView.ViewHolder(views.root)

        override fun getItemCount() = if (events.size > 1) events.size + 2 else events.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Page(ItemNewsBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: Page, position: Int) {
            val event = events[newsEvent(position, events.size)]
            val views = holder.views
            val status = NewsFeed.statusLabel(this@LauncherActivity, event.startsAt, event.endsAt)
            // Evergreen events carry no window; drop the chip rather than inventing a countdown.
            views.newsEndsIn.visibility = if (status != null) View.VISIBLE else View.GONE
            views.newsEndsIn.text = status
            val endingSoon = event.isEndingSoon()
            views.newsEndsIn.backgroundTintList =
                if (endingSoon) ColorStateList.valueOf(getColor(R.color.brand_warning)) else null
            views.newsEndsIn.setTextColor(getColor(if (endingSoon) R.color.brand_ground else R.color.brand_on_pink))
            views.newsTitle.text = event.title
            views.newsBody.text = event.body
            views.newsBody.visibility = if (event.body.isEmpty()) View.GONE else View.VISIBLE
            val link = event.link
            if (link != null) {
                views.root.setOnClickListener { openUrl(link) }
            } else {
                views.root.setOnClickListener(null)
                views.root.isClickable = false
            }
        }
    }

    private fun showUpdateBanner(release: AppUpdater.Release) {
        binding.updateTitle.text = getString(R.string.update_available_title, release.version)
        binding.updateBanner.setOnClickListener { showUpdateDialog(release) }
        binding.updateBanner.visibility = View.VISIBLE
        binding.updateBanner.alpha = 0f
        binding.updateBanner.translationY = -20f
        binding.updateBanner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(400)
            .start()
    }

    private fun showUpdateDialog(release: AppUpdater.Release) {
        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title, release.version))
            .setNegativeButton(R.string.update_skip) { _, _ ->
                AppUpdater.skipVersion(this, release.version)
                binding.updateBanner.visibility = View.GONE
            }
            .setNeutralButton(R.string.update_release_notes) { _, _ -> openUrl(release.htmlUrl) }
        if (release.apkUrl != null) {
            builder.setMessage(R.string.update_message)
                .setPositiveButton(R.string.update_install) { _, _ -> installUpdate(release) }
        } else {
            builder.setMessage(R.string.update_no_apk)
        }
        builder.show()
    }

    private fun installUpdate(release: AppUpdater.Release) {
        val progress = showProgressDialog(R.string.update_downloading, getString(R.string.progress_starting_download))
        AppUpdater.ensureInstallReceiver(this)
        lifecycleScope.launch {
            try {
                AppUpdater.downloadAndInstall(this@LauncherActivity, release) { done, total ->
                    val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                    runOnUiThread {
                        progress.updateProgress("Downloading update… $pct%", pct, 100)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("LauncherActivity", "Update install failed", e)
                val offline = CrashReporting.isConnectionProblem(e)
                val full = CrashReporting.isOutOfStorage(e)
                if (!offline && !full) CrashReporting.report("update_install_failed", e.toString(), mapOf("version" to release.version))
                val text = when {
                    full -> getString(R.string.update_no_space)
                    offline -> getString(R.string.update_download_failed)
                    else -> "Update failed: ${e.message}"
                }
                Toast.makeText(this@LauncherActivity, text, Toast.LENGTH_LONG).show()
            } finally {
                progress.dialog.dismissSafely()
            }
        }
    }

    private fun showDevBuildIndicator(localVer: String) {
        binding.title.text = "SKapsule v$localVer-dev"
        binding.title.setTextColor(Color.parseColor("#F2BF3A"))
    }

    private class ProgressDialogInfo(
        val dialog: AlertDialog,
        val updateProgress: (String, Int, Int) -> Unit,
    )

    private fun showProgressDialog(titleRes: Int, initialText: String): ProgressDialogInfo {
        val builder = AlertDialog.Builder(this)
        val pad = (resources.displayMetrics.density * 20).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val statusText = TextView(this).apply {
            text = initialText
            // The dialog follows the system light/dark theme; fixed white was unreadable in light mode.
            setTextColor(
                com.google.android.material.color.MaterialColors.getColor(
                    this, com.google.android.material.R.attr.colorOnSurface, Color.WHITE,
                ),
            )
            textSize = 16f
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(getColor(R.color.sk_pink))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (resources.displayMetrics.density * 12).toInt()
            }
        }
        layout.addView(statusText)
        layout.addView(progressBar)

        builder.setTitle(titleRes)
        builder.setView(layout)
        builder.setCancelable(false)
        val dialog = builder.create()
        dialog.show()

        val updateProgress: (String, Int, Int) -> Unit = { status, current, total ->
            runOnUiThread {
                statusText.text = status
                if (total > 0) {
                    progressBar.isIndeterminate = false
                    progressBar.max = total
                    progressBar.progress = current
                } else {
                    progressBar.isIndeterminate = true
                }
            }
        }

        return ProgressDialogInfo(dialog, updateProgress)
    }

    /** Mods rewrite the code jars the running game has open; changing them under it corrupts it. */
    private fun refuseWhileGameRuns(): Boolean {
        if (!isGameProcessRunning()) return false
        Toast.makeText(this, R.string.mods_game_running, Toast.LENGTH_LONG).show()
        return true
    }

    private var modSyncRunning = false
    private var modSyncFailedKey: String? = null

    /**
     * Applies or restores mods by itself when the mods folder or the game changed ([ModsSync]); a progress dialog while it
     * runs, warnings and failures say so, and a failed state is reported once.
     */
    private fun syncModsIfNeeded() {
        if (modSyncRunning || isGameProcessRunning()) return
        val gameHome = SkInstaller.homeDir(this)
        val action = ModsSync.pending(this, gameHome)
        val key = ModsSync.key(gameHome)
        if (action == ModsSyncAction.NONE || key == modSyncFailedKey) return

        modSyncRunning = true
        val apply = action == ModsSyncAction.APPLY
        val progressInfo = showProgressDialog(
            if (apply) R.string.mod_apply_title else R.string.mod_remove_title,
            getString(if (apply) R.string.progress_starting_apply else R.string.progress_starting_remove),
        )
        lifecycleScope.launch {
            try {
                var warnings = emptyList<String>()
                if (apply) {
                    warnings = ModsApplier.apply(gameHome, progressInfo.updateProgress).warnings
                } else {
                    ModsApplier.remove(gameHome, progressInfo.updateProgress)
                }
                ModsSync.record(this@LauncherActivity, gameHome)
                progressInfo.dialog.dismissSafely()
                if (warnings.isNotEmpty()) {
                    AlertDialog.Builder(this@LauncherActivity)
                        .setTitle(R.string.mod_applied_warnings)
                        .setMessage(warnings.joinToString("\n") { "- $it" })
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                progressInfo.dialog.dismissSafely()
                modSyncFailedKey = key
                if (e !is UserActionException && !CrashReporting.isConnectionProblem(e)) {
                    CrashReporting.report(if (apply) "mods_apply_failed" else "mods_reset_failed", e.toString())
                }
                AlertDialog.Builder(this@LauncherActivity)
                    .setTitle(if (apply) R.string.apply_failed else R.string.remove_failed)
                    .setMessage(e.message ?: getString(R.string.unknown_error))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } finally {
                modSyncRunning = false
            }
        }
    }

    private fun resetGameFiles() {
        if (refuseWhileGameRuns() || modSyncRunning) return
        val progressInfo = showProgressDialog(R.string.mod_remove_title, getString(R.string.progress_starting_remove))
        modSyncRunning = true

        lifecycleScope.launch {
            try {
                val gameHome = SkInstaller.homeDir(this@LauncherActivity)
                val jarsUnpacked = ModsApplier.remove(gameHome, progressInfo.updateProgress)
                ModsSync.record(this@LauncherActivity, gameHome)
                progressInfo.dialog.dismissSafely()
                AlertDialog.Builder(this@LauncherActivity)
                    .setTitle(R.string.mod_completed)
                    .setMessage(getString(R.string.mod_removed, jarsUnpacked))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                progressInfo.dialog.dismissSafely()
                if (e !is UserActionException) CrashReporting.report("mods_remove_failed", e.toString())
                AlertDialog.Builder(this@LauncherActivity)
                    .setTitle(R.string.remove_failed)
                    .setMessage(e.message ?: getString(R.string.unknown_error))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } finally {
                modSyncRunning = false
            }
        }
    }

    enum class LoginMode { Web, Steam }

    companion object {
        private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

        /** Process-wide: a recreated screen must not start a second install over the first. */
        @Volatile private var installingRuntime = false

        private val FILES_APPS = arrayOf("com.google.android.documentsui", "com.android.documentsui")

        private const val DONATE_URL = "https://buymeacoffee.com/sirdankk"
        private const val CREDIT_URL = "https://dankware.alwaysdata.net/"
        private const val SKRADLE_URL = "https://skonstruct.github.io/skradle/"
        private const val NEWS_TURN_MS = 1100L
        private const val NEWS_DOT_ON = 0xFFFFFFFF.toInt()
        private const val NEWS_DOT_OFF = 0x59FFFFFF

        // KnightLauncher's CustomColors.WARNING, with dark text as on its badge.
        private const val TAG = "LauncherActivity"
        const val EXTRA_LOGIN_MODE = "com.skarm.launcher.LOGIN_MODE"
        const val EXTRA_EVENT_THEME = "com.skarm.launcher.EVENT_THEME"
        const val EXTRA_EVENT_MUSIC_START = "com.skarm.launcher.EVENT_MUSIC_START"
        const val EXTRA_EVENT_MUSIC_VOLUME = "com.skarm.launcher.EVENT_MUSIC_VOLUME"
        private const val PLAYER_ESTIMATE_MULT = 1.4f
        private const val PLAYER_SERVICE_URL = "http://flamingo.knightlauncher.com:6060/player-count/history/?tz=UTC"
        private const val APPID_LIVE = 99900
        private const val APPID_PREVIEW = 99920

        const val EXTRA_MAX_HEAP_MB = "com.skarm.launcher.MAX_HEAP_MB"
        const val EXTRA_WEB_USER = "com.skarm.launcher.WEB_USER"
        const val EXTRA_WEB_PASS = "com.skarm.launcher.WEB_PASS"
        const val EXTRA_LOGIN_HOST = "com.skarm.launcher.LOGIN_HOST"
        const val EXTRA_EDITOR_CLASS = "com.skarm.launcher.EDITOR_CLASS"
    }

    private fun stepRam(deltaMb: Int) {
        RamSettings.set(this, RamSettings.get(this) + deltaMb)
        refreshRam()
    }

    private fun refreshRam() {
        val current = RamSettings.get(this)
        val max = RamSettings.maxMb(this)
        binding.textRamValue.text = getString(R.string.ram_value, current)
        binding.btnRamMinus.isEnabled = current > RamSettings.MIN_MB
        binding.btnRamPlus.isEnabled = current < max
        binding.textRamFree.text =
            getString(R.string.ram_free, RamSettings.availableMb(this), RamSettings.totalMb(this))
    }

    /** True while the controls are being set from the stored values, so that does not write them back. */
    private var gfxUiUpdating = false

    private fun setUpGraphicsSettings() {
        binding.switchEventEffects.setOnCheckedChangeListener { _, on ->
            if (gfxUiUpdating) return@setOnCheckedChangeListener
            EventTheme.setEnabled(this, on)
            effects.refresh()
            refreshGraphicsSettings()
        }
        binding.switchHaptics.setOnCheckedChangeListener { _, on ->
            if (!gfxUiUpdating) GfxSettings.setHaptics(this, on)
        }
        binding.seekEventMusic.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                binding.textEventMusic.text = getString(R.string.event_music_volume, progress)
                if (!fromUser) return
                EventMusic.setVolume(this@LauncherActivity, progress)
                // From silence there is nothing to turn up: start it.
                if (progress > 0) effects.refresh()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        refreshGraphicsSettings()
    }

    /** The editor's Settings page changes the same settings, so they are read again whenever the launcher returns. */
    private fun refreshGraphicsSettings() {
        gfxUiUpdating = true
        val saving = GfxSettings.batterySaver(this)
        for ((switch, on) in listOf(
            binding.switchEventEffects to EventTheme.enabled(this),
            binding.switchHaptics to GfxSettings.haptics(this),
        )) {
            switch.isEnabled = !saving
            switch.isChecked = on && !saving
        }
        binding.batterySaverNote.visibility = if (saving) View.VISIBLE else View.GONE
        binding.seekEventMusic.isEnabled = binding.switchEventEffects.isChecked
        binding.textEventMusic.alpha = if (binding.seekEventMusic.isEnabled) 1f else 0.4f
        binding.seekEventMusic.progress = EventMusic.volume(this)
        binding.textEventMusic.text = getString(R.string.event_music_volume, binding.seekEventMusic.progress)
        gfxUiUpdating = false
    }
}

/** Dismissing throws once the window is gone (the screen was recreated while the work ran). */
private fun android.app.Dialog.dismissSafely() {
    try {
        if (isShowing) dismiss()
    } catch (_: IllegalArgumentException) {
    }
}
