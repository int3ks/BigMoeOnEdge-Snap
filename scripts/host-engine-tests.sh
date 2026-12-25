#!/usr/bin/env bash
# Build and run the engine core's host tests (app/src/main/cpp/core/tests) on Linux or macOS.
# Needs cmake, ninja, a C++17 compiler and python3 with the `gguf` and `numpy` packages
# (pip install gguf numpy). The tests run on tiny random models this script makes.
#
#   scripts/host-engine-tests.sh          engine tests, and the gates: every expert layout streamed == resident, prompt
#                                         on a (loopback) prefill device == on the CPU, MTP == no drafting, bit for bit
#   scripts/host-engine-tests.sh --npu    also the NPU path over llama.cpp's stubbed Hexagon backend (no SDK, no phone):
#                                         proves that loads and prompts get through it, not that its numbers are right
#
# Extra models (e.g. from llama.cpp's test-llama-archs, see core/tests/add_vocab.py): EXTRA_MODELS="a.gguf b.gguf".
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TESTS="$ROOT/app/src/main/cpp/core/tests"
BUILD="${BUILD_DIR:-$ROOT/build/host-engine-tests}"
NPU=OFF
[[ "${1:-}" == "--npu" ]] && NPU=ON
mkdir -p "$BUILD"
cmake -S "$TESTS" -B "$BUILD" -G Ninja -DCMAKE_BUILD_TYPE=Release -DBMOE_TEST_NPU_STUB=$NPU \
    -DCMAKE_CXX_FLAGS="-Wno-deprecated-declarations" > "$BUILD/cmake.log"
targets=(file_reader_test expert_layout_test cache_brake_test session_ckpt_test compute_reservation_test arch_gates_test)
[[ $NPU == ON ]] && targets+=(htp_stub_test)
ninja -C "$BUILD" "${targets[@]}"
python3 "$TESTS/make_jamba.py" "$BUILD/tiny-jamba.gguf" > /dev/null
python3 "$TESTS/make_jamba.py" "$BUILD/tiny-llama.gguf" --llama > /dev/null
models=(tiny-jamba.gguf)
for a in qwen3moe gemma4 nemotron_h_moe inkling2_loop hy_v4_flash; do
    python3 "$TESTS/make_tiny_moe.py" --arch $a --out "$BUILD/tiny-$a.gguf" > /dev/null
    models+=("tiny-$a.gguf")
done
cd "$BUILD"
fail=0
run() { # <log name> <command...>
    local log="$1"; shift
    if "$@" > "$log.log" 2>&1; then echo "ok   $log ($(grep -c '^\[PASS\]' "$log.log" || true) checks)"; else
        echo "FAIL $log (see $BUILD/$log.log)"; grep '^\[FAIL\]' "$log.log" | head -5 || true; fail=1; fi
}
for t in file_reader_test expert_layout_test cache_brake_test; do run $t ./$t; done
run compute_reservation_test ./compute_reservation_test tiny-llama.gguf
run session_ckpt_test ./session_ckpt_test tiny-jamba.gguf tiny-llama.gguf tiny-gemma4.gguf
# shellcheck disable=SC2206 # a list of paths without spaces
models+=(${EXTRA_MODELS:-})
for m in "${models[@]}"; do run "arch_gates-$(basename "$m" .gguf)" ./arch_gates_test "$m"; done
if [[ $NPU == ON ]]; then
    for m in "${models[@]}"; do
        [[ $m == tiny-jamba.gguf ]] && continue # its 16-wide attention heads allow no quantised KV cache
        run "htp_stub-$(basename "$m" .gguf)" ./htp_stub_test . "$m"
    done
fi
exit $fail
