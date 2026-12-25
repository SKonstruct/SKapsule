package com.skarm.launcher

import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Seeded into java.util.prefs node "projectx" before the JVM starts, only when its prefs.xml does not exist, so a
 * returning player's choices are kept (except [GRAPHICS_MARKER]):
 *  - compatibility_mode=false: gl4es draws the game's own shaders like the desktop.
 *  - render_effects=true, render_quality=HIGH: the look of the desktop at its best.
 *  - cull_transients_prod=true: SK's own prod default.
 *  - anonymous_logon=false: skip Guest Mode so a web account can log in straight away.
 *  - auto_target=false: the game starts with Auto Target on; here off.
 */
object PrefsInstaller {

    private const val TAG = "PrefsInstaller"

    // Exact format java.util.prefs reads: what FileSystemPreferences writes, keys alphabetical.
    private val DEFAULT_PROJECTX_PREFS = """
        <?xml version="1.0" encoding="UTF-8" standalone="no"?>
        <!DOCTYPE map SYSTEM "http://java.sun.com/dtd/preferences.dtd">
        <map MAP_XML_VERSION="1.0">
          <entry key="anonymous_logon" value="false"/>
          <entry key="auto_target" value="false"/>
          <entry key="compatibility_mode" value="false"/>
          <entry key="cull_transients_prod" value="true"/>
          <entry key="interface_gain" value="1.0"/>
          <entry key="render_effects" value="true"/>
          <entry key="render_quality" value="HIGH"/>
        </map>
    """.trimIndent() + "\n"

    /** Its presence means [GRAPHICS] was set once, so what a player changes after that stays. */
    internal const val GRAPHICS_MARKER = ".skapsule-graphics-set"

    private val GRAPHICS = listOf("compatibility_mode" to "false", "render_effects" to "true", "render_quality" to "HIGH")

    /** [text] with what a returning player's file needs. The same rules as SKapsule-iOS's SKGamePrefs.h. */
    internal fun migrated(text: String, setGraphics: Boolean): String {
        if (!text.contains("</map>")) return text
        var out = text
        // A missing key leaves Auto Target at the game's default (on).
        if (!out.contains("key=\"auto_target\"")) out = withEntry(out, "auto_target", "false")
        if (setGraphics) {
            for ((key, value) in GRAPHICS) {
                val entry = Regex("""(<entry\s+key="$key"\s+value=")[^"]*(")""")
                out = if (entry.containsMatchIn(out)) entry.replace(out, "$1$value$2") else withEntry(out, key, value)
            }
        }
        return out
    }

    private fun withEntry(text: String, key: String, value: String) =
        text.replace("</map>", "  <entry key=\"$key\" value=\"$value\"/>\n</map>")

    /** [userPrefsRoot] must match `-Djava.util.prefs.userRoot` in sklauncher.c plus the JDK's `.java/.userPrefs` segment. */
    fun seedDefaults(userPrefsRoot: File) {
        val prefsXml = File(userPrefsRoot, "projectx/prefs.xml")
        val marker = File(userPrefsRoot, GRAPHICS_MARKER)
        try {
            if (prefsXml.exists()) {
                val text = prefsXml.readText()
                val new = migrated(text, setGraphics = !marker.exists())
                if (new != text) {
                    val part = File(prefsXml.path + ".part")
                    part.writeText(new)
                    if (!part.renameTo(prefsXml)) throw IOException("could not replace ${prefsXml.name}")
                }
                // A damaged file is left alone, and this is tried again once the game has written a new one.
                if (!text.contains("</map>")) return
            } else {
                prefsXml.parentFile?.mkdirs()
                prefsXml.writeText(DEFAULT_PROJECTX_PREFS)
                Log.i(TAG, "Seeded default projectx prefs")
            }
            marker.createNewFile()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to prepare projectx prefs", t)
        }
    }
}
