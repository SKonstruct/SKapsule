package com.skarm.launcher

import android.util.Log
import java.io.File

/**
 * Seeded into java.util.prefs node "projectx" before the JVM starts, only when its prefs.xml does not exist, so a
 * returning player's choices are never overwritten:
 *  - compatibility_mode=true + render_quality=LOW: gl4es looks best, and LOW hides the character-shadow artifact.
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
          <entry key="compatibility_mode" value="true"/>
          <entry key="cull_transients_prod" value="true"/>
          <entry key="interface_gain" value="1.0"/>
          <entry key="render_quality" value="LOW"/>
        </map>
    """.trimIndent() + "\n"

    /** [userPrefsRoot] must match `-Djava.util.prefs.userRoot` in sklauncher.c plus the JDK's `.java/.userPrefs` segment. */
    fun seedDefaults(userPrefsRoot: File) {
        val prefsXml = File(userPrefsRoot, "projectx/prefs.xml")
        if (prefsXml.exists()) {
            // Returning player: keep their choices, but a missing key leaves Auto Target at the game's default (on).
            try {
                val text = prefsXml.readText()
                if (!text.contains("key=\"auto_target\"") && text.contains("</map>")) {
                    prefsXml.writeText(text.replace("</map>", "  <entry key=\"auto_target\" value=\"false\"/>\n</map>"))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to add auto_target to projectx prefs", t)
            }
            return
        }
        try {
            prefsXml.parentFile?.mkdirs()
            prefsXml.writeText(DEFAULT_PROJECTX_PREFS)
            Log.i(
                TAG,
                "Seeded default projectx prefs (compatibility_mode, render_quality=LOW, " +
                    "cull_transients_prod, interface_gain=1.0, anonymous_logon=false, auto_target=false)",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to seed default projectx prefs", t)
        }
    }
}
