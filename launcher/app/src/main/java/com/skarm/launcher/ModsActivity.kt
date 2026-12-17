package com.skarm.launcher

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.skarm.launcher.databinding.ActivityModsBinding
import com.skarm.launcher.databinding.ItemModBinding
import com.skarm.launcher.databinding.ViewModsTopBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The mod manager: every mod in the mods folder with its switch, filters, bulk actions, presets, order, adding through the
 * system picker, and SirDank's Modpack. It only edits the folder and `.skapsule-mods.json` ([ModsState]); the launcher applies
 * the mods by itself when it comes back to the front. Same rules as SKradle's Mods page and SKapsule-iOS.
 */
class ModsActivity : AppCompatActivity() {

    /** A listed file. [scanned] is null for one that cannot be used. */
    private class Entry(val file: String, val size: Long, val modified: Long, val enabled: Boolean, val scanned: ModsScan.Scanned?, val unusable: ModsScan.Unusable?, val notes: List<ModsScan.Warning>) {
        val title: String get() = scanned?.title ?: ModsScan.stem(file)
        val warnings: List<ModsScan.Warning> get() = (scanned?.warnings.orEmpty() + notes)
        val hasWarning: Boolean get() = unusable != null || warnings.isNotEmpty()
    }

    private class Loaded(
        val state: ModsState.State,
        val damaged: Boolean,
        val entries: List<Entry>,
        val presets: List<ModsState.Preset>,
        val current: String?,
        val order: List<String>,
        val icons: Map<String, Bitmap>,
    )

    private sealed class Pack {
        object Checking : Pack()
        object NotInstalled : Pack()
        class Update(val files: Int) : Pack()
        object Current : Pack()
        class Failed(val limited: Boolean) : Pack()
        class Running(val current: Int, val total: Int) : Pack()
    }

    private lateinit var binding: ActivityModsBinding
    private lateinit var top: ViewModsTopBinding
    private val adapter = ModsAdapter()
    private val modsDir by lazy { File(SkInstaller.homeDir(this), "mods") }
    private val gameHome by lazy { SkInstaller.homeDir(this) }

    private var data: Loaded? = null
    private var status = ModsList.Status.ALL
    private var tag = ""
    private var query = ""
    private val selected = LinkedHashSet<String>()
    private var pack: Pack = Pack.Checking
    private val packCancel = AtomicBoolean(false)
    private var busy = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) addFiles(uris) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityModsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        binding.modsList.layoutManager = LinearLayoutManager(this)
        top = ViewModsTopBinding.inflate(layoutInflater, binding.modsList, false)
        binding.modsList.adapter = ConcatAdapter(HeaderAdapter(top.root), adapter)
        // Reduced motion: the system's animation scale at zero turns the list's own animations off.
        if (Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f) binding.modsList.itemAnimator = null

        binding.modsBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.modsAdd.setOnClickListener { picker.launch(arrayOf("*/*")) }
        binding.modsSelClose.setOnClickListener { clearSelection() }
        binding.modsSelEnable.setOnClickListener { setSelectedEnabled(true) }
        binding.modsSelDisable.setOnClickListener { setSelectedEnabled(false) }
        binding.modsSelRemove.setOnClickListener { confirmRemove() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selected.isNotEmpty()) clearSelection() else finish()
            }
        })

        top.modsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                render()
            }
        })
        top.modsSearch.setOnEditorActionListener { v, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) v.clearFocus()
            false
        }
        top.modsPresetButton.setOnClickListener { showPresetPicker(it) }
        top.modsPresetMore.setOnClickListener { showPresetMenu(it) }
        top.modsAutoOrder.setOnCheckedChangeListener { button, on -> if (button.isPressed) setAutoOrder(on) }
        top.modsErrorReset.setOnClickListener { confirmResetState() }
        top.modsEmptyAction.setOnClickListener { clearFilters() }
        top.modsPackAction.setOnClickListener { onPackAction() }
        top.modsPackCancel.setOnClickListener { packCancel.set(true) }

        ModsDownloader.lastStatus?.let { pack = packFrom(it) }
        renderPack()
        refresh()
        if (ModsDownloader.lastStatus == null) checkPack()
    }

    private val effects: EventEffects = EventEffects(this) { glass ->
        effects.glass(top.modsPackCard, 999f, R.drawable.bg_pack_card)
        effects.glass(top.modsSearch, 999f, R.drawable.bg_mod_field)
        effects.glass(top.modsPresetButton, 999f, EventEffects.KEEP)
        if (data != null) render()
        adapter.notifyDataSetChanged()
    }

    override fun onPause() {
        effects.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        effects.resume()
        if (data != null && !busy) refresh()
    }


    private fun refresh() {
        lifecycleScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) { load() }
            } catch (e: Exception) {
                Toast.makeText(this@ModsActivity, getString(R.string.mods_folder_error, e.message.orEmpty()), Toast.LENGTH_LONG).show()
                return@launch
            }
            data = loaded
            selected.retainAll(loaded.entries.map { it.file }.toSet())
            render()
        }
    }

    private fun load(): Loaded {
        var damaged = false
        val state = try {
            ModsState.read(modsDir)
        } catch (e: ModsState.DamagedException) {
            damaged = true
            ModsState.State()
        }
        val files = ModsState.modFiles(modsDir)
        val game = ModsApplier.getGameVersion(gameHome)
        val scans = files.map { f ->
            val key = Triple(f.length(), f.lastModified(), game)
            val hit = scanCache[f.name]
            if (hit != null && hit.first == key) hit.second else ModsScan.scan(f, game).also { scanCache[f.name] = key to it }
        }
        val weight = { r: ModsScan.Result -> (r as? ModsScan.Result.Ok)?.mod?.files ?: 0 }
        val byName = files.indices.associate { files[it].name to scans[it] }
        val names = files.map { it.name }
        val order = if (state.isAuto) ModsOrder.optimal(names, { it }, { weight(byName.getValue(it)) }) else ModsState.inChosenOrder(names, state.order)
        val usable = order.mapNotNull { n -> (byName.getValue(n) as? ModsScan.Result.Ok)?.mod?.takeIf { n !in state.disabled } }
        val notes = ModsScan.withConflictWarnings(usable, ModsScan.conflicts(usable))
        val fileOf = files.associateBy { it.name }
        val entries = order.map { n ->
            val f = fileOf.getValue(n)
            val r = byName.getValue(n)
            Entry(n, f.length(), f.lastModified(), n !in state.disabled, (r as? ModsScan.Result.Ok)?.mod, (r as? ModsScan.Result.Bad)?.problem, notes[n].orEmpty())
        }
        val present = names.toSet()
        val synced = ModsState.packFiles(modsDir)
        val icons = HashMap<String, Bitmap>()
        for (e in entries) {
            val m = e.scanned ?: continue
            if (m.imageEntry == null) continue
            val bmp = imageCache[e.file]?.takeIf { it.first == Triple(e.size, e.modified, 0) }?.second
                ?: ModsScan.readImage(File(modsDir, e.file), m)?.let { img -> decodeTile(img.bytes) }.also { imageCache[e.file] = Triple(e.size, e.modified, 0) to it }
            if (bmp != null) icons[e.file] = bmp
        }
        return Loaded(state, damaged, entries, state.presetList(present, synced), state.currentPreset(present, synced), order, icons)
    }

    private fun decodeTile(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 128 && bounds.outHeight / (sample * 2) >= 128) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }


    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun items(d: Loaded) = d.entries.map { e ->
        val m = e.scanned
        ModsList.Item(
            e.file, e.title, e.enabled, e.hasWarning, m?.tags?.map { it.id }?.toSet().orEmpty(),
            ModsList.searchText(e.title, e.file, m?.info?.author.orEmpty(), m?.info?.description.orEmpty(), m?.tags?.map { it.id }.orEmpty()),
        )
    }

    private fun tagLabel(id: String) = getString(
        when (id) {
            "modpack" -> R.string.mods_tag_modpack
            "code" -> R.string.mods_tag_code
            "textures" -> R.string.mods_tag_textures
            "audio" -> R.string.mods_tag_audio
            "text" -> R.string.mods_tag_text
            else -> R.string.mods_tag_resources
        },
    )

    private fun render() {
        val d = data ?: return
        val all = items(d)
        val st = ModsList.effectiveStatus(all, status)
        val tg = ModsList.effectiveTag(all, tag)
        val shownItems = ModsList.shown(all, st, tg, query)
        val shownFiles = shownItems.map { it.file }.toSet()
        val filtering = ModsList.isFiltering(st, tg, query)
        val canMove = !d.state.isAuto && !filtering && !d.damaged && !busy && d.entries.size > 1
        val byFile = d.entries.associateBy { it.file }

        binding.modsSubtitle.text = getString(R.string.mods_subtitle, shownItems.size, all.size, all.count { it.enabled })
        top.modsError.visibility = if (d.damaged) View.VISIBLE else View.GONE
        top.modsSearch.isEnabled = true

        top.modsStatusRow.removeAllViews()
        val statuses = buildList {
            add(ModsList.Status.ALL to R.string.mods_status_all)
            add(ModsList.Status.ENABLED to R.string.mods_status_enabled)
            add(ModsList.Status.DISABLED to R.string.mods_status_disabled)
            if (all.any { it.warning }) add(ModsList.Status.WARNINGS to R.string.mods_status_warnings)
        }
        statuses.forEach { (s, label) ->
            top.modsStatusRow.addView(pill(getString(R.string.mods_filter_count, getString(label), ModsList.statusCount(all, s, tg, query)), s == st) { status = s; render() })
        }
        top.modsTypeRow.removeAllViews()
        val types = ModsList.tagsPresent(all)
        top.modsTypeScroll.visibility = if (types.isEmpty()) View.GONE else View.VISIBLE
        if (types.isNotEmpty()) {
            top.modsTypeRow.addView(pill(getString(R.string.mods_type_all), tg.isEmpty()) { tag = ""; render() })
            types.forEach { t ->
                top.modsTypeRow.addView(pill(getString(R.string.mods_filter_count, tagLabel(t.id), ModsList.tagCount(all, st, t.id, query)), tg == t.id) { tag = t.id; render() })
            }
        }

        top.modsPresetButton.text = getString(R.string.mods_preset_label, d.current ?: getString(R.string.mods_preset_custom))
        top.modsPresetButton.isEnabled = !d.damaged && !busy
        top.modsPresetMore.isEnabled = !d.damaged && !busy
        top.modsAutoOrder.isEnabled = !d.damaged && !busy
        top.modsAutoOrder.setOnCheckedChangeListener(null)
        top.modsAutoOrder.isChecked = d.state.isAuto
        top.modsAutoOrder.setOnCheckedChangeListener { button, on -> if (button.isPressed) setAutoOrder(on) }
        top.modsOrderHint.setText(R.string.mods_order_manual_hint)
        top.modsOrderHint.visibility = if (d.state.isAuto) View.GONE else View.VISIBLE

        val none = d.entries.isEmpty()
        top.modsEmpty.visibility = if (none || shownItems.isEmpty()) View.VISIBLE else View.GONE
        top.modsEmptyTitle.setText(if (none) R.string.mods_empty_title else R.string.mods_no_match_title)
        top.modsEmptyText.setText(if (none) R.string.mods_empty_text else R.string.mods_no_match_text)
        top.modsEmptyAction.visibility = if (!none && filtering) View.VISIBLE else View.GONE

        adapter.images = d.icons
        adapter.submitList(
            d.entries.filter { it.file in shownFiles }.map { e -> rowOf(e, e.file in selected, canMove, d.order.indexOf(e.file), d.order.size, byFile) },
        )
        renderSelection()
        renderPack()
    }

    private fun rowOf(e: Entry, isSelected: Boolean, canMove: Boolean, index: Int, count: Int, @Suppress("UNUSED_PARAMETER") byFile: Map<String, Entry>): Row {
        val m = e.scanned
        val info = m?.info
        val meta = listOfNotNull(
            info?.version?.let { getString(R.string.mods_row_version, it) },
            Formatter.formatShortFileSize(this, e.size),
            info?.author?.let { getString(R.string.mods_row_author, it) },
        ).joinToString(" · ")
        val details = m?.takeIf { it.modpack }?.let { getString(R.string.mods_row_parts, it.parts.size) }.orEmpty()
        val lines = ArrayList<WarningLine>()
        if (e.unusable != null) lines += WarningLine(getString(R.string.mods_row_unusable), true)
        // One line per kind of override: "Overridden by A (2), B (10)" rather than the same words repeated per mod.
        val overrides = e.warnings.filter { it.kind == ModsScan.Kind.OVERRIDES }
        val overridden = e.warnings.filter { it.kind == ModsScan.Kind.OVERRIDDEN_BY }
        e.warnings.filter { it.kind != ModsScan.Kind.OVERRIDES && it.kind != ModsScan.Kind.OVERRIDDEN_BY }
            .forEach { lines += WarningLine(warningText(it), false) }
        if (overridden.isNotEmpty()) lines += WarningLine(getString(R.string.mods_warn_overridden, overridden.joinToString(", ") { "${it.text} (${it.count})" }), false)
        if (overrides.isNotEmpty()) lines += WarningLine(getString(R.string.mods_warn_overrides, overrides.joinToString(", ") { "${it.text} (${it.count})" }), false)
        return Row(
            e.file, e.title, meta, info?.description.orEmpty(), details,
            m?.tags?.map { tagLabel(it.id) }.orEmpty(), lines, e.enabled, isSelected, canMove, index > 0, index < count - 1,
        )
    }

    private fun warningText(w: ModsScan.Warning) = when (w.kind) {
        ModsScan.Kind.UNREADABLE -> getString(R.string.mods_row_unusable)
        ModsScan.Kind.INCOMPATIBLE -> getString(R.string.mods_warn_incompatible, w.text)
        ModsScan.Kind.PART_SKIPPED -> getString(R.string.mods_warn_part_skipped, w.text)
        ModsScan.Kind.PROTECTED_LEFT_OUT -> getString(R.string.mods_warn_protected, w.count)
        ModsScan.Kind.ALL_UNDER_RSRC -> getString(R.string.mods_warn_all_rsrc)
        ModsScan.Kind.BAD_MOD_JSON -> getString(R.string.mods_warn_bad_json)
        ModsScan.Kind.OVERRIDES, ModsScan.Kind.OVERRIDDEN_BY -> w.text
    }

    private fun pill(text: String, on: Boolean, click: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        minHeight = dp(40)
        setPadding(dp(14), 0, dp(14), 0)
        setTextColor(getColor(R.color.brand_text))
        setBackgroundResource(R.drawable.bg_pill)
        if (!on) effects.glass(this, 999f, R.drawable.bg_pill, ripple = true) else effects.cap(this, 999f)
        isSelected = on
        isClickable = true
        isFocusable = true
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
    }

    private fun clearFilters() {
        status = ModsList.Status.ALL
        tag = ""
        top.modsSearch.setText("")
        render()
    }


    private fun toggleSelected(file: String) {
        if (!selected.remove(file)) selected.add(file)
        render()
    }

    private fun clearSelection() {
        selected.clear()
        render()
    }

    private fun renderSelection() {
        val on = selected.isNotEmpty()
        binding.modsSelectionBar.visibility = if (on) View.VISIBLE else View.GONE
        binding.modsSelCount.text = getString(R.string.mods_sel_count, selected.size)
        val locked = data?.damaged == true || busy
        listOf(binding.modsSelEnable, binding.modsSelDisable, binding.modsSelRemove).forEach { it.isEnabled = !locked }
    }

    private fun setSelectedEnabled(on: Boolean) = mutate { ModsState.update(modsDir) { s -> s.withEnabled(selected.toList(), on) } }

    private fun confirmRemove() {
        val files = selected.toList()
        if (files.isEmpty()) return
        themedDialog().setTitle(getString(R.string.mods_remove_title, files.size)).setMessage(R.string.mods_remove_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mods_remove_confirm) { _, _ ->
                mutate {
                    val failed = files.filterNot { File(modsDir, it).delete() }
                    runCatching { ModsState.update(modsDir) { s -> (files - failed.toSet()).fold(s) { acc, f -> acc.forget(f) } } }
                    selected.clear()
                    if (failed.isNotEmpty()) withContext(Dispatchers.Main) { Toast.makeText(this@ModsActivity, getString(R.string.mods_remove_failed, failed.first()), Toast.LENGTH_LONG).show() }
                }
            }.show()
    }

    /** Runs a change to the folder or the state off the main thread, then reads everything again. */
    private fun mutate(change: suspend () -> Unit) {
        if (busy) return
        busy = true
        render()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { change() }
            } catch (e: ModsState.InvalidException) {
                // The page only offers valid names; a stale view can still land here.
            } catch (e: Exception) {
                Toast.makeText(this@ModsActivity, e.message ?: e.javaClass.simpleName, Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
            refresh()
        }
    }


    private fun setAutoOrder(on: Boolean) {
        val d = data ?: return
        mutate { ModsState.update(modsDir) { s -> s.withAutoSort(on, d.order) } }
    }

    private fun move(file: String, by: Int) {
        val d = data ?: return
        val to = d.order.indexOf(file) + by
        mutate { ModsState.update(modsDir) { s -> s.moved(d.order, file, to) } }
    }


    private fun showPresetPicker(anchor: View) {
        val d = data ?: return
        val menu = PopupMenu(this, anchor)
        d.presets.forEachIndexed { i, p ->
            menu.menu.add(0, i, i, p.name).apply { isCheckable = true; isChecked = p.name == d.current }
        }
        menu.menu.add(1, 1000, 1000, getString(R.string.mods_preset_custom)).apply { isCheckable = true; isChecked = d.current == null; isEnabled = false }
        menu.setOnMenuItemClickListener { item ->
            val p = d.presets.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
            val present = d.entries.map { it.file }.toSet()
            val synced = ModsState.packFiles(modsDir)
            mutate { ModsState.update(modsDir) { s -> s.withPreset(p.name, present, synced) } }
            true
        }
        menu.show()
    }

    private fun showPresetMenu(anchor: View) {
        val d = data ?: return
        val own = d.presets.firstOrNull { it.name == d.current && !it.builtin }
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, R.string.mods_preset_save)
        if (own != null) {
            menu.menu.add(0, 2, 1, R.string.mods_preset_rename)
            menu.menu.add(0, 3, 2, R.string.mods_preset_delete)
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> askPresetName(null)
                2 -> askPresetName(own?.name)
                3 -> own?.let { confirmDeletePreset(it.name) }
            }
            true
        }
        menu.show()
    }

    /** [renaming] is the preset being renamed, null to save what is on now. */
    private fun askPresetName(renaming: String?) {
        val d = data ?: return
        val taken = d.state.presets.keys
        val field = EditText(this).apply {
            setText(renaming.orEmpty())
            setSelection(text.length)
            hint = getString(R.string.mods_preset_name_hint)
            setHintTextColor(getColor(R.color.brand_text_secondary))
            setTextColor(getColor(R.color.brand_text))
            setSingleLine()
            background = getDrawable(R.drawable.bg_mod_field)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            contentDescription = getString(R.string.mods_preset_name_hint)
        }
        val note = TextView(this).apply { textSize = 12f }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(note)
        }
        val dialog = themedDialog().setTitle(if (renaming == null) R.string.mods_preset_save_title else R.string.mods_preset_rename_title)
            .apply { if (renaming == null) setMessage(R.string.mods_preset_explain) }
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (renaming == null) R.string.mods_preset_save_button else R.string.mods_preset_rename_button, null)
            .create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun check(): String? {
                val typed = field.text.toString()
                val clean = runCatching { ModsState.cleanPresetName(typed) }.getOrNull()
                val clash = clean != null && clean in taken && !(renaming != null && clean == renaming) && renaming != null
                val replaces = clean != null && renaming == null && clean in taken
                val valid = clean != null && !clash
                ok.isEnabled = valid
                note.setTextColor(getColor(if (valid) R.color.brand_warning else R.color.brand_error))
                note.text = when {
                    typed.isNotBlank() && !valid -> getString(R.string.mods_preset_unavailable)
                    replaces -> getString(R.string.mods_preset_replaces)
                    else -> ""
                }
                return if (valid) clean else null
            }
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { check() }
            })
            check()
            ok.setOnClickListener {
                val name = check() ?: return@setOnClickListener
                dialog.dismiss()
                val present = d.entries.map { it.file }.toSet()
                mutate {
                    ModsState.update(modsDir) { s ->
                        if (renaming == null) s.savedPreset(name, s.enabledNow(present)).first else s.renamedPreset(renaming, name).first
                    }
                }
            }
            field.requestFocus()
        }
        dialog.show()
    }

    private fun confirmDeletePreset(name: String) {
        themedDialog().setTitle(getString(R.string.mods_preset_delete_title, name)).setMessage(R.string.mods_preset_delete_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mods_preset_delete_button) { _, _ -> mutate { ModsState.update(modsDir) { s -> s.deletedPreset(name) } } }
            .show()
    }

    private fun confirmResetState() {
        themedDialog().setTitle(R.string.mods_state_reset_title).setMessage(R.string.mods_state_reset_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mods_state_reset) { _, _ -> mutate { File(modsDir, ModsState.FILE).delete() } }
            .show()
    }

    private fun themedDialog() = AlertDialog.Builder(android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_SKapsule_SignIn))


    private fun addFiles(uris: List<Uri>) {
        if (busy) return
        busy = true
        render()
        lifecycleScope.launch {
            val game = ModsApplier.getGameVersion(gameHome)
            val results = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    val (name, size) = displayInfo(uri)
                    name to ModsImport.add(modsDir, name, size, game) { contentResolver.openInputStream(uri) }
                }
            }
            busy = false
            val added = results.mapNotNull { (it.second as? ModsImport.Outcome.Added)?.imported }
            val refused = results.mapNotNull { (n, o) -> (o as? ModsImport.Outcome.Refused)?.let { n to it.refusal } }
            refresh()
            if (added.isNotEmpty()) {
                val msg = if (added.size == 1) getString(R.string.mods_added_one, added[0].fileName) else getString(R.string.mods_added_many, added.size)
                Toast.makeText(this@ModsActivity, msg, Toast.LENGTH_SHORT).show()
            }
            val lines = ArrayList<String>()
            results.forEach { (n, o) -> if (o is ModsImport.Outcome.Added && o.imported.renamed) lines += getString(R.string.mods_added_renamed, n, o.imported.fileName) }
            refused.forEach { (n, r) -> lines += getString(R.string.mods_refused_line, n, refuseText(r)) }
            if (refused.isNotEmpty() || lines.isNotEmpty()) {
                themedDialog().setTitle(if (refused.isNotEmpty()) R.string.mods_refused_title else R.string.mods_title)
                    .setMessage(lines.joinToString("\n\n")).setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }

    private fun displayInfo(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "mod"
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return name.substringAfterLast('/') to size
    }

    private fun refuseText(r: ModsImport.Refusal) = getString(
        when (r.why) {
            ModsImport.Why.NOT_A_MOD_FILE -> R.string.mods_refuse_not_mod
            ModsImport.Why.HIDDEN_NAME -> R.string.mods_refuse_hidden
            ModsImport.Why.BAD_NAME -> R.string.mods_refuse_bad_name
            ModsImport.Why.TOO_LARGE -> R.string.mods_refuse_too_large
            ModsImport.Why.NOT_USABLE -> R.string.mods_refuse_not_usable
            ModsImport.Why.EMPTY_MODPACK -> R.string.mods_refuse_empty_modpack
            ModsImport.Why.NO_FILES -> R.string.mods_refuse_no_files
            ModsImport.Why.UNREADABLE -> R.string.mods_refuse_unreadable
            ModsImport.Why.COPY_FAILED -> R.string.mods_refuse_copy
            ModsImport.Why.TOO_MANY_SAME_NAME -> R.string.mods_refuse_too_many
        },
    )


    private fun packFrom(s: ModsDownloader.PackStatus): Pack = when (s.state) {
        ModsDownloader.PackState.NOT_INSTALLED -> Pack.NotInstalled
        ModsDownloader.PackState.UPDATE -> Pack.Update(s.toDownload + s.toDelete)
        ModsDownloader.PackState.CURRENT -> Pack.Current
    }

    private fun checkPack() {
        pack = Pack.Checking
        renderPack()
        lifecycleScope.launch {
            pack = try {
                packFrom(ModsDownloader.checkStatus(modsDir))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Pack.Failed(e is GithubLimitedException)
            }
            renderPack()
            if (pack !is Pack.Failed && !busy) refresh()
        }
    }

    private fun renderPack() {
        val p = pack
        top.modsPackStatus.text = when (p) {
            Pack.Checking -> getString(R.string.mods_pack_checking)
            Pack.NotInstalled -> getString(R.string.mods_pack_not_installed)
            is Pack.Update -> getString(R.string.mods_pack_update_available, p.files)
            Pack.Current -> getString(R.string.mods_pack_current)
            is Pack.Failed -> getString(if (p.limited) R.string.mods_pack_limited else R.string.mods_pack_check_failed)
            is Pack.Running -> if (p.total == 0) getString(R.string.mods_pack_listing) else getString(R.string.mods_pack_progress, p.current, p.total)
        }
        val running = p is Pack.Running
        top.modsPackCancel.visibility = if (running) View.VISIBLE else View.GONE
        top.modsPackProgress.visibility = if (running) View.VISIBLE else View.GONE
        if (p is Pack.Running) {
            top.modsPackProgress.isIndeterminate = p.total == 0
            top.modsPackProgress.max = p.total.coerceAtLeast(1)
            top.modsPackProgress.progress = p.current
        }
        top.modsPackAction.visibility = if (running || p == Pack.Current || p == Pack.Checking) View.GONE else View.VISIBLE
        top.modsPackAction.setText(
            when (p) {
                is Pack.Update -> R.string.mods_pack_update
                is Pack.Failed -> R.string.mods_pack_retry
                else -> R.string.mods_pack_install
            },
        )
        top.modsPackAction.isEnabled = !busy
    }

    private fun onPackAction() {
        if (pack is Pack.Failed) checkPack() else runSync()
    }

    private fun runSync() {
        if (pack is Pack.Running || busy) return
        busy = true
        packCancel.set(false)
        pack = Pack.Running(0, 0)
        renderPack()
        lifecycleScope.launch {
            var report: ModsDownloader.SyncStats? = null
            var problem: Exception? = null
            try {
                report = ModsDownloader.sync(modsDir, { _, current, total -> runOnUiThread { pack = Pack.Running(current, total); renderPack() } }, { packCancel.get() })
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                problem = e
            }
            busy = false
            refresh()
            val r = report
            if (r == null) {
                pack = Pack.Failed(problem is GithubLimitedException)
                renderPack()
                val offline = problem?.let { CrashReporting.isConnectionProblem(it) } == true
                if (problem !is GithubLimitedException && !offline && problem !is UserActionException) CrashReporting.report("mods_download_failed", problem.toString())
                Toast.makeText(this@ModsActivity, if (problem is GithubLimitedException) R.string.mods_pack_limited else R.string.mods_download_offline, Toast.LENGTH_LONG).show()
                return@launch
            }
            checkPack()
            val text = StringBuilder()
            text.append(getString(if (r.cancelled) R.string.mods_pack_report_cancelled else R.string.mods_pack_report_done, r.downloaded, r.skipped, r.deleted))
            if (r.failed.isNotEmpty()) text.append("\n\n").append(getString(R.string.mods_pack_report_failed, r.failed.size, r.failed.joinToString("; ") { "${it.first}: ${it.second}" }))
            if (r.failed.isEmpty() && !r.cancelled) {
                Toast.makeText(this@ModsActivity, getString(R.string.mods_pack_report_done, r.downloaded, r.skipped, r.deleted), Toast.LENGTH_LONG).show()
            } else {
                themedDialog().setTitle(R.string.mods_pack_report_title).setMessage(text.toString()).setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }


    private class WarningLine(val text: String, val severe: Boolean) {
        override fun equals(other: Any?) = other is WarningLine && other.text == text && other.severe == severe
        override fun hashCode() = text.hashCode() * 31 + severe.hashCode()
    }

    private data class Row(
        val file: String, val title: String, val meta: String, val description: String, val details: String,
        val tags: List<String>, val warnings: List<WarningLine>, val enabled: Boolean, val selected: Boolean,
        val canMove: Boolean, val canUp: Boolean, val canDown: Boolean,
    )

    private inner class ModsAdapter : ListAdapter<Row, ModsAdapter.Holder>(object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(a: Row, b: Row) = a.file == b.file
        override fun areContentsTheSame(a: Row, b: Row) = a == b
    }) {
        var images: Map<String, Bitmap> = emptyMap()

        inner class Holder(val b: ItemModBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemModBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val r = getItem(position)
            val b = h.b
            b.modTitle.text = r.title
            val image = images[r.file]
            b.modImage.setImageBitmap(image)
            b.modTile.visibility = if (image != null) View.VISIBLE else View.GONE
            b.modMeta.text = r.meta
            b.modMeta.visibility = if (r.meta.isEmpty()) View.GONE else View.VISIBLE
            b.modDescription.text = r.description
            b.modDescription.visibility = if (r.description.isEmpty()) View.GONE else View.VISIBLE
            b.modDetails.text = r.details
            b.modDetails.visibility = if (r.details.isEmpty()) View.GONE else View.VISIBLE
            b.modTags.removeAllViews()
            b.modTags.visibility = if (r.tags.isEmpty()) View.GONE else View.VISIBLE
            r.tags.forEach { t ->
                b.modTags.addView(
                    TextView(this@ModsActivity).apply {
                        text = t
                        textSize = 11f
                        setTextColor(getColor(R.color.brand_text_secondary))
                        setBackgroundResource(R.drawable.bg_mod_tag)
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
                    },
                )
            }
            b.modWarnings.removeAllViews()
            r.warnings.forEach { w ->
                b.modWarnings.addView(
                    TextView(this@ModsActivity).apply {
                        text = w.text
                        textSize = 12f
                        setTextColor(getColor(if (w.severe) R.color.brand_error else R.color.brand_warning))
                        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_warning, 0, 0, 0)
                        compoundDrawablePadding = dp(6)
                        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(getColor(if (w.severe) R.color.brand_error else R.color.brand_warning))
                    },
                )
            }
            b.modRoot.isSelected = r.selected
            if (r.selected) b.modRoot.setBackgroundResource(R.drawable.bg_mod_row) else effects.glass(b.modRoot, 12f, R.drawable.bg_mod_row, ripple = true)
            val locked = data?.damaged == true || busy
            b.modSwitch.setOnCheckedChangeListener(null)
            b.modSwitch.isChecked = r.enabled
            b.modSwitch.isEnabled = !locked
            b.modSwitch.contentDescription = getString(R.string.mods_row_switch, r.title)
            b.modSwitch.setOnCheckedChangeListener { button, on ->
                if (button.isPressed) mutate { ModsState.update(modsDir) { s -> s.withEnabled(listOf(r.file), on) } }
            }
            b.modMove.visibility = if (r.canMove) View.VISIBLE else View.GONE
            b.modUp.isEnabled = r.canUp
            b.modDown.isEnabled = r.canDown
            b.modUp.setOnClickListener { move(r.file, -1) }
            b.modDown.setOnClickListener { move(r.file, 1) }
            b.modRoot.setOnClickListener { if (selected.isNotEmpty()) toggleSelected(r.file) }
            b.modRoot.setOnLongClickListener { toggleSelected(r.file); true }
        }
    }

    private class HeaderAdapter(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            (view.parent as? ViewGroup)?.removeView(view)
            return object : RecyclerView.ViewHolder(view) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
    }

    private companion object {
        val scanCache = HashMap<String, Pair<Triple<Long, Long, String?>, ModsScan.Result>>()
        val imageCache = HashMap<String, Pair<Triple<Long, Long, Int>, Bitmap?>>()
    }
}
