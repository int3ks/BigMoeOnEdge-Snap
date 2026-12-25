// Host gates over tiny random models (make_tiny_moe.py), one per expert layout: the answer must not depend on where
// the experts come from or where the prompt was computed.
//
//   A. streamed (small cache, no cache, overlap on/off, predictive prefetch) == resident, token for token;
//   B. prompt on a prefill device, decode on the CPU == all CPU, resident and streamed, twice in one session (the
//      weights go home for the decode and out again), with n-gram speculation beside it;
//   C. perplexity (every position's logits, bit for bit) with and without the device;
//   E. a model with an MTP head (add_mtp.py, "mtp" in the file name): drafting with it == not drafting;
//   D. a new chat after a longer one == the same chat in a fresh session (clear_memory keeps the bytes, #711).
//
// The device is an in-process rpc-server over this same CPU (upstream's gate G16): the kernels are the same, so
// placement is the only thing that differs and the output must be identical. A real NPU computes in fp16: that is a
// question for the device. Built only by scripts/host-engine-tests.sh, never into the app.
#include "bmoe/metrics.h"
#include "bmoe/runtime.h"
#include "bmoe/session.h"

#include "ggml-backend.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <memory>
#include <string>
#include <thread>

using namespace bmoe;

static int failures = 0;
static void check(bool ok, const std::string & what) {
    std::printf("[%s] %s\n", ok ? "PASS" : "FAIL", what.c_str());
    std::fflush(stdout);
    if (!ok) ++failures;
}

static bool port_accepts(int port) {
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return false;
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_port = htons((unsigned short) port);
    inet_pton(AF_INET, "127.0.0.1", &a.sin_addr);
    const bool ok = connect(s, (sockaddr *) &a, sizeof(a)) == 0;
    close(s);
    return ok;
}

static int free_port() {
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return 0;
    sockaddr_in a{};
    a.sin_family = AF_INET;
    inet_pton(AF_INET, "127.0.0.1", &a.sin_addr);
    socklen_t len = sizeof(a);
    int port = 0;
    if (bind(s, (sockaddr *) &a, sizeof(a)) == 0 && getsockname(s, (sockaddr *) &a, &len) == 0) port = ntohs(a.sin_port);
    close(s);
    return port;
}

static std::string loopback_device() {
    ggml_backend_reg_t rpc = ggml_backend_reg_by_name("RPC");
    ggml_backend_dev_t cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    if (!rpc || !cpu) return "";
    using start_fn = void (*)(const char *, const char *, size_t, size_t, ggml_backend_dev_t *);
    using add_fn = ggml_backend_reg_t (*)(const char *);
    auto start = (start_fn) ggml_backend_reg_get_proc_address(rpc, "ggml_backend_rpc_start_server");
    auto add = (add_fn) ggml_backend_reg_get_proc_address(rpc, "ggml_backend_rpc_add_server");
    if (!start || !add) return "";
    static const int port = free_port();
    if (!port) return "";
    static const std::string endpoint = "127.0.0.1:" + std::to_string(port);
    std::thread([start, cpu] {
        ggml_backend_dev_t devs[1] = {cpu};
        start(endpoint.c_str(), nullptr, 2, 1, devs);
    }).detach();
    bool up = false;
    for (int i = 0; i < 200 && !up; ++i) {
        up = port_accepts(port);
        std::this_thread::sleep_for(std::chrono::milliseconds(25));
    }
    if (!up) return "";
    ggml_backend_reg_t srv = add(endpoint.c_str());
    if (!srv || ggml_backend_reg_dev_count(srv) == 0) return "";
    ggml_backend_register(srv);
    return ggml_backend_dev_name(ggml_backend_reg_dev_get(srv, 0));
}

static const char * k_prompt = "one two three four five six seven eight one two three four five six seven eight one two "
                               "three four five six seven eight one two three four";
static const char * k_short = "seven eight nine";

static SessionConfig base(const char * path) {
    SessionConfig c;
    c.model_path = path;
    c.chatml = false;
    c.n_ctx = 256;
    c.n_batch = 32;
    c.n_threads = 2;
    c.n_threads_batch = 2;
    return c;
}

static SessionConfig streamed(SessionConfig c, int cache_mb) {
    c.moe.enabled = true;
    c.moe.cache_mb = cache_mb;
    c.moe.force_cache = true;
    return c;
}

static std::unique_ptr<Session> open(const SessionConfig & c, const std::string & tag) {
    std::string err;
    auto s = Session::open(c, err);
    if (!s) check(false, tag + ": open failed: " + err);
    return s;
}

static RunResult ask(Session & s, const char * prompt, int n = 24) {
    GenerateRequest r;
    r.prompt = prompt;
    r.n_predict = n;
    r.clear_kv = true;
    return s.generate(r);
}

static std::string hex(const std::string & s) {
    std::string o;
    char b[3];
    for (size_t i = 0; i < s.size() && i < 24; ++i) {
        std::snprintf(b, sizeof b, "%02x", (unsigned char) s[i]);
        o += b;
    }
    return o;
}

static void same(const std::string & what, const RunResult & want, const RunResult & got) {
    if (!got.ok) return check(false, what + ": " + got.error);
    const bool ok = got.generated_text == want.generated_text;
    check(ok, what + (ok ? "" : " (want " + hex(want.generated_text) + ", got " + hex(got.generated_text) + ")"));
}

static std::string ppl(Session & s) {
    PplRequest p;
    p.text = "one two three four five six seven eight nine ten eleven twelve one two three four five six seven eight nine";
    p.skip = 2;
    const PplResult r = s.perplexity(p);
    if (!r.ok) return "error: " + r.error;
    char b[64];
    std::snprintf(b, sizeof b, "%.17g/%d", r.nll, r.n_top1);
    return b;
}

static void model(const char * path, const std::string & dev) {
    std::string tag = path;
    tag = tag.substr(tag.find_last_of('/') + 1);
    auto res = open(base(path), tag + " resident");
    if (!res) return;
    const RunResult want = ask(*res, k_prompt);
    const RunResult want_short = ask(*res, k_short);
    if (!want.ok || !want_short.ok) return check(false, tag + " resident: " + want.error + want_short.error);
    const std::string ppl_cpu = ppl(*res);
    check(!want.generated_text.empty(), tag + ": the resident reference generates");

    // A. where the experts come from
    for (const int cache : {1, 0}) {
        for (const bool overlap : {false, true}) {
            SessionConfig c = streamed(base(path), cache);
            c.moe.overlap = overlap;
            const std::string t = tag + " streamed, cache " + std::to_string(cache) + (overlap ? ", overlap" : "");
            auto s = open(c, t);
            if (!s) continue;
            const RunResult r = ask(*s, k_prompt);
            same(t + " == resident", want, r);
            if (r.ok) check(r.summary.moe_read_mib + r.summary.prefill_read_mib > 0.0, t + ": the experts were read from the file");
            // D. a new chat after a longer one
            same(t + ": new chat after a longer one == resident", want_short, ask(*s, k_short));
        }
    }
    {
        SessionConfig c = streamed(base(path), 1);
        c.moe.predict_prefetch = true;
        if (auto s = open(c, tag + " predictive prefetch"))
            same(tag + " streamed with predictive prefetch == resident", want, ask(*s, k_prompt));
    }

    // E. drafting with the model's own head
    if (tag.find("mtp") != std::string::npos) {
        for (const int cache : {-1, 1}) {
            for (const bool device : {false, true}) {
                if (device && dev.empty()) continue;
                SessionConfig c = cache < 0 ? base(path) : streamed(base(path), cache);
                c.spec.source = DraftSource::mtp;
                c.spec.draft_max = 2;
                c.spec.draft_p_min = 0.0f; // take every draft, or a random head would never be verified
                if (device) {
                    c.prefill.device = dev;
                    c.prefill.min_tokens = 8;
                }
                const std::string t = tag + (cache < 0 ? " resident" : " streamed") + ", MTP" + (device ? ", device prefill" : "");
                auto s = open(c, t);
                if (!s) continue;
                const RunResult r = ask(*s, k_prompt);
                same(t + " == no drafting", want, r);
                if (r.ok) check(r.summary.mtp_drafted > 0, t + ": the head drafted (" + std::to_string(r.summary.mtp_drafted) + ")");
                same(t + ", new chat after a longer one", want_short, ask(*s, k_short));
            }
        }
    }

    // B. where the prompt is computed
    if (dev.empty()) return;
    for (const int cache : {-1, 1}) {
        for (const bool ngram : {false, true}) {
            SessionConfig c = cache < 0 ? base(path) : streamed(base(path), cache);
            c.prefill.device = dev;
            c.prefill.min_tokens = 8;
            c.prefill.test_load_delay_us = 200; // the barriers, not luck, keep compute behind the loads
            if (ngram) {
                c.spec.source = DraftSource::ngram;
                c.spec.draft_max = 3;
            }
            const std::string t = tag + (cache < 0 ? " resident" : " streamed") + ", device prefill" + (ngram ? " + ngram" : "");
            auto s = open(c, t);
            if (!s) continue;
            const RunResult r1 = ask(*s, k_prompt);
            same(t + " == all CPU", want, r1);
            if (r1.ok)
                check(r1.summary.prefill_device_tokens > 0 && r1.summary.prefill_device_nodes > 0,
                      t + ": the device computed (" + std::to_string(r1.summary.prefill_device_tokens) + " tokens, " +
                          std::to_string(r1.summary.prefill_device_nodes) + " nodes)");
            same(t + ", second prompt == all CPU", want, ask(*s, k_prompt));
            // C. every position's logits
            if (!ngram) {
                const std::string p = ppl(*s);
                check(p == ppl_cpu, t + ": perplexity bit for bit" + (p == ppl_cpu ? "" : " (" + ppl_cpu + " vs " + p + ")"));
            }
        }
    }
}

int main(int argc, char ** argv) {
    const std::string dev = loopback_device();
    check(!dev.empty(), "the loopback device is there (GGML_RPC=ON)");
    for (int i = 1; i < argc; ++i) model(argv[i], dev);
    std::printf("%d failure(s)\n", failures);
    std::fflush(stdout);
    _exit(failures ? 1 : 0); // the in-process rpc-server serves until the process ends
}
