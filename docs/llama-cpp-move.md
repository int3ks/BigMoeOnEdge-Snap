# Moving the vendored llama.cpp

What the move of December 2026 (0411 → rc-0.58.0-bump) taught. Read before the next one.

1. Take the commit upstream BigMoeOnEdge pins (`git ls-tree HEAD third_party/` in Helldez/BigMoeOnEdge), not the newest
   llama.cpp: the fork carries the expert-ready hook and the Hexagon fixes a streamed prefill needs. Their `docs/seam.md`
   (sections 3 and 3b, and the list of moves) names what breaks.
2. Replace `third_party/llama.cpp` without `.devops .github benches ci docs examples gguf-py media models pocs requirements
   scripts skills tests ui .gitattributes`, then apply `patches/0011-…` and see which hunks upstream has made unnecessary.
3. Read upstream's commits to `core/` since the last move **even when everything compiles**. Three changes would have
   built fine and failed on the device: template markers matched by token id (reasoning and tool calls in the answer),
   the compute re-reservation no longer triggered by `llama_set_causal_attn`, the Hexagon host buffer on by default.
4. Tests: `scripts/host-engine-tests.sh --npu`. For the architectures without a generator here (Qwen4, Qwen3.6, …) build
   `tests/test-llama-archs.cpp` of the full llama.cpp tree against the new libraries, write models with `-a <arch> -o <dir>`
   and pass them through `core/tests/add_vocab.py` (and `add_mtp.py`) as `EXTRA_MODELS`. Compare the answer parsing of old and
   new engine on the Qwen and Gemma templates (`models/templates`).
5. The Android build can be tried without CI: the toolchain image of `.github/workflows/android-npu.yml` unpacks from
   ghcr.io (2.5 GB); set `ANDROID_NDK_ROOT`, `HEXAGON_SDK_ROOT` and `HEXAGON_TOOLS_ROOT` to it and run
   `scripts/build-hexagon-onedge-engine.sh` on a copy of the repository.
6. Raise the number in `k_kv_aux_magic` (`session.cpp`): saved KV states of another llama.cpp must not be loaded.
7. New NPU generations: `build_htp_skel(vNN)` in `ggml-hexagon/CMakeLists.txt` is the list; the names are repeated in the
   build and verify scripts, the workflow, `app/build.gradle.kts` and `HexagonRuntimeSetup.kt`.
8. The formats the NPU takes (`htp_is_tiled_weight_type` in `ggml-hexagon/htp-repack.h`) are repeated in the app's format
   guide (`HF_LEGEND` in `ui/models/HuggingFaceCard.kt`). A new engine also raises the version in
   `app/src/main/cpp/CMakeLists.txt`: the performance log ranks every engine version on its own.
