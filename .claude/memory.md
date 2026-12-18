# Project memory: SKapsule

Durable facts and gotchas that the code, README and CHANGELOG do not carry. Conclusions only; update in the same pass as the change.

## Shared pieces (also used by SKapsule-iOS)
- `external/bootstrap`, `external/frenchpress`, `external/skgfx` are forks shared with SKapsule-iOS. Commit once on the fork's `main`, then point both apps at that commit. Keep the layout share fixtures identical in both apps (`src/test/resources/` here, `Natives/Tests/fixtures/` there).
- The Android frenchpress jar is gitignored: run `build-frenchpress-android.sh`, then `stage-launcher-assets.sh`, before Gradle.
- `build-cacio-android.sh` reuses stale ignored `external/caciocavallo17/*/target` classes. Delete the `target` dirs and build with a JDK 25 `CACIO_JAVA_HOME`, or CTCToolkit gets "Unresolved compilation problems" and every launch dies with `-javaagent failed`.

## Steam sign-in (frenchpress, `SkBootstrap.signInToSteam`) (as of 2026-11-28)
- Shows a QR (`beginAuthSessionViaQR`) approved in the Steam app, plus a "Use username and password" form (`SteamSession.signInWithPassword`: credentials collected before connecting, always a typed Guard code, password kept in memory, only the refresh token stored). Cancel means web account.
- Runs before the game and is skipped when a token file exists. Shown in portrait before the game turns landscape (`GameSignInActivity`).
- `NativeBridgePrompt` looks up the form natives independently so QR still works on a host without them.
- Verified: builds, unit tests, QR render/decode, Cancel, restart on connection drop. Not verified: the form on screen, a real credentials login, Guard code flow, wrong-password retry, same-device Steam app hand-off.

## Combat buttons follow the game (as of 2026-11-30)
- `external/bootstrap` `SkClassLoader` rewrites the `com.threerings.projectx.data.ProjectXSceneConfig` constructors (JDK 25 `java.lang.classfile`) to call `PlaceHook.placed`. A level is a `dungeon.data.LevelSceneConfig` chain or anything in a `...projectx.dungeon.` package.
- The hook leaves `sk.place.state`; `SkBootstrap` polls it into `nativeCombatState` (0 idle, 1 level, -1 unknown). Buttons show for anything but 0. Game classes are obfuscated; only the streamed config class names are stable.
- If a game update breaks it, look for `[SkBootstrap] place hook:` in the log.
- Strafe: while R3/Strafe is held the game keeps the player facing where they are, so `StrafeInput` holds it only for the latch and for the left stick moving alone, never while the right stick aims. `auto_target` is the pref key (seeded false).

## Discord crash (Sentry SKAPSULE-A) (as of 2026-12-06)
- The game's own `com.threerings.discord.DiscordClient` loads `discord_partner_sdk` in a static initialiser; the missing native library is an `Error`, which the game does not catch. `SkClassLoader` rewrites its constructors to throw `RuntimeException` (`PlaceInstrumenter.failConstructors`), which the game catches and logs. If it returns, check `[SkBootstrap] discord:` log lines.

## Touch layout share (as of 2026-11-26)
- Format `{format:"skapsule-controls", version:1, name, globalOpacity, actionBarVisible, nodes:[{id,xPercent,yPercent,scale,visible,floating?}]}`. Only the arrangement travels; control type, codes and labels always come from the app's own nodes.
- Imports are untrusted: 64 KB, 64 nodes, finite numbers clamped, duplicate known id refused, unknown ids ignored, any structural error refuses the whole file.
- Code: `touch/TouchLayoutShare.kt`, `TouchLayoutPresets.kt` (a file in `filesDir`, read fresh because the launcher and `:game` are separate processes), `LayoutLibraryController.kt`. Change the format on both apps together; `testDebugUnitTest` guards it.
- The Layouts strings are English copies in every `values-*` until translated. In-game Layouts and floating sticks were verified by compile and unit tests only.

## Game cursor (as of 2026-11-26)
- "Show mouse cursor" draws the game's own cursor art: the bootstrap `GLFW.java` shim captures `glfwCreateCursor`/`glfwSetCursor` images and calls `nativeSetCursor` (`sklauncher.c` -> `NativeBridge.onCursorImage` -> `GameActivity`). The emulator has no full game, so this is untested in-game on Android.

## Issue #45 (crash after about an hour) (as of 2026-11-25)
- Native out-of-memory (`Scudo ... Out of Memory` in the GLES driver), not the Java heap: RSS grows about 40 MB/min while the heap is flat. Lowering `-Xmx` would not help. `mem.log` records a per-minute PSS split (java/native/gfx/code/other) to show what grows. No fix shipped.

## Shader effects (skgfx mobile) (as of 2026-11-29)
- One switch, off by default ("Shader effects (experimental)"). `FX_*` constants in `skgfx.c` must equal the desktop schema defaults (`SkGfxMobileDefaultsTest`). Mobile GPU cost is unmeasured.
- Emulator test: AVD `pixel_9_pro`, write `fx=true` into `files/gfx_settings.properties` with `run-as` (absolute path), start through the launcher's Launch button.

## Mods page (as of 2026-12-15)
- `ModsActivity` plus `ModsState`/`ModsScan`/`ModsImport`/`ModsList` replace the old "Get SirDank's modpack" button. State is `.skapsule-mods.json` in the mods folder (SKradle's `.skradle-mods.json` shape: `disabled`, `order`, `auto_sort`, `presets`); the pack manifest stays `.modpack-synced`. SKapsule-iOS ports the same rules (`SKMods*`); fixtures `mods-state-*.json` are identical in both repos.
- Apply (`ModsApplier`) takes only enabled mods, `.jar` like `.zip`, saved order when Automatic order is off; the mods fingerprint is the enabled files plus that order. Nothing else in the apply pipeline changed.
- A damaged state file is an error on the page, never "all on". `GithubLimitedException` and `ModsState.DamagedException` are `UserActionException`s, so they are not Sentry-reported.
- The app UI is dark-only on purpose, so the page has no light variant. Verified on the AVD (list, switch, long-press select, 1.5x font); the system picker, real apply with disabled/reordered mods, a real `.jar` mod and a rate-limited sync were not run.

## App icon (as of 2026-12-15)
- Pink glyph on `ic_launcher_background` (white, black in `values-night`); minSdk 26, so the legacy webps are fallbacks only. Regenerate everything with `scripts/render-icons.py <brand checkout>`.

## Touch controls, E key (as of 2026-12-17)
- `btn_interact` (E, GLFW key 69, The Watch's interact key) sits below Strafe; `loadLayout` adds it to saved layouts that lack it. Same id and position in SKapsule-iOS. `LIBGL_TRACE` (gl4es, set from `debug.gl4es.trace`) logs GL errors with their call site.

## Pack preset and player count (as of 2026-12-17)
- The "SirDank's Modpack" preset = (synced ∪ known pack names) ∩ present. `.modpack-known` records every name the remote pack listed at the last status check; it is never a claim, so nothing is deleted because of it (files that merely matched stay the player's).
- Home player count: Knight Launcher service `playerCount` (`flamingo...:6060/player-count/history/`, cleartext allowed for that host) first, Steam count x 1.4 only as fallback; the tap breakdown exists only for the fallback. SKradle works the same way.

## Splash and loader (as of 2026-12-17)
- `BrandLogoView` draws `res/raw/brand_logo.svg` (a copy of `brand/icon/logo.svg`: four pieces, outline then fill polygons) and is the one animation: `playIntro`, `startLoop`, `playExit`. `LauncherSplash` plays loop then exit over the home controls once per process (never on recreation, never with the animator scale at 0); the game's boot overlay (`boot_logo`) uses intro then loop and stops itself when hidden, so no animator runs under the game.
- The system splash is the same glyph (`ic_splash_logo`, centred in the 288 dp canvas at the in-app size) on `brand_splash` (#161616); `setOnExitAnimationListener` removes it so the overlay carries on. SKapsule-iOS has the same view (`SKBrandLogoView`) and the same timings (80 ms stagger, 520 ms expo-out, 1.4 s wave, 160 ms flash).
- Verified on the AVD with screen recordings (cold start to home, game boot overlay). Not run on a real device or on API below 31.

## Event effects (as of 2026-12-17)
- `EventTheme` keeps the running event's window in `launcher_prefs` (`event_theme_*`), set from the news feed by title keyword (Winterfest); an empty feed keeps the last window. `EventEffects` (one per screen: Home, Mods, Web Tools) moves the screen's background to the window and puts `SnowView` between them, so snow is never above a view; screens switch their cards to `*_glass` drawables through its `onChange`. Android has no cheap backdrop blur, so glass is a translucent fill plus hairline.
- `SnowView`: 90 flakes in three batched `drawPoints`, Choreographer, gravity sensor (accelerometer fallback) remapped per display rotation, wraps at the edges; stops when paused, detached, hidden or with animations off. Sidebar switch "Event effects" (`event_effects`, default on).
- Boot overlay background is the game's own loading picture, from the owner's install (`rsrc/ui/loading/images`: `readyroom.jpg` default `boot_bg.jpg`, `grinchlinassault.jpg` for Winterfest `boot_bg_winterfest.jpg`; owner's 2026-11-16 decision; never imply affiliation). The launcher passes the running event as `EXTRA_EVENT_THEME` because `:game` has its own prefs cache. The install has 27 such pictures; `EventTheme.Kind.boot` is where a new event's goes.
- Winterfest snow cap: `EventTheme.Kind.snowCap`; `GlassDrawable` strokes the card's top edge white with a fade down the corners (`cap`), and `EventEffects.KEEP` restores a view's own background (preset button). Also on Launch, the coffee button, the news card and selected filter pills (`EventEffects.cap`, an overlay `SnowCapDrawable`). Settings switch rows use 4dp padding; the Mods top block has `clipToPadding=false` so the filter rows reach the screen edge.
- Glass is `GlassDrawable`: a mostly opaque fill plus soft enlarged copies of the flakes under the card, redrawn each frame only while the snow runs (the card asks to be redrawn). Selected mod rows keep the plain selected look.
- Verified on the AVD (Home, Mods, Web Tools, boot overlay). Tilt response and frame cost were not measured on a phone.

## Graphics baseline work (as of 2026-12-17)
- Test setup: `render_quality=HIGH`, `compatibility_mode=false` in the game prefs (`files/home/.userPrefs/.java/.userPrefs/projectx/prefs.xml`, edit with `run-as` via `/data/local/tmp`), skgfx Shader effects OFF (`fx=false` in `files/gfx_settings.properties`; it confounds the picture), `debug.gl4es.trace 1` for GL/shader errors. The emulator keeps a Steam token: choose Steam, Launch, tap a character card outside the stick zones.
- Compat mode in the desktop client (re-read from the 2026-12-17 jar): ON = `ShaderStateConfig.Enabled` returns false (no GLSL materials, fixed function only), no fixed-function-to-GLSL emulation, `MaterialConfig.Original` picks different techniques, render effects forced off. OFF = every material runs the 19 GLSL 1.10 shaders in `rsrc/shader` (gl_* builtins, `boneMatrices[31]` skinning, wave and refract) plus generated fixed-function vertex shaders, so gl4es's shader translation and uniform limits are what draw the world.
- In-game teleports (`/help go`): alchemy arcade auction bazaar bechamel garrison guildhall haven hoh lab punch readyroom sybil townsquare training vise. Chat from the app: keyboard button, `adb shell input text`, Enter, then hide the IME.
- Strafe goes out as R3 (button 10) and key C (67): the game binds Strafe to both (`Command.STRAFE`).
- News carousel strip is [last, items, first] on both apps so it wraps both ways.
- Root cause of the compat-off character artifacts (gl4es, shared by both apps): the game binds its own skin attributes (`boneIndices`, `boneWeights`) to 9 and 10 with `glBindAttribLocation`, but the driver put them on 3 and 4 (the colour arrays) and the FPE-derived program re-bound them straight at the driver, so gl4es's link step (`bind_user_attribs`) overrode them. Now an app bind is kept across links (the derived program records its binds) and only unbound user attributes get slots 6, 7, 1. The halfVector uniform is a vec4 (size 4). Diagnose with logging `glGetAttribLocation`/`glBindAttribLocation` and the enabled arrays per draw.
- Still seen after this: white fragments around some players' capes or wings, the smeared blue character-select background, Slayin-Hunter's body missing in character select. A texture-format GL error (`GL2Encoder.cpp(5406)`, an unsized or non-renderable internalformat) shows once per scene load on the emulator; the gl4es trace blames the next call.
- `auto_target=false` is also added to an existing prefs.xml that lacks the key.
