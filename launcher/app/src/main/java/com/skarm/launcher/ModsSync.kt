package com.skarm.launcher

import android.content.Context
import java.io.File
import java.security.MessageDigest

enum class ModsSyncAction { NONE, APPLY, RESTORE }

/**
 * Same rule and cases as iOS (SKModSync.h). Two fingerprints, saved after every apply or reset: the mods folder (name, size,
 * time) and the game's own file list (digest2.txt, which changes when the game updates and restores its jars). Either
 * changing means apply again; removing every mod restores the game once; after "Reset Game Files" the mods in the folder
 * stay unapplied until the folder changes.
 */
object ModsSync {
    private const val PREFS = "launcher_prefs"
    private const val KEY_MODS = "mods_sync_mods"
    private const val KEY_GAME = "mods_sync_game"

    /** `storedMods` / `storedGame` are null before anything was applied or reset; `storedMods` is "" after a restore with no mods. */
    internal fun decide(
        gameInstalled: Boolean,
        mods: String,
        game: String,
        storedMods: String?,
        storedGame: String?,
    ): ModsSyncAction {
        if (!gameInstalled) return ModsSyncAction.NONE
        val haveMods = mods.isNotEmpty()
        if (storedMods == null) return if (haveMods) ModsSyncAction.APPLY else ModsSyncAction.NONE
        if (!haveMods) return if (storedMods.isNotEmpty()) ModsSyncAction.RESTORE else ModsSyncAction.NONE
        return if (mods == storedMods && game == (storedGame ?: "")) ModsSyncAction.NONE else ModsSyncAction.APPLY
    }

    fun pending(context: Context, gameHome: File): ModsSyncAction {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return decide(
            File(gameHome, "rsrc").exists(),
            modsFingerprint(gameHome),
            gameFingerprint(gameHome),
            prefs.getString(KEY_MODS, null),
            prefs.getString(KEY_GAME, null),
        )
    }

    /** The state a sync decision rests on, so a failed one is reported once rather than on every return. */
    fun key(gameHome: File): String = modsFingerprint(gameHome) + "#" + gameFingerprint(gameHome)

    fun record(context: Context, gameHome: File) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODS, modsFingerprint(gameHome))
            .putString(KEY_GAME, gameFingerprint(gameHome))
            .apply()
    }

    /**
     * The mods apply would take (switched on, `.zip`, `.jar` or `.modpack`) by name, size and time, plus the player's own order
     * when one is in use, so a switch or a reorder is a change too. Switching every mod off leaves "" (restore once). A damaged
     * state file reads as everything plus "?", which differs from any saved one and makes apply report it.
     */
    internal fun modsFingerprint(gameHome: File): String {
        val dir = File(gameHome, "mods")
        val state = runCatching { ModsState.read(dir) }.getOrNull()
        val files = ModsState.modFiles(dir).filter { state == null || it.name !in state.disabled }
        if (files.isEmpty()) return ""
        val list = files.sortedBy { it.name }.joinToString("|") { "${it.name}:${it.length()}:${it.lastModified() / 1000}" }
        val order = ModsState.orderStamp(dir)
        return if (order.isEmpty()) list else "$list#$order"
    }

    /** Not the jars: a private-server choice rewrites config.jar after every apply. */
    internal fun gameFingerprint(gameHome: File): String {
        val digest = File(gameHome, "digest2.txt")
        if (!digest.isFile) return ""
        return MessageDigest.getInstance("SHA-1").digest(digest.readBytes()).joinToString("") { "%02x".format(it) }
    }
}
