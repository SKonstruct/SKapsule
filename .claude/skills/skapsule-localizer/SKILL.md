---
name: skapsule-localizer
description: >-
  Translate or fix UI strings in SKapsule Android (launcher/app/src/main/res/values-*/strings.xml) for Spiral Knights
  in the 12 supported languages, add a language, and verify key parity and placeholders. Use when asked to translate,
  localize, fill in missing or untranslated strings, review a translation, or add a language.
---

# SKapsule Android UI Localizer

English (`launcher/app/src/main/res/values/strings.xml`) is the source. Targets, 12 locales:
`values-ar`, `-de`, `-es`, `-et`, `-fr`, `-it`, `-ja`, `-pl`, `-pt-rBR`, `-ru`, `-zh-rCN`, `-zh-rTW`.

## Paths

- Source: `launcher/app/src/main/res/values/strings.xml` (about 220 strings, no plurals or string arrays today)
- Targets: `launcher/app/src/main/res/values-<lang>/strings.xml`
- Locale list: `launcher/app/src/main/res/xml/locales_config.xml`
- Check: `launcher/app/src/test/java/com/skarm/launcher/StringsParityTest.kt`

## Find what is left

A target file is a full copy of the English keys; an untranslated entry is identical to English. List them per language
(run in `launcher/app/src/main/res`), then translate each except names and symbols (`app_name`, `gfx_fps`, `mode_web`,
`sidebar_github` stay as they are; cognates such as "Server" may legitimately match):

```bash
python3 - <<'EOF'
import glob, re
rx = re.compile(r'<string name="([^"]+)"(?![^>]*translatable="false")[^>]*>(.*?)</string>', re.S)
read = lambda p: dict(rx.findall(open(p, encoding="utf-8").read()))
en = read("values/strings.xml")
for f in sorted(glob.glob("values-*/strings.xml")):
    same = [k for k, v in read(f).items() if en.get(k) == v]
    print(f.split("/")[0], len(same), same)
EOF
```

Work one language at a time. Read the English entry's neighbouring comments and the Kotlin/XML that uses the key
(`grep -rn "R.string.<key>\|@string/<key>" launcher/app/src/main`) when the meaning is unclear (a button, a title, a sentence).

## Format rules (`strings.xml`)

1. Translate only the text inside `<string name="...">` (and `<item>` inside `<plurals>` or `<string-array>` if they are
   ever added). Skip `translatable="false"` entries: they live only in `values/` (`language_name_*`, each language in
   itself), never in a target file.
2. Never add, remove, rename or reorder keys; keep `name` attributes, comments, whitespace and valid XML. The English
   file decides the key set.
3. **Placeholders**: keep `%1$s`, `%2$d`, `%s`, `%d` exactly. Positional ones may be reordered when the grammar needs
   it; never dropped, added or edited. Keep `%%` for a literal percent sign (`%1$d%%`). The test only compares `%s`,
   `%d` and `%f` forms, so check `%%` and `\n` yourself.
4. **Escapes** (a mistake fails the Gradle resource compile, not the unit test): apostrophe as `\'`, inner double quote
   as `\"`, `&amp;` / `&lt;` for `&` and `<`, `\n`, `\\`, Unicode escapes (`−`, `♥︎`) and inline
   `<b>` / `<a>` tags stay as in English. A string starting with `@` or `?` must be escaped (`\@`, `\?`).
   Typographic quotes (’ “ ”, `「」`) need no escape and are fine for languages that use them.
5. **Plurals** (none today; follow this if one is added): one `<item quantity="…">` per category of the language:
   `ar` zero, one, two, few, many, other · `ru`, `pl` one, few, many, other · `de`, `es`, `fr`, `it`, `pt-rBR`, `et`
   one, other · `ja`, `zh-rCN`, `zh-rTW` other. Android lint fails an item set that does not match the language.

## Translation rules

- **Never translate**: `SKapsule`, `SKradle`, `Spiral Knights`, `Steam`, `Java`, `Discord`, `Tortodrone`, `Silverweave`,
  `Knight Launcher`, `Flamingo`, `Crucible`, `SirDank`, `Minecraft-style`, file and format names (`.json`, `.zip`, `APK`,
  `JAR`), URLs, version numbers, key names.
- **Game terms** follow the official Spiral Knights localisation when there is one (`Crystal Energy`, `Mist Energy`,
  `Clockworks`, `Haven`, `Heat`, `Arsenal`, `Crowns`, `Depths`, `Vana`); otherwise keep the English term.
- **Length**: buttons, tabs and menu items are 1–3 words, the shortest natural form (they clip otherwise). Explanations
  are plain, friendly sentences, not word for word. A one-word English label that becomes a sentence will not fit.
- **Register**: informal-polite software voice. `de`: avoid addressing the reader with "du"; prefer neutral or
  imperative wording. `fr`: "vous". `ru`: "вы". `ja`: です/ます.
- **Consistency**: one term per concept across the file (Mods, Servers, Settings, Launch, Tools, Backup, Restore,
  Players online). Search the file for the existing term before choosing a new one.
- `ja`, `zh-rCN`, `zh-rTW`: no spaces between words, full-width punctuation.
- `ar`: right-to-left UI. Keep Latin names, numbers and placeholders in place, use Western digits, never insert bidi
  control characters.
- Pure names, numbers and symbols (`FPS %1$d`, `FPS --`, `+`, `−`, `GitHub`, `Discord`, `Official`, `Web`,
  `Steam`) are copied unchanged.

## Add a language

1. `values-<lang>/strings.xml` with every key of `values/strings.xml` except `translatable="false"` ones.
2. A `<locale android:name="<tag>" />` in `xml/locales_config.xml` (`values-pt-rBR` is `pt-BR`).
3. A `language_name_<code>` entry, in the language itself and `translatable="false"`, in `values/strings.xml`, and
   its row in the language map in `LauncherActivity.kt` (`"pt-BR" to R.string.language_name_pt_br, …`).
4. The language's plural categories above, if plurals exist.

## Verify

```bash
cd launcher && ./gradlew :app:testDebugUnitTest --tests "com.skarm.launcher.StringsParityTest" --no-daemon
```

The test covers: every `values-*` has exactly the English keys, `%s`/`%d`/`%f` placeholders match, and each language is in
`locales_config.xml`. It does not cover escapes, `%%`, plurals or whether the text fits. `./gradlew :app:assembleDebug`
(or `:app:processDebugResources`) catches a bad escape. After a large pass, read the diff of one language for stray
English, doubled spaces and untouched keys. Report which languages and how many strings changed, and what was left
English on purpose.
