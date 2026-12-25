# CLAUDE.md — BigMoeOnEdge² (BigMoeOnEdge-Snap)

Working memory of the project for a new Claude session (chat or Claude Code). Keep it under ~60 lines; details go to `docs/`.

## Working with Tom

* Talk **German**, peer level, direct. Brainstorm first; he says when to build ("mach"/"bau"/"release" = do it).
  Verify before stating facts. Save tokens: targeted reads, tests only after bigger changes, one bundled push,
  don't wait for CI (give the link). Releases only on request.
* Code, comments, commits, CHANGELOG, docs: **English**.
* Device: Honor MagicPad 3 Pro (Snapdragon 8 Elite Gen 5, 16 GB, Hexagon NPU), mouse + keyboard.
* History: CHANGELOG.md "Snap fork" (newest first); `docs/archive/` is outdated. Product rules: `docs/DECISIONS.md`.

## What the project is

Android app (Kotlin/Compose) + native engine (C++) for running big MoE GGUF models on a tablet by streaming experts
from flash. Fork of BigMoeOnEdge+ (hamodexd217/BigMoeOnEdge-plus 0.6.0), engine from Helldez/BigMoeOnEdge.

* Repo: `int3ks/BigMoeOnEdge-Snap`, app id `com.bigmoe.onedge.snap`, Kotlin package `com.bigmoe.onedge`.
* Engine core: `app/src/main/cpp/core` = upstream BigMoeOnEdge **0.28 baseline + local patches + ported pieces**
  (engine version `0.28.2` in `app/src/main/cpp/CMakeLists.txt`). It is NOT upstream 0.38/0.39 — upstream rebuilt a
  lot after 0.29 (planner, `--auto`, server library); we port single features. See `docs/UPSTREAM_WATCH.md`.
* llama.cpp: vendored Helldez/llama.cpp `bmoe/rc-0.58.0-bump` (2cde998, upstream 2026-12-19), local changes `patches/0011`.
  **v8.17 = last release on the old engine, the tested fallback** (`docs/release-notes/`).
* JNI: `app/src/main/cpp/native-bridge.cpp` ↔ `core/EngineNativeBridge.kt` ↔ `core/EngineBackend.kt` ↔
  `core/EngineController.kt` (load/generate/state; `EngineState`, `LoadConfig`, `ModelInfo` in `core/EngineTypes.kt`).

## Build, CI, release

* No Android SDK in the cloud sandbox: Kotlin compiles only in CI. C++ engine host tests run locally:
  `scripts/host-engine-tests.sh` (cmake, ninja, g++, python3 `gguf`+`numpy`; tiny random models; `--npu` adds the NPU
  path over a stubbed Hexagon). Run it after engine changes; after a llama.cpp move read `docs/llama-cpp-move.md`.
* CI `.github/workflows/android-npu.yml` on every push to main: `native-hexagon` (Snapdragon toolchain docker, engine
  cached by git tree hash of `app/src/main/cpp` + ccache) then `apk`. A newer push cancels the running one.
* **Version** (since 7.00): builds carry the NEXT release's version = newest tag `vMAJOR.MM` + 0.01 (7.99 → 8.00), `scripts/next-version.sh`; major in `version-major.txt` (raise it for a big step, Claude may propose one). versionCode = major*1000+minor.
* **Release**: `release.yml` via REST (GraphQL/`gh workflow run` is blocked in the sandbox):
  `gh api -X POST repos/int3ks/BigMoeOnEdge-Snap/actions/workflows/release.yml/dispatches -f ref=main -f 'inputs[run_id]=<green npu run id>'`
  Notes: `docs/release-notes/v<MAJOR.MM>.md` on main, if there (also updates the notes of an older release).
  → tag `v7.NN`, asset `BigMoeOnEdge-Snap-NPU-7.NN-<sha>.apk`. Sandbox cannot edit/delete releases or branches.
* CI builds only for pushes to main (not work branches). Lint is off in the APK build (`checkReleaseBuilds = false`).
  Kotlin unit tests (`unit-tests.yml`) never run on push: dispatch them only after a substantial change
  (engine bridge, AutoCores/EngineController logic, parsers, DB): `gh api -X POST .../actions/workflows/unit-tests.yml/dispatches -f ref=main`.
* If the apk job fails with an SDK `InstallFailedException`, it is a runner flake: `gh api -X POST .../runs/<id>/rerun-failed-jobs`.
* Upstream repos: anonymous shallow clone into the scratchpad (not the home dir — the stop hook complains).

## Docs (read on demand)

* `docs/FEATURES.md` (feature map with file names — read before touching a feature), `docs/OPEN_IDEAS.md` (open ideas).

## UI texts

* Notable features and fixes also go, in a line, into `app/src/main/assets/about/HIGHLIGHTS.md` (Settings → About → Version history).
* Every new control (button, switch, choice) gets a tooltip: wrap it in `ui/common/Tip("…") { }` (hover or long press).
* Every user-visible text goes through `t("English text")` (`core/I18n.kt`, JSON language files); settings helpers
  translate their literals themselves. After adding texts run `python3 scripts/extract-strings.py` (writes
  `assets/language/english.json`, the template source). No `$` templates in such texts: use `{0}`.
* The Help tool searches `assets/help/help.json`: after changing docs/, the CHANGELOG or UI texts run
  `python3 scripts/build-help-index.py` (after extract-strings) and commit the result.

## Upstream policy (since v0.6.59)

* No more UI/app features from BigMoeOnEdge+. Merge only engine (Helldez) or llama.cpp changes that make it faster
  or fix a real bug — report findings, Tom decides.
