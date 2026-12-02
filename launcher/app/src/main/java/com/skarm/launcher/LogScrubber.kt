package com.skarm.launcher

/** Credentials, tokens, cookies, emails, SteamID64s and private paths; applied to shared logs and everything sent to Sentry. */
object LogScrubber {
    private const val SECRET_KEYS =
        "FRENCHPRESS_STEAM_USER|FRENCHPRESS_STEAM_PASS|SK_WEB_USER|SK_WEB_PASS|pass(?:word|wd)?|(?:refresh_?|access_?)?token|" +
            "session(?:id)?|auth|cookie|ticket|secret|api[_-]?key"

    // "token":"abc" / "password": "abc"
    private val JSON_SECRET = Regex("(?i)(\"(?:$SECRET_KEYS)\")\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"")

    // Authorization: Bearer abc.def  (the generic rule below would stop at "Bearer")
    private val AUTHORIZATION = Regex("(?i)\\b(authorization)\\s*[:=]\\s*(?:(?:bearer|basic)\\s+)?\\S+")

    // The launcher's own credential variables: a password may hold spaces, so the value runs to the end of the line.
    private val OWN_ENV = Regex("(?i)\\b(FRENCHPRESS_STEAM_USER|FRENCHPRESS_STEAM_PASS|SK_WEB_USER|SK_WEB_PASS)\\s*=[^\\r\\n]*")

    // token=abc, password: abc, steam_password=abc, client_secret: abc (a prefix needs a separator, so "bypass" stays)
    private val KEYED = Regex("(?i)\\b((?:[a-z0-9]+[_.-])*(?:$SECRET_KEYS))\\s*[=:]\\s*\\S+")

    private val EMAIL = Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]{2,}")
    private val STEAM_ID64 = Regex("\\b7656119\\d{10}\\b")

    /** [appDirs] are private directories (the data dir in both spellings) shown as `<app>`. */
    fun scrub(text: String, appDirs: List<String> = emptyList()): String {
        var out = text
        for (dir in appDirs) if (dir.length > 1) out = out.replace(dir, "<app>")
        return out
            .replace(JSON_SECRET, "$1:\"[redacted]\"")
            .replace(AUTHORIZATION, "$1: [redacted]")
            .replace(OWN_ENV, "$1=[redacted]")
            .replace(KEYED, "$1=[redacted]")
            .replace(EMAIL, "[redacted-email]")
            .replace(STEAM_ID64, "[steamid]")
    }
}
