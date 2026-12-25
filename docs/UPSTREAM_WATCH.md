# Upstream watch

What BigMoeOnEdge² has reviewed (and, where noted, taken over) from the projects it builds on. The weekly upstream
check reads this file, looks at what changed upstream since these commits, reports what is worth taking over, and then
moves the "last reviewed" commits forward. Nothing is taken over without the owner's OK.

| Upstream | Where | Last reviewed | Taken over |
| --- | --- | --- | --- |
| BigMoeOnEdge (engine + app) | https://github.com/Helldez/BigMoeOnEdge, default branch | `15ec028` (2026-12-24, 0.59.0 + docs) | 0.46.1–0.59 (8.18): #711 a new chat forgets the cells, #658 compute re-reservation, #839 mapped expert pages handed back, #683/#738 graph layers over shared blocks (Inkling 2, Hy4 Flash) and the router's selection bias, #774 answers parsed with token ids, fe91b4d + the 0.59 `device_arena`; before that: #668 failed serial expert read ends the run; #603 checkpoints at user-message starts and before the prompt's end (preamble kept); #505 decayed-frequency eviction, cold prompt admission, NPU arena filled from the cache; #528/#530/#554 discardable cache (MADV_FREE, drop-following budget, brake keeps the ceiling); #580 window-only SWA cache (`swa_full` off; Snap's own SWA-cut check plays the part of `memory_covers`); chat_parse / thinking_control / llama_backend / to_common_batch API adaptations; MTP head from a file of its own for any architecture; #446 prediction-worker teardown fix; context checkpoints (0.36); expert layout read from the file (#266, 0.34; registry kept for known architectures); cache brake (0.34); #348 read past end of file; #495 Stop before the first token (as a bridge-owned stop flag); #486 Stop inside the image encoder |
| Helldez llama.cpp (expert-ready hook fork) | https://github.com/Helldez/llama.cpp, branches `bmoe/*` | `bmoe/rc-0.58.0-bump` @ `2cde998` | vendored in `app/src/main/cpp/third_party/llama.cpp` (local changes: `patches/0011-llama-cpp-local-on-rc-0.58.patch`; how to move: `docs/llama-cpp-move.md`) |
| BigMoeOnEdge+ (the app this fork is built from) | https://github.com/hamodexd217/BigMoeOnEdge-plus, default branch | `5d5aa97` (0.6.5) | everything up to 0.6.0; from 0.6.5 everything except the per-model auto-tune saves (AutoSaveStore / ModelProfileIdentity), response_format / JSON schema on the API, the telemetry JNI and the minimal live row |

**Policy since 2026-11-09:** BigMoeOnEdge+ is no longer a source for UI/app features. Watch only the engine (Helldez) and llama.cpp, for speed-ups and real bug fixes.

## Notes for the check

* Worth reporting: new model architectures or MoE recipes, engine/streaming/MTP/NPU fixes, crash fixes, speed
  improvements, llama.cpp `bmoe/*` branches newer than the vendored one (and what they add), app features of
  BigMoeOnEdge+ that this fork does not have yet.
* Not worth reporting: desktop/CUDA/Vulkan/Metal-only work, CI of the upstream repos, docs-only changes, benchmarks.

## Engine baseline

The engine in `app/src/main/cpp/core` is upstream 0.28.0 plus this fork's patches and the ports listed above
(engine version `0.28.2` in `app/src/main/cpp/CMakeLists.txt`). Upstream rebuilt large parts after 0.29 (planner and
`--auto`, measured planning, device expert cache, server as a library), so newer upstream work is ported piece by
piece, not merged. Not taken over (not useful on the tablet or not applicable without the planner): the planner,
GPU/CUDA/ROCm/Metal device caches, the desktop app, the server agent and web UI, thinking off by default, the
knob trial (#492, #539, #547), `devices=all` op placement (#491; Snap lists only the prefill device), the prefill loan of the cache (Snap's slots do not borrow from it). Open: `image-max-tokens` and
the checkpoint after an image (#486; Snap scales pictures in the app and clears the KV around image turns).
Not taken from 0.46–0.59: see the end of `docs/OPEN_IDEAS.md`.
