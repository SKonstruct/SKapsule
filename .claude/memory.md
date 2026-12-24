# Project memory: SKapsule

Durable facts and gotchas that the code, README and CHANGELOG do not carry. Conclusions only; update in the same pass as the change.

## Shared pieces (also used by SKapsule-iOS)
- Licences: this app is PolyForm Noncommercial; bootstrap, frenchpress and skgfx are MPL-2.0 because the GPL-3.0 iOS app ships them too (never add MPL Exhibit B). Names, logo and icons are all rights reserved.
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
- Format `{format:"skapsule-controls", version:1, name, globalOpacity, actionBarVisible, nodes:[{id,xPercent,yPercent,scale,visible,autoRotate?,fixedBase?,aimOnly?}]}`. Control type, codes and labels always come from the app's own nodes. `floating` in old files is ignored (its old default was false for both sticks, so the key was not reused).
- Imports are untrusted: 64 KB, 64 nodes, finite numbers clamped, duplicate known id refused, unknown ids ignored, any structural error refuses the whole file.
- Code: `touch/TouchLayoutShare.kt`, `TouchLayoutPresets.kt` (a file in `filesDir`, read fresh because the launcher and `:game` are separate processes), `LayoutLibraryController.kt`. Change the format on both apps together; `testDebugUnitTest` guards it.
- The Layouts strings are English copies in every `values-*` until translated. In-game Layouts was verified by compile and unit tests only.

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
- `BrandLogoView` draws `res/raw/brand_logo.svg` (a copy of `brand/icon/logo.svg`: four pieces, outline then fill polygons) and is the one animation: `playIntro`, `startLoop`, `playDock`. `LauncherSplash` loops the home screen's own `title_logo` in the middle, then flies it to its slot (640 ms, pieces lock by 970, title out from 900, controls from 1050) once per process (never on recreation, never with the animator scale at 0); the game's boot overlay (`boot_logo`) uses intro then loop and stops itself when hidden, so no animator runs under the game.
- The system splash is the same glyph (`ic_splash_logo`, centred in the 288 dp canvas at the in-app size) on `brand_splash` (#161616); `setOnExitAnimationListener` removes it so the overlay carries on. SKapsule-iOS has the same view (`SKBrandLogoView`) and the same timings (80 ms stagger, 520 ms expo-out, 1.4 s wave, 160 ms flash).
- Verified on the AVD with screen recordings (cold start to home, game boot overlay). Not run on a real device or on API below 31.

## Event effects (as of 2026-12-17)
- `EventTheme` keeps the running event's window in `launcher_prefs` (`event_theme_*`), set from the news feed by title keyword (Winterfest); an empty feed keeps the last window. `EventEffects` (one per screen: Home, Mods, Web Tools) moves the screen's background to the window and puts `SnowView` between them, so snow is never above a view; screens switch their cards to `*_glass` drawables through its `onChange`. Android has no cheap backdrop blur, so glass is a translucent fill plus hairline.
- `SnowView`: 90 flakes in three batched `drawPoints`, Choreographer, gravity sensor (accelerometer fallback) remapped per display rotation, wraps at the edges; stops when paused, detached, hidden or with animations off. Sidebar switch "Event effects" (`event_effects`, default on).
- `EventMusic` plays `Kind.music` (Winterfest: the game's own `haven_winter.ogg`, unmodified) from the home screen; the `:game` process joins at the same position (`EXTRA_EVENT_MUSIC_START`) and fades out at render ready. No playback while another app plays.
- Battery Saver (`GfxSettings.batterySaver`) holds back shader effects, event effects and haptics, live in the game too. Shaders off in the middle of a game failed in `skgfx.c` (depth texture still attached, status `0x8cdd`); it is detached first now.
- Boot overlay background is the game's own loading picture, from the owner's install (`rsrc/ui/loading/images`: `readyroom.jpg` default `boot_bg.jpg`, `grinchlinassault.jpg` for Winterfest `boot_bg_winterfest.jpg`; owner's 2026-11-16 decision; never imply affiliation). The launcher passes the running event as `EXTRA_EVENT_THEME` because `:game` has its own prefs cache. The install has 27 such pictures; `EventTheme.Kind.boot` is where a new event's goes.
- Winterfest snow cap: `EventTheme.Kind.snowCap`; `GlassDrawable` strokes the card's top edge white with a fade down the corners (`cap`), and `EventEffects.KEEP` restores a view's own background (preset button). Also on Launch, the coffee button, the news card and selected filter pills (`EventEffects.cap`, an overlay `SnowCapDrawable`). Settings switch rows use 4dp padding; the Mods top block has `clipToPadding=false` so the filter rows reach the screen edge.
- Glass is `GlassDrawable`: a mostly opaque fill plus soft enlarged copies of the flakes under the card, redrawn each frame only while the snow runs (the card asks to be redrawn). Selected mod rows keep the plain selected look.
- Verified on the AVD (Home, Mods, Web Tools, boot overlay). Tilt response and frame cost were not measured on a phone.

## Graphics baseline work (as of 2026-12-17)
- Test setup: `render_quality=HIGH`, `compatibility_mode=false` in the game prefs (`files/home/.userPrefs/.java/.userPrefs/projectx/prefs.xml`, edit with `run-as` via `/data/local/tmp`), skgfx Shader effects OFF (`fx=false` in `files/gfx_settings.properties`; it confounds the picture), `debug.gl4es.trace 1` for GL/shader errors. With a saved Steam token: choose Steam, Launch, tap a character card outside the stick zones.
- Compat mode in the desktop client (re-read from the 2026-12-17 jar): ON = `ShaderStateConfig.Enabled` returns false (no GLSL materials, fixed function only), no fixed-function-to-GLSL emulation, `MaterialConfig.Original` picks different techniques, render effects forced off. OFF = every material runs the 19 GLSL 1.10 shaders in `rsrc/shader` (gl_* builtins, `boneMatrices[31]` skinning, wave and refract) plus generated fixed-function vertex shaders, so gl4es's shader translation and uniform limits are what draw the world.
- In-game teleports (`/help go`): alchemy arcade auction bazaar bechamel garrison guildhall haven hoh lab punch readyroom sybil townsquare training vise. Chat from the app: keyboard button, `adb shell input text`, Enter, then hide the IME.
- Strafe goes out as key C (67) only. R3 never strafed, and a scheme can leave Strafe unbound, so `PlaceHook` in the shared bootstrap gives it C then (checked in Haven in the iOS simulator; a player whose saved scheme binds Strafe to another key is not covered). The button is retired, the logic stays.
- News carousel strip is [last, items, first] on both apps so it wraps both ways.
- Root cause of the compat-off character artifacts (gl4es, shared by both apps): the game binds its own skin attributes (`boneIndices`, `boneWeights`) to 9 and 10 with `glBindAttribLocation`, but the driver put them on 3 and 4 (the colour arrays) and the FPE-derived program re-bound them straight at the driver, so gl4es's link step (`bind_user_attribs`) overrode them. Now an app bind is kept across links (the derived program records its binds) and only unbound user attributes get slots 6, 7, 1. The halfVector uniform is a vec4 (size 4). Diagnose with logging `glGetAttribLocation`/`glBindAttribLocation` and the enabled arrays per draw.
- Still seen after this: white fragments around some players' capes or wings, the smeared blue character-select background. The once-per-scene-load `GL2Encoder.cpp(5406)` error was gl4es calling `glGenerateMipmap` at the first draw on a texture nothing had been uploaded to (`texture_params.c`, size 0 and no internalformat); it is now skipped for such textures (state unchanged), and the trace line that blamed the next call (`glShaderSource`) was only where gl4es noticed it. Not in gl4es's `glTexImage2D` or FBO paths (they pass only unsized formats) and not skgfx. The character-select background and card frames looked different between emulator boots (planet and gold headers on one boot, dark blue blocks and grey headers on later ones, with and without that guard); the cause is not found.
- Skinned-body root cause (gl4es, fixed 2026-12-18): this driver (emulator ANGLE translator) drops `glUniformMatrix4fv` calls that target array elements past the first, and the game uploads `boneMatrices[i]` one element at a time, so only bone 0 landed and bodies collapsed or exploded. `GoUniformMatrix4fv` now sends the whole cached array through its base location (`uniform_t.elem`/`arrsize`). Found by reading values back with `glGetUniformfv` after each upload; attribute layout, indices and weights were fine. Not checked on a real device GPU. Only mat4 arrays are handled; other array uniforms (vec4, float) may have the same problem.
- `auto_target=false` is also added to an existing prefs.xml that lacks the key.

## Silverweave editor mode (as of 2026-12-18; next release after 3.1.0)
- Side-menu "Silverweave" (`LauncherActivity.openSilverweave`) downloads SKradle's rolling `editors` release: `skradle-editors-mobile.jar` (no desktop LWJGL classes or natives, which would shadow Android LWJGL; both apps use it) plus `editors.json` (`mobile_jar`, `game.code_sha256`). An older release with only the full jar is stripped on Android (`EditorsPack.strip`); iOS needs `mobile_jar`. Stored in `filesDir/editors/`, started through `GameActivity` with `EXTRA_EDITOR_CLASS` (env `SK_EDITOR_CLASS`/`SK_EDITOR_JAR`, cwd `files/sk`, game pcode jar on the class path, Steam sign-in skipped). Debug builds accept `--es com.skarm.launcher.EDITOR_CLASS <class>`. A game-jar hash differing from the manifest only warns.
- Overlay: cacio's `CTCScreen` buffer is polled (`GLFW.startAwtOverlay`, shared bootstrap), the GL canvas rectangle is zeroed so the 3D view shows through, frames go `nativeAwtFrame` -> `NativeBridge.onAwtFrame` -> `awt_overlay` ImageView. Touch comes from the native ring buffer, forwarded to `CTCAndroidInput`; Silverweave never calls `glfwPollEvents`, so the overlay thread drains it. Special keys and the wheel are forwarded (cacio `mouseWheel` is implemented in our fork); a two-finger drag is the wheel (`GameActivity.editorScroll`).
- Scale: cacio's screen is shrunk (`editorRenderScale` = 1 / (dpi/240)) and the overlay stretches it; the GL surface stays native-sized (see Silverweave on iOS, Layout). The canvas's 3D view is placed by a gl4es patch (`gl4es_skgfx_set_canvas_rect`: the default framebuffer's viewport and scissor are mapped into the canvas rectangle, sent by the shim as the frame changes). Avoid screen edges works in editor mode: `applyAvoidEdges` gives the surface and `awt_overlay` the same side margins (otherwise a black strip). `-Dflatlaf.uiScale` was tried and only scales FlatLaf's own metrics.
- LWJGL 3.4 prefers mimalloc, whose native is not shipped: `-Dorg.lwjgl.system.allocator=system` (sklauncher.c) or the editor's GL init dies with a NoClassDefFoundError.
- Open: the first tap after idle is dropped on the emulator; the two-finger scroll and key forwarding were not run on a device. Emulator: cold start takes 3-4 minutes, the sidebar gear tap did not open the drawer there so the sidebar button itself was not seen on screen.

## LWJGL 3.4.3 (as of 2026-12-19)
- `SKonstruct/lwjgl3` branch `wip/rebase_3.4.3` (same commit as `wip/rebase_3.4.1`, which is kept until deleted): AngelAuraMC's 3.4.1 fork with upstream tag 3.4.3 merged in (a rebase conflicted on commit 1 of 95; the merge had 3 conflicts: `build.xml`, `build-definitions.xml`, miniz, which upstream split into several files, so our Android `ftell`/`fseek` block lives in `miniz_zip.c`). Fork additions stay: the `lwjglx` module, glfw/core patches. Both apps point at it.
- 3.4.3 needs libffi 3.8.0 (new `ffi_call_plan_*` API); `liburing/compat.h` needs its `#ifndef __ANDROID__` closed after the merge; the build needs `JAVA_HOME` = JDK 25 (and `JAVA8_HOME`). The new `lwjgl-mimalloc` module ships on Android; iOS builds with `-Dbinding.mimalloc=false` (it downloads a prebuilt macOS library).
- iOS script specifics: libffi 3.8.0's generator also configures simulator targets, so `ci_build_ios.bash` keeps only `ios_device_arm64_platform` and touches the unused x86_64 headers; the pinned SHA-256 is the 3.8.0 tarball's.
- `GLFWNativeNSGL` is stubbed in the bootstrap like `GLFWNativeCocoa` (the real class's clinit needs `GLFW.getLibrary()`); without it the game logs "MacContextUpdate install failed" and runs on.
- Verified: Android emulator to character select, iOS simulator to the title screen, no crash. Not run in a world or on a device. Upstream is `LWJGL/lwjgl3`; keep AngelAuraMC as the base (we carry its Android/iOS port).

## Silverweave on iOS (as of 2026-12-19)
- iOS reports os.name "Mac OS X", so FlatLaf started its Aqua look and feel (missing in this JRE) and lwjgl3-awt picked its macOS canvas (needs JAWT). Fixes in the shared bootstrap: `readAsLinux` loads FlatLaf's `SystemInfo` with os.name "Linux" and restores it (a global `-Dos.name=Linux` breaks LWJGL's platform choice), and `PlatformMacOSXGLCanvas` shadows the macOS canvas with the same surface as `AndroidGLCanvas`. Verified in the iOS simulator: the editor opens, the model draws, the sidebar works.
- Menus: Swing opens File/Edit/View as their own heavyweight windows (the GL canvas is heavyweight). `restoreWindowsAboveCanvas` keeps their rectangle out of the cleared canvas, and each window that newly appears is validated and repainted once on the EDT; without that its box arrives empty in cacio's buffer. Verified on both apps.
- Layout: the frame's empty title bar is `JFrame` insets (top 35); the overlay crops it and the host makes cacio's screen 35 rows taller (`EDITOR_TITLE_ROWS` / `editorClass` +35), with the pointer mapped back (`awtX`/`awtY`: surface pixels to cacio's screen, plus the title offset). The 3D view stays at full resolution (surface not shrunk) and only the Swing screen is shrunk; skgfx shader effects are forced off in editor mode because the effect chain redirects the framebuffer the canvas viewport is mapped into. Host buttons (keyboard, FPS) sit above the overlay.
- gl4es: the game sets its viewport once, so `gl4es_skgfx_canvas_sync` (called from `glClear`) replays the last raw viewport and scissor when the canvas rectangle arrives or moves. The shim asks `nativeGetSurfaceSize` itself before computing the rectangle: Silverweave never creates a GLFW window, so `width`/`height` otherwise stay 1280x720 until a resize event.
- Simulator: `make sim-build` uses `out/sim/gl4es`, built only when missing, so delete `out/sim/gl4es/libgl4es.dylib` after changing gl4es. In the simulator a tap in the leftmost ~20 pt never reached the game (File is there); taps further in work; not seen on a device.

## Live events request (as of 2026-12-20)
- `/server-list/` answers HTTP 200 with body `500` unless the User-Agent is KnightLauncher's exact Chrome 23 string AND `machineId` is a name-based (v3, MD5) UUID. Ours is random per install (`machine_id` pref, `nameUUIDFromBytes` of 16 random bytes), never derived from the device. The same on iOS and SKradle. Only that request sends the UA; `/player-count/` takes any. `NewsFeedTest` pins the id shape and UA. It also answers `500` to an IP that has not called `GET /status/` first (checked through fresh proxy IPs: list 500 until /status/, then 200, even for a new id; `/player-count/` does not unlock it). KL does this at start, so every fetch greets `/status/` first and ignores the answer. A failed or non-feed answer is logged.

## Stick options and map button (as of 2026-12-23)
- `fixedBase` null means the stick's default (right fixed, left floating). `TouchControlManager.addMissing` fills it on load and raises a right stick still at 1.10 to 1.30; no `DEFAULT_LAYOUT_VERSION` bump, which would reset saved layouts. iOS `+addMissingTo:` matches.
- A fixed stick's view is 1.25x its circle (forgiving touch). Aim-only never touches RT, so lifting the aim thumb cannot cancel the Attack button's charge.
- `btn_map` is GLFW 66 (B, `Command.TOGGLE_MAP`), at (0.95, 0.20) to clear the standalone editor's Done button.
- Charge pulses (0.4 s, then every 0.22 s) are not the weapon's real charge time, which varies. Not felt on a real device.

## Sentry fixes (as of 2026-12-23, unreleased)
- Android 10 start-up crash (SKAPSULE-8, `libGLX.so.0` UnsatisfiedLinkError): LWJGL's `ndlopen` tail-calls `dlopen`, so the linker sees compiled Java as the caller and Android 10 uses the anonymous namespace: the default names miss, and naming `libgl4es.so` alone loads a second, uninitialized gl4es (SIGSEGV in `glGetError`). `sklauncher.c` replaces that native with `lwjgl_dlopen_impl`, which must not tail-call either. Checked on an API 29 emulator (3.1.2 crashes, this reaches the logon screen); not on a real phone.
- Updater download failures (no network or disk) are not reported; the first boot-watchdog stall is reported only if the player exits.
- Stale installs (SKAPSULE-8 and F): the CDN drops old version directories, so they answer 403. Getdown reads 403 as "proxy needed" and waits on a dialog headless never shows. `HeadlessGetdown.detectProxy` returns true and `requestProxyInfo` fails. Test: push the current `getdown.txt`, `digest.txt`, `digest2.txt` with the version line set old and both digest lines rehashed; it updates and reaches the logon screen. With no `digest2.txt`, getdown cannot recover, so `SkInstaller` refetches the manifest (same on iOS).
- Storage-full update errors are shown, not reported (`CrashReporting.isOutOfStorage`).

- "Files are damaged" 0.2 s after launch (SKAPSULE-8): `onResume` re-enabled Launch while `ensureRuntime` was still unpacking, on every fresh install or app update. `ensureRuntime` must leave it disabled on every path until the install ends.
- SKAPSULE-C counted time in the background as a stall; the boot watchdog only counts while the activity is started (iOS: paused between background and foreground, and while the sign-in is up).

## Sharp HUD and effects (as of 2026-12-24)
- The HUD layer starts at a `glOrtho` as wide as the window, so the size the game was told must equal the real surface, or the HUD stays in the scene. `skgfx_present` runs the effects only over a frame whose HUD start was found (`ui_active`, or already done in the scene); otherwise occlusion is drawn over the game's windows. The world's projection is sampled only before the HUD start, or the HUD's 3D pictures replace it and the effects flicker. Checked in Haven in the iOS simulator; on Android only at the logon screen.
- Title font: `res/font/unbounded_medium.ttf` (static 500 cut of Unbounded, OFL-1.1, licence in its name table), on page titles only; no `textStyle="bold"` (it would be faked). The same file is in SKapsule-iOS, SKradle and SKapsule-NX.

## Headless getdown dead ends (as of 2026-12-24)
- `SkBootstrap` runs getdown a second time when the failure says "timed out"; any other failure is final.
- Getdown's proxy paths never call fail or exit, so headless waited out the stall limit. The shared `HeadlessGetdown.detectProxy` never gives up (403, or the 5 s probe missing) and `requestProxyInfo` fails. Offline, an installed game still launches and a fresh one fails with `m.init_error`.
- Offline Steam QR retries wait 2 s times the attempt number (about 30 s in all).

## What mods can read (as of 2026-12-23)
- Code mods run inside the game's JVM: nothing the game holds or can read is safe from a deliberate one; hiding only stops casual reads. The saved web password reaches `SkBootstrap` once through `nativeTakeWebLogin`, never the environment or argv. The Steam token file and its key are still readable.
- Steam: the token is saved as soon as the user approves, `logOnAgain` retries a cut-off logon, and `getAuthSessionTicket` reopens a dropped connection with the stored token (reconnect checked once in the iOS simulator by forcing `client.disconnect()`; not with a real network change).
- Test a web login: `adb root`, then `am start -n com.skarm.launcher/.GameActivity` with `--es com.skarm.launcher.LOGIN_MODE Web`, `.WEB_USER`, `.WEB_PASS`; expect `main(2 args)`.
