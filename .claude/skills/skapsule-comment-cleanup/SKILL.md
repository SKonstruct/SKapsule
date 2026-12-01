---
name: skapsule-comment-cleanup
description: >-
  Audit comments in SKapsule (Android launcher: Kotlin, Java, C/JNI, Gradle, XML, scripts): remove narration, keep the non-obvious why plus toolchain, legal and cross-file comments, one line each. Use after writing or heavily editing code, before a commit or PR, or when asked to clean up or justify comments. Scope defaults to changed code.
---

# Comment cleanup (SKapsule)

A comment must say something the code cannot, in as few words as possible.
Default verdict: REMOVE. Torn between KEEP and TRIM: trim. Between TRIM and
REMOVE: remove. A wrongly deleted comment costs one revert; a wrongly kept one
costs every reader. This enforces the project's comment rule; it is not a competing
standard.

## What survives

A non-obvious why the code cannot express:

- Hidden constraint, invariant, or ordering requirement (init order, thread,
  lifetime, "must run before X").
- Workaround, with the platform/bug it works around (iOS 26 TXM, JIT, Android
  API level, driver quirk, upstream bug link).
- Tried-and-rejected alternative, so it is not "fixed" back.
- Cross-file or cross-language pairing invisible locally (JNI/ObjC name pairs,
  Rust-QML bindings, shader/host contracts, hooks into game code).
- Performance rationale for code that would look arbitrary.
- Intentional surprising behavior.
- What a literal cannot say: units and layout of a magic number or tuple
  (`(size px, scale, x, y)`), a format's field meanings, an external value's
  source ("matches KnightLauncher FILTER_LIST").
- Public contract of a shared-library API (bootstrap, frenchpress, skgfx): one
  summary line plus any non-obvious param meaning.

## Rewrite, do not delete, hard-won rationale

A comment in changelog voice ("now handles X", "was Y, fixed by Z", "added for
the perf pass", past-tense verbs) is wrong in form, not necessarily in
content. If it carries a real constraint, restate it as a present-tense
invariant; delete only when nothing but history is left.

- `// Changed to Math.min so we never exceed capacity` -> `// Capped at capacity.`
- `// We now use ROUND_HALF_UP; banker's rounding mismatched the ledger` ->
  `// ROUND_HALF_UP: must match the ledger (banker's rounding is off by a cent).`
- `// Added fallback because the env var was unset in staging` -> `// Unset in staging.`
- `// This was the 2.4.2 bug` -> delete (pure history; the log has it).

Never leave a comment that contradicts the code beside it: verify each kept
comment against the code it sits on, then fix or delete the stale one.

## Always keep (never audit, never edit)

- License and copyright headers; anything a notice file depends on.
- Kotlin/Java: `@Suppress` reasons, `// noinspection`, `// region`/`// endregion`, JNI signature and pairing comments (the Kotlin `external` and the C function, `sklauncher.c`, bootstrap natives).
- XML: `tools:ignore`, manifest `<!-- permission why -->` comments, string-resource comments translators see, `translatable="false"` reasons.
- C (`cpp/`): `NOLINT`, comments that pair a symbol with its Kotlin or bootstrap counterpart (names, signatures, `SOCK_NAME`).
- Shell/Gradle/YAML: shebangs, `# shellcheck disable=`, pinned-action version comments, `// noinspection`.
- Comments inside strings, heredocs, regexes and URLs; `#` that is code (preprocessor, shell `$#`).

## Length and economy

- One line is the rule, within the file's formatter column limit (rustfmt 100,
  ktlint/.editorconfig value, clang-format `ColumnLimit`, else 100). Cut words,
  never widen the line.
- A second line only when the why cannot fit one line after cutting every
  derivable word. Three or more lines: exceptional (protocol/spec constraint,
  algorithm invariant, security property); every extra line must pass the
  non-derivability test and be called out in the report.
- Telegram style: fragments, no "Note that / This is because / We do this to".
- One fact per comment. No negative parallelism ("X, not Y": state X).
- Never end with what the next line of code does.
- No task or history references ("added for perf pass", "fixes #123", "new
  in 2.5", "was X before", agent markers like `TODO(agent):`). The commit log
  and CHANGELOG hold history. A bug link that explains a workaround is fine.
- `TODO`/`FIXME`: keep only with a concrete, still-true condition; delete
  vague ones.

## Placement and tense

- Present tense, about the code as it is. No "added", "removed", "changed",
  "now", "no longer", "used to", "previously", version numbers or dates.
- Comment above the code it describes. A trailing end-of-line comment is only
  for tool pragmas (`# noqa`, `# type: ignore`, `eslint-disable-line`,
  `NOLINT`) and short units or enum notes (`timeout_ms: 5000, // ms`). Move any
  other trailing comment above its line, or delete it. Never strip a pragma:
  it changes tool output (removing `# noqa` turns a clean run red).
- Before/after, to calibrate:
  - `counter += 1  // increment` -> `counter += 1`
  - a five-line docstring restating `calculate_total(cart)` -> removed
  - `// Includes bulk discount for quantities > 10` above a plain sum -> kept
    (not derivable)

## Never narrate

A comment that describes what the next lines do is removed. If the code is
unclear without it, the code is the problem: rename a local or private
function, extract a named value or helper. Constraints on that:

- Rename/extract only private/local symbols inside one file. Never rename
  public API, JNI/ObjC-bridged names, `@objc` selectors, QML-exposed
  properties, `#[no_mangle]`/`extern` symbols, serialized field names, or
  anything referenced across repos or from native code.
- If a safe rename is not obvious, remove the comment anyway and list the spot
  under Observations.

Audit every sentence on its own: a valid why does not protect the narration
around it. Multi-sentence comments are TRIM until each sentence earns itself.

## Also enforce

- No commented-out code (delete; git remembers).
- No ceremonial headers, banners, `// ----` rulers, section dividers that only
  restate the next function, or empty `/** */` blocks.
- Doc comments restating name/params/types: remove, except on public API of
  the shared libraries above, where keep one summary line.
- Comments say what is true now, not what changed.

## Comments only

Edit comments, plus the minimal private rename/extract that retires a
narration comment. Dead code, unused imports, suspected bugs: list under
Observations, do not touch. Prefer the Edit tool per comment. Never bulk
regex/sed deletion: `//` and `#` appear in strings, URLs, heredocs, and code.

## Mechanics

- Edit with exact-match replacement per comment (the Edit tool, or a script
  of explicit old/new pairs or start-line/end-line blocks that asserts each
  match is unique). Never regex-delete: `//` is in strings and URLs, `#` in
  shell, preprocessor and CSS colours, `/*` can span code.
- Delete a multi-line `//` block by naming its first AND last line. Removing
  only the first line leaves an orphaned continuation that reads as a new
  comment. After deleting a block's body, remove the empty `/**`/`*/` and
  stray ` *` lines too.
- Section banners (`// --- Foo ---`, `// 1. Setup`) restate structure: remove.
- Guard after every batch: `git diff -U0` and flag any added or removed line
  that is not a comment (only trailing-comment removal on a code line may
  show). A non-comment hit means a bad match: revert that hunk.
- Batch by file, one tally per repo. A whole repo is too big for one sitting:
  finish and report per repo, and keep a list of what is left.

## Scope

Honor the caller's scope (path, glob, symbol, `staged`, branch, range). No scope: only comments added or changed in the uncommitted tree and commits not on main. Whole repo only when asked.

Never touch: `external/gl4es`, `external/openal-soft`, `external/lwjgl3`, `external/caciocavallo17` (vendored forks); `build/`, `out/`, `.cache/`, `launcher/**/build/`; `launcher/app/src/main/assets/` (staged outputs); `.claude/skills/`; files with uncommitted changes the user did not ask to include (skip and say so).

`external/bootstrap`, `external/frenchpress` and `external/skgfx` are shared with SKapsule-iOS: edit one checkout, commit and push in that repo's `main`, then point both apps at the same commit. Never edit the two copies independently.

## Workflow

1. Resolve scope; list skipped categories once with a reason.
2. Pass A: any non-derivable why? No: REMOVE. Pass B: per-sentence audit, then
   compress survivors.
3. Verdict per comment: REMOVE (expected majority), TRIM (give exact
   replacement), KEEP (name the category).
4. Final squeeze on survivors; any two-liner gets one more attempt at one line.
5. Calibrate: KEEP outnumbering REMOVE, or mostly two-liners, means pass B was
   too generous; redo it.
6. Apply edits unless analysis-only was requested. Do not ask the user to
   adjudicate narration; ask only when the why itself is unknown (never invent
   a rationale; remove instead).
7. Verify once at the end, not per file: `cd launcher && ./gradlew :app:testDebugUnitTest` with JDK 25; for edited `sklauncher.c` build the natives; if `res/` XML changed launch on the emulator (`pixel_9_pro`) before saying done. Comment edits must not change compiled output.
8. Do not commit or push. Nothing auto-commits; submodule edits are committed
   on the fork's main branch by the user or on request.

## Report

One tally line, then per-repo counts, then only the non-obvious items.

```
Audited N comments in <scope>: R removed, T trimmed, K kept.
Longest surviving comment: L lines.
Renamed/extracted: <exact list or none>
Rewritten (history -> invariant): <count, examples>
Skipped: <categories, dirty files>
Left for next pass: <files>
Observations (not touched): <dead code, suspected bugs>
Verification: <commands, results>
```
