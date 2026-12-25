// The prefill device path against the Hexagon backend's host side, with llama.cpp's stubbed NPU
// (GGML_HEXAGON_STUB: no SDK, no DSP; it checks every op batch it is handed - buffers, ranges, kernel parameters -
// and writes zeros). What it proves: the arena's weight buffers, the per-expert writes, the graph's fusion and
// lowering and the kernel solver go through without an assert or a refused batch, for every model given, streamed,
// as the file is and re-quantised to the formats a phone runs. What it cannot prove: the numbers. The replies are
// meaningless here, so only the runs are checked. Built and run by scripts/host-engine-tests.sh --npu.
#include "bmoe/metrics.h"
#include "bmoe/runtime.h"
#include "bmoe/session.h"

#include "ggml-backend.h"
#include "llama.h"

#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>

using namespace bmoe;

static int failures = 0;
static void check(bool ok, const std::string & what) {
    std::printf("[%s] %s\n", ok ? "PASS" : "FAIL", what.c_str());
    std::fflush(stdout);
    if (!ok) ++failures;
}

static void run_model(const std::string & path, const std::string & tag, int kv_type) {
    SessionConfig c;
    c.model_path = path;
    c.chatml = false;
    c.n_ctx = 512;
    c.n_batch = 64;
    c.n_threads = 2;
    c.n_threads_batch = 2;
    c.kv_cache_type = kv_type;
    c.moe.enabled = true;
    c.moe.cache_mb = 1;
    c.moe.force_cache = true;
    c.prefill.device = "HTP0";
    c.prefill.min_tokens = 16;
    std::string err;
    auto s = Session::open(c, err);
    check(s != nullptr, tag + ": the load runs through the NPU backend" + (s ? "" : " (" + err + ")"));
    if (!s) return;
    for (int i = 0; i < 2; ++i) {
        GenerateRequest r;
        r.prompt = "one two three four five six seven eight one two three four five six seven eight one two three four "
                   "five six seven eight one two three four five six seven eight nine ten one two three";
        r.n_predict = 4;
        r.clear_kv = true;
        const RunResult g = s->generate(r);
        check(g.ok && g.summary.prefill_device_nodes > 0,
              tag + ": prompt " + std::to_string(i + 1) + " on the device (" +
                  std::to_string(g.summary.prefill_device_tokens) + " tokens, " +
                  std::to_string(g.summary.prefill_device_nodes) + " nodes)" + (g.ok ? "" : ": " + g.error));
    }
}

int main(int argc, char ** argv) {
    setenv("GGML_HEXAGON_HOSTBUF", "0", 0); // as the app sets it
    llama_backend_init();
    check(ggml_backend_dev_by_name("HTP0") != nullptr, "the stubbed NPU is registered (GGML_HEXAGON_STUB=ON)");
    const std::string dir = argc > 1 ? argv[1] : ".";
    struct Q { llama_ftype t; const char * name; };
    const Q quants[] = {{LLAMA_FTYPE_MOSTLY_Q4_0, "Q4_0"}, {LLAMA_FTYPE_MOSTLY_Q4_K_M, "Q4_K_M"}, {LLAMA_FTYPE_MOSTLY_Q8_0, "Q8_0"}};
    for (int i = 2; i < argc; ++i) {
        const std::string src = argv[i];
        const std::string base = src.substr(src.find_last_of('/') + 1);
        run_model(src, base + " (as it is)", 0);
        for (const Q & q : quants) {
            const std::string out = dir + "/npu-" + q.name + "-" + base;
            llama_model_quantize_params qp = llama_model_quantize_default_params();
            qp.ftype = q.t;
            qp.nthread = 2;
            // Qwen4's n-gram norms: two-dimensional on a model this small, where the quantiser takes them for matrices.
            const llama_model_tensor_override keep[] = {{"ple_norm_.*", GGML_TYPE_F32}, {nullptr, GGML_TYPE_COUNT}};
            qp.tt_overrides = keep;
            if (llama_model_quantize(src.c_str(), out.c_str(), &qp) != 0) {
                check(false, base + ": could not be quantised to " + q.name);
                continue;
            }
            run_model(out, base + " " + q.name + ", KV Q8_0", 1);
            std::remove(out.c_str());
        }
    }
    std::printf("%d failure(s)\n", failures);
    return failures ? 1 : 0;
}
