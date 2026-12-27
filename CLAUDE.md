# CLAUDE.md

Instructions for AI coding agents (Jules, Codex, Claude Code, Cursor, etc.) working in
this repo. The goal is for agent-authored changes to be indistinguishable in style and
scope from human-authored ones, so reviewers don't have to launder them through a
second pass.

If a request conflicts with anything below, **stop and ask** rather than guess.

---

Project memory (decisions and gotchas not in the code): @.claude/memory.md

---

## What this project is

SKapsule is an unofficial Android (arm64) port of *Spiral Knights*. The Android app
(`launcher/`) boots a bundled JRE that runs the real desktop game client, with native
shims (gl4es, openal-soft, LWJGL Android, caciocavallo, frenchpress) supplying what
the desktop client expects from its host platform. See [README.md](README.md) for the
full picture and [the layout section](README.md#repository-layout) for what lives
where.

The buildable Android project is `launcher/`. Everything else under the repo root is
either a native-component submodule or a build/CI script.

---

## Build & verification

Test emulator: AVD `pixel_9_pro` is Android 17 / API 37 (`system-images;android-37.0;google_apis`, 4 KB pages),
which boots the game to the logon screen. `pixel_9_pro_16k` (API 37.2, 16 KB pages) is kept to check
page-size support: the app's own libraries are 16 KB aligned, but the bundled JRE (`assets/jre25`) is
not (33 of its 34 libraries are 4 KB aligned), so the JVM fails to start there (`libjli.so` ... "program
alignment (4096) cannot be smaller than system page size (16384)"). A 16 KB-aligned JRE build is needed
before 16 KB-page devices work.

Don't blind-edit. Before claiming a change works, build the affected component:

- **Everything:** `./scripts/build.sh [debug|release] [--natives] [--test] [--install]` builds missing natives,
  stages the assets and assembles the APK, with the right JDKs found for you (`--help`).
- **Launcher / Kotlin / Java (`launcher/`):** `cd launcher && ./gradlew :app:assembleDebug`
  (or `assembleRelease`). Use JDK 25 as `JAVA_HOME`. A successful compile is the
  minimum bar; for behavior changes, also run the relevant unit tests
  (`./gradlew :app:testDebugUnitTest`).
- **Native submodules (`external/gl4es/`, `external/openal-soft/`, `external/lwjgl3/`, `external/caciocavallo17/`,
  `external/frenchpress/`; `external/skgfx/` is C compiled by the launcher's CMake, no script):** rebuild via the matching script in `scripts/`. Each script
  expects specific JDKs in its environment — see
  [README §Building from source](README.md#building-from-source-developers) for the
  full matrix. In particular, `build-lwjgl3-android.sh` needs both `JAVA_HOME` →
  JDK 25 and `JAVA8_HOME` → JDK 8 (the JDK-8 `rt.jar` feeds LWJGL's Java-8
  multi-release layer, and no later JDK ships it). If you touch a submodule, the
  *outer* repo must also be updated (the submodule pointer is what CI builds from).
- **CI is the canonical recipe.** [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml)
  is the source of truth for the from-source build. If your change requires a build
  step that isn't in CI, that's a red flag — surface it.
- **Dependabot** ([.github/dependabot.yml](.github/dependabot.yml)) proposes weekly updates to the
  pinned actions and the Gradle wrapper, plugins and libraries. The `Test` workflow runs on its
  PRs; an AGP, Kotlin or NDK bump still needs an emulator launch before merging.

If you cannot run the build in your sandbox, say so explicitly in the PR. Do **not**
claim a change is verified when it isn't.

---

## Scope discipline

The single most common failure mode for agentic PRs in this repo is **overreach**:
splitting one logical change across multiple "micro" PRs, or piling unrelated cleanups
into a feature PR. Don't do either.

- **One PR = one logical change.** A perf pass on a single file is one PR, not three.
  Four trivial commits that each touch `TouchControlOverlay.kt` should have been one.
- **Don't bundle drive-by cleanups** (unused imports, formatting, reorders) into a
  feature/fix PR. If you spot them, mention them in the PR description and let the
  human decide — or open a separate, clearly-scoped `chore:` PR.
- **Don't refactor opportunistically.** If the task is "fix bug X", fix bug X. Don't
  also rename variables, extract helpers, or reflow code that isn't part of the fix.
- **Don't add features, abstractions, or config knobs that weren't asked for.** Three
  similar lines is better than a premature abstraction. No "future-proofing."
- **Don't add error handling, fallbacks, or validation for scenarios that can't
  happen.** Trust internal callers and framework guarantees. Validate only at system
  boundaries.
- **Don't write new files when an existing one will do.** Never create
  documentation/README files unless explicitly asked.

When in doubt about scope, smaller is better, and "ask first" is always allowed.

---

## Commit & PR conventions

Match the existing history. Run `git log --oneline -30` before writing your first
commit message.

**Format:** [Conventional Commits](https://www.conventionalcommits.org/), lowercase
type, lowercase subject, no trailing period, no emoji:

```
feat: add initial support for touch controls
fix: make touch controls work without physical gamepad attached
perf: optimize hot loop in TouchControlOverlay onTouchEvent
chore: bump lwjgl3
test: add unit tests for NativeBridgePrompt fallback logic
```

Common types in this repo: `feat`, `fix`, `perf`, `chore`, `test`, `docs`.

**Subject style:**
- Imperative mood ("add", "fix", "bump") — not "added", "fixes", "bumping".
- Lowercase. No emoji (⚡, 🚀, ✨ etc. — none). No Title Case.
- Aim for ≤ ~72 chars. Backticks around symbol names are fine when they help
  (`` perf: optimize hot loop in TouchControlOverlay `onTouchEvent` ``).

**Bodies:**
- Most commits in this repo are title-only. Don't pad with a body unless there's
  genuine context (the *why*, a non-obvious tradeoff, a linked issue, a workaround for
  an upstream bug). A body that just restates the diff in prose is noise — delete it.

**PR titles:** same rules as commit subjects. **PR descriptions:** explain *why*,
list the user-visible effect, and call out anything reviewers should double-check
(performance assumptions, behavior changes, files you didn't touch but considered).

---

## Changelog & releasing

- Every user-visible change goes into `CHANGELOG.md` under `## Unreleased` (Added / Changed /
  Fixed) in the same change. It becomes the release notes, so write it for players.
- To release: rename `## Unreleased` to `## <version>` (no `v`) and merge, then Actions →
  **Release APK** → Run workflow, with the version. It builds and signs the APK from `main`
  and, only if that succeeds, creates the `v<version>` tag and the release, with that
  changelog section followed by GitHub's generated notes. Never push the tag yourself: a
  failed build leaves nothing behind, so just run it again. Nothing commits automatically.
- The release workflow also records the release (`skapsule@<version>`) and a `production` deploy in Sentry, so each issue shows the release it first appeared in. It needs the repo secret `SENTRY_AUTH_TOKEN` (an org token with `project:releases`); without it that step is skipped.
- Versions only go up: the APK's versionCode is derived from the version (`X.Y.Z` →
  `X*10000 + Y*100 + Z`), and Android refuses to install a lower one over a higher one. The release workflow rejects a version
  that is not newer than the latest release.

## Code style

### Kotlin / Java (launcher)

- Match the surrounding file. Indentation, brace placement, import order, and naming
  should be invisible in the diff.
- **Comments: write fewer.** Only comment the *why* when it's non-obvious — a hidden
  constraint, a subtle invariant, a workaround. Don't write comments that restate
  what well-named code already says. Don't write comments that reference the task
  ("added for perf pass", "cached for fast updates") — those rot. One line each; keep license,
  toolchain and provenance comments. The `skonstruct-comment-cleanup` Claude skill audits them.
- No `TODO(agent):`, `FIXME(jules):`, or similar agent-attribution markers in code.
- Don't reformat or reorder code you aren't otherwise changing. A noisy diff hides
  the real change.
- Don't add `@Suppress` annotations or lint-disable comments to make warnings go
  away — fix the cause.
- Don't introduce new dependencies, Gradle plugins, or Kotlin compiler flags without
  asking.

### Native (C/C++ submodules)

- Touch submodules only when the task requires it. Most tasks land entirely in
  `launcher/`.
- Prefer upstreaming fixes to the submodule's own repo over carrying local patches.
  If you must patch, the patch belongs in the submodule, and the outer repo's commit
  bumps the submodule pointer.

### Build scripts (`scripts/`, Gradle, CI)

- Keep them readable and reproducible. CI must be able to run them unattended.
- Don't add interactive prompts or assume a developer machine layout.

---

## Graphics pass (`external/skgfx/mobile/skgfx.c`)

The FPS counter, sharpening, Sharp HUD and the shader effects (`skgfx_set_fx`: the scene target keeps its depth as a
texture, the world projection is read from gl4es' matrix; off without ES 3 or the depth-texture extensions; see the Shader
effects bullet below). Ported from KnightLauncherPlus's `skgfx`; **`skgfx.c` and
`skgfx.h` come from the `external/skgfx` submodule (`mobile/`, single source: SKonstruct/skgfx, MPL-2.0), shared
with SKapsule-iOS.** Change them in that repo, then bump the submodule pointer here. CMake reads them from there.

- **Redirect:** gl4es maps the game's framebuffer 0 to `glstate->fbo.mainfbo_fbo`. The gl4es fork
  exports `gl4es_skgfx_set_main_framebuffer()` and a small hook table (`gl4es_skgfx_hooks`: ortho,
  draw, viewport, scissor, blendfunc), all NULL unless the host sets them. The game then draws into
  our scene target and `skgfx_present` puts it on the window (CAS when asked) before the swap. These
  gl4es patches belong to our fork only; do not offer them upstream.
- **Settings:** `GfxSettings` (FPS on, sharpening %, Sharp HUD) plus the resolution slider. The offscreen
  path is on when sharpening > 0 or (Sharp HUD and scale < 1); otherwise the old `setFixedSize` path.
- **What the game believes its size is** (`skgfx_believed_size`, mirrored by `GfxSettings.gameSize`, which
  also drives touch mapping): the scene size, or the full window with Sharp HUD (the game lays out and
  rasterises text at full size; its viewport and scissor are scaled down for the scene, as in KLP).
  Changes are told to the game as a framebuffer-size event (`EV_FRAMEBUFFER_SIZE`): before this, a live
  Resolution change never reached the game.
- **GL discipline:** anything gl4es tracks (viewport, scissor, blend, framebuffer) changes through its own
  entry points; everything else (our programs, bindings, vertex attribute 0, texture units 0 to 2) is saved
  and restored exactly. No GL text: the FPS counter is a `TextView` fed by `skgfx_frames()`. Fails open:
  a shader, framebuffer or hook problem leaves the game drawing straight into the window.
- **Sharp HUD start** is the first full-window `glOrtho` after 20 depth-tested draws (as KLP). Not
  supported: MSAA on the layer, a game screenshot taken while the HUD is being drawn.
- **Measured** (emulator, software GPU, login screen): 16 fps at either resolution (CPU/JVM-bound), the
  present pass ~45-50 ms per frame there (SwiftShader: says nothing about a phone). Not measured: real
  device fps and GPU time (`adb shell setprop debug.skgfx.time 1` before the game starts logs the pass's
  GPU ms every 120 frames), in-world Sharp HUD (needs a login), thermals over 10 minutes.
- **Shader effects** (`GfxSettings.shaderEffects`, key `fx`, experimental, off by default, switch in the controls settings dialog; quality `fxQuality`, key `fx_quality`, 0 to 3): quality 0
  is ambient occlusion (6 samples, half size, a third from 1000 lines up, depth-aware 5-tap blur), a quarter-size bloom and a grade
  (GLSL ES 1.00); 1 to 3 run their own `FX2_*` chain (GLSL ES 3.00: shadows, lamp light, bounced light from High, floor reflections
  at Ultra; lights read through gl4es' getters) and fall back to 0 where it does not build. The `FX_*` look constants equal the desktop schema defaults
  (`SkGfxMobileDefaultsTest`). Rules that must hold:
  - `hud_effective` and `skgfx_believed_size` depend only on Resolution and Sharp HUD. The effects never force a HUD
    layer; without one they run at the HUD start and are drawn into the scene, under the HUD.
  - Never feed the graded picture back. The game does not redraw every pixel each frame (loading screens, areas it
    leaves alone), so the scene's colour is the next frame's starting point; writing the grade back compounded it into
    black and saturated blobs. `fx_in_scene` puts the graded texture in the scene framebuffer's place for the
    HUD (`fx_swapped`) and `fx_unswap` puts the untouched raw scene back after presenting.
  - On ES 3 the depth-stencil texture uses the sized `GL_DEPTH24_STENCIL8` (`g.fx_es3`); the unsized format is only
    valid on the ES 2 extension path. The emulator accepts the wrong one; a strict driver gives FBO status `0x8cd6` and
    "shader effects off".
  - **Verified** (emulator, Arcade solo through the Clockworks and Wasteworks depth 1): chain runs, nothing black.
    Not measured on a phone. Test with `fx=true` in `files/gfx_settings.properties` (`run-as`, absolute path).
  - `scripts/build-cacio-android.sh` reuses stale ignored `external/caciocavallo17/*/target`
    classes; if `CTCToolkit` shows "Unresolved compilation problems" (every launch dies with `-javaagent failed`),
    delete those `target` folders and rebuild with `CACIO_JAVA_HOME` set to a JDK 25.

---

## Strafe

`StrafeInput` owns the game's Strafe and sends key C only: the control schemes leave the pad's R3 without Strafe, and
`PlaceHook` (shared bootstrap) binds C when a scheme has no key for it. The Strafe button is retired (its default is commented out in
`TouchControlModels.kt` and `addMissing` drops it from saved layouts); its latch logic stays. Held, the game keeps the player facing where they are, so it is held only for
the Strafe button's latch and for the left stick moving the player alone: with "Auto rotate player" off, or after a screen
tap has had 120 ms to turn the player. Never while the right stick or a fresh tap aims, or they could not turn the player.
The rule is `strafeHeld` (unit-tested in `StrafeRuleTest`); the right stick's own aim hold keeps Strafe off for 200 ms after
release. Facing from the right stick wins over the left stick's inside the game, so releasing Strafe costs nothing.

## Staged jars

`SkInstaller.stagedFromThisApk` decides whether `sk-bootstrap.jar`, `getdown-pro.jar` and the cacio and frenchpress jars
need copying: a stamp in `filesDir` holds the APK's `lastUpdateTime` (it moves with every install, a dev reinstall of the same
version included), and a jar that no longer opens counts as stale too. So an app update never keeps an older jar, and a launch
that changed nothing copies nothing. Natives that the bootstrap jar must
implement are registered apart from the main list (`sklauncher.c`, `nativeCombatState`): `RegisterNatives` stops at the first
method a jar lacks, so a jar without it must cost only that signal.

## Combat buttons

**Combat buttons follow the game** (`PlaceHook`, `PlaceInstrumenter`, `SkClassLoader` in `external/bootstrap`, shared by
  both apps). The game's classes are obfuscated, but the place configs it streams keep their names. `SkClassLoader` rewrites
  `com.threerings.projectx.data.ProjectXSceneConfig` (the one base of every place config; Narya builds each through
  `Constructor.newInstance`) so every constructor calls `PlaceHook.placed(this)`; a `LevelSceneConfig` (also Training, Arena) or
  anything under `...projectx.dungeon.` is a level, any other config is not. `PlaceHook` runs in SK's own loader, which cannot see
  the bootstrap's, so it leaves `idle`/`combat`/`unavailable` in the system property `sk.place.state` and `SkBootstrap` polls it
  (250 ms) into `nativeCombatState` (0 out, 1 in, -1 unavailable). The app shows the combat buttons for everything but 0, so a
  failed hook (class renamed, rewrite error) means "always on with Show Controls", never "never". Rewriting needs JDK 25's
  `java.lang.classfile`. Verified on the emulator: character select and Haven hide them, an Arcade level shows them, Return to
  Haven hides them again. If a game update breaks it, `[SkBootstrap] place hook:` lines in the log say why.

The app side is `NativeBridge.onCombatState` and `TouchControlOverlay.onCombatState`; `TouchControlManager.combatButtonsShown` holds the rule.

---

## Performance work — extra rules

This repo has seen a wave of "micro-optimization" PRs (cache `findViewById`, swap
`indices.reversed()` for `downTo`, hoist `RectF` out of `onDraw`, etc.). Some are
genuinely useful; many are noise. Before opening one:

1. **Identify the hot path.** Is this code actually on a hot path (per-frame draw,
   per-touch dispatch, tight inner loop)? If not, the change is probably not worth
   the diff.
2. **Quantify, or at least justify.** "Avoids allocation in `onDraw`" is a real
   reason. "Looks faster" is not. Say which it is in the PR description.
3. **Bundle related nits into one PR**, scoped to one file or one subsystem. Four
   one-line PRs against the same file is exactly what to avoid.
4. **Don't trade readability for micro-wins** outside hot paths.

---

## Tests

- Unit tests live under `launcher/app/src/test/`. Add tests when adding non-trivial
  pure logic (parsing, fallback decisions, state machines). Don't add tests that
  exercise the Android framework or require an emulator — those don't run in CI.
  The **Test** workflow runs `:app:testDebugUnitTest` on every push and pull request; `:bootstrap:test`
  needs the built LWJGL jars, so run it locally.
- Don't delete or weaken existing tests to make a change pass. If a test is wrong,
  say so in the PR and fix it deliberately.

---

## Things to never do without asking

- Force-push, rewrite shared history, or amend already-pushed commits.
- Push to `main`. All work goes through PRs.
- Modify `.github/workflows/`, signing config, release plumbing, or anything under
  `launcher/app/src/main/assets/` (those are staged build outputs, not source).
- Update submodule pointers as a side effect of an unrelated change.
- Add new top-level files or directories.
- Introduce new third-party dependencies, license-incompatible code, or anything
  that would change the licensing story in [README §License](README.md#license).
- Commit secrets, keystores, or `keystore.properties`.
- Edit anything Getdown digests in the game folder (`getdown.txt`, the code jars) outside the mod
  apply path and `ServerConnection` (which rewrites only `deployment.properties` in `config.jar`, and
  refuses to launch a private server while `updatePending`, since the updater would revert it). Getdown fails its own check, refetches, clears every validation marker and reverts
  what mods changed; 2.4.2 did this with an https rewrite of `getdown.txt` and broke every mod.

---

## When you're unsure

Ask. A short clarifying question in the PR (or before opening one) is always cheaper
than a wrong-direction change that has to be reverted.
