#include "bmoe/session.h"
#include "bmoe/recipe.h"
#include "bmoe/expert_layout.h"
#include "bmoe/route_trace.h"
#include "bmoe/decode_trace.h"
#include "bmoe/version.h"
#include "bmoe/ngram_draft.h"
#include "chat_parse.h"
#include "decide/decider.h"
#include "decide/llama_backend.h"
#include "logits.h"
#include "prefill_support.h"
#include "thinking_control.h"
#include "tool_grammar.h"
#include "context_checkpoints.h"
#include "cache_brake.h"
#include "bmoe/load_progress.h"
#include "prefill_path.h"
#include "../moe/router_hook.h"
#include "../moe/decide_probe.h"
#include "../moe/expert_stream_source.h"
#include "../moe/gguf_offsets.h"
#include "../io/platform_io.h"
#include "../io/mapping_release.h"

#include "llama.h"
#include "ggml.h"
#include "ggml-cpu.h" // ggml_threadpool_new/free: persistent compute threads
#if defined(__linux__)
#include <sched.h>
#include <unistd.h>
#endif

// llama.cpp's `common` layer (NOT the stable public API): chat-template rendering and
// reasoning parsing. See the note in the root CMakeLists / docs/seam.md.
#include "chat.h"
#include "common.h"
#include "speculative.h"
#ifdef BMOE_HAVE_MTMD
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

#include <algorithm>
#include <sys/resource.h>
#include <atomic>
#include <functional>
#include <mutex>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <memory>
#include <string>
#include <unordered_set>
#include <utility>
#include <vector>

namespace bmoe {

#ifdef BMOE_HAVE_MTMD
namespace {
// Keeps the last ERROR line mtmd logs while it tokenizes an image turn. mtmd only reports "2" for many different
// failures (no vision encoder, bad bitmap size, preprocessor produced nothing, ...) and writes the reason to its
// log, which nobody reads on Android. Surfacing that line turns an unusable message into a diagnosable one.
struct MtmdErrorCapture {
    std::string last_error;
};

// MemAvailable from /proc/meminfo in MiB, or -1 when it cannot be read. Used only to make an out-of-memory
// failure while preparing an image recognisable ("std::bad_alloc" alone does not say whether the request was
// absurdly large or the device was simply out of memory).
long mem_available_mib() {
    std::FILE * f = std::fopen("/proc/meminfo", "r");
    if (f == nullptr) return -1;
    char line[160];
    long kib = -1;
    while (std::fgets(line, sizeof line, f) != nullptr) {
        if (std::sscanf(line, "MemAvailable: %ld kB", &kib) == 1) break;
        kib = -1;
    }
    std::fclose(f);
    return kib < 0 ? -1 : kib / 1024;
}

// Process-level limits that make a small malloc fail while plenty of RAM is "available": the number of memory
// mappings (each large allocation needs a new one, and the kernel caps them per process), the address space and the
// resident size. Appended to image-preparation failures so a std::bad_alloc can be told apart from real RAM pressure.
std::string process_memory_summary() {
    std::string out;
    long maps = 0;
    if (std::FILE * f = std::fopen("/proc/self/maps", "r")) {
        char line[512];
        while (std::fgets(line, sizeof line, f) != nullptr) ++maps;
        std::fclose(f);
    }
    long max_maps = -1;
    if (std::FILE * f = std::fopen("/proc/sys/vm/max_map_count", "r")) {
        if (std::fscanf(f, "%ld", &max_maps) != 1) max_maps = -1;
        std::fclose(f);
    }
    out += "maps " + std::to_string(maps) + "/" + (max_maps > 0 ? std::to_string(max_maps) : std::string("?"));
    if (std::FILE * f = std::fopen("/proc/self/status", "r")) {
        char line[256];
        long kib = 0;
        while (std::fgets(line, sizeof line, f) != nullptr) {
            if (std::sscanf(line, "VmSize: %ld kB", &kib) == 1) out += "; VmSize " + std::to_string(kib / 1024) + " MiB";
            else if (std::sscanf(line, "VmRSS: %ld kB", &kib) == 1) out += "; VmRSS " + std::to_string(kib / 1024) + " MiB";
        }
        std::fclose(f);
    }
    struct rlimit rl;
    if (getrlimit(RLIMIT_AS, &rl) == 0 && rl.rlim_cur != RLIM_INFINITY)
        out += "; AS limit " + std::to_string((unsigned long long) (rl.rlim_cur / (1024 * 1024))) + " MiB";
    return out;
}

void mtmd_capture_log(enum ggml_log_level level, const char * text, void * user_data) {
    if (text == nullptr) return;
    std::fputs(text, stderr);
    if (level != GGML_LOG_LEVEL_ERROR) return;
    auto * cap = static_cast<MtmdErrorCapture *>(user_data);
    std::string line(text);
    while (!line.empty() && (line.back() == '\n' || line.back() == '\r' || line.back() == ' ')) line.pop_back();
    if (!line.empty()) cap->last_error = std::move(line);
}
}  // namespace
#endif

namespace {

using detail::batch_fill;
using detail::PrefillTally;

// The speculative driver reads llama.cpp's own mirror of a batch's entries (common_batch), not the
// llama_batch the engine decodes. It only reads entries (token, position, sequence, output), so a
// mirror without a context is enough: nothing here asks it to render a batch for a decode.
common_batch to_common_batch(const llama_batch & b) {
    common_batch out;
    out.tokens.reserve((size_t) b.n_tokens);
    for (int i = 0; i < b.n_tokens; ++i) {
        const int idx = out.add(b.token[i], b.pos[i], b.seq_id[i][0], b.logits[i] != 0);
        for (int s = 1; s < b.n_seq_id[i]; ++s)
            out.add_seq(idx, b.seq_id[i][s]);
    }
    return out;
}

using clock_t_ = std::chrono::steady_clock;
double secs(clock_t_::time_point a, clock_t_::time_point b) {
    return std::chrono::duration<double>(b - a).count();
}

// Graph width for the MTP draft context, and it wants to be SMALL.
//
// llama.cpp reserves a context's compute buffers for its widest ubatch, and the dominant term is the
// output buffer, which scales with ubatch x vocabulary — at 256 on a 152k-vocab model that alone is
// ~156 MB, inside a reservation measured at 493 MiB on device. The draft context never needs it:
// at decode time it evaluates ONE token per draft step, the catch-up hands it at most 1 + draft_max
// positions, and that catch-up asks for no logits at all. Only prefill ever feeds it a wide batch,
// and that is one layer, so splitting it into more ubatches costs very little.
//
// The width was 256 until the device A/B showed what it cost. Half a gigabyte of reservation is what
// tipped the phone past its memory budget: major faults per token went from ~69 without speculation
// to 632 at draft 3, as the kernel swapped and dropped file pages to find the room. On this engine
// memory is never free — it is the expert cache's, and the cache is what decides whether the wider
// verify read set is a hit or a flash read.
//
// Raised to 1 + draft_max when a very wide draft asks for more, and clamped down to the target's own
// ubatch so it is never the wider of the two.
constexpr int mtp_draft_ubatch = 32;

// Stop-string scan over the answer text (stateless chat requests). `visible` is how much of `text` may
// be shown: everything before the earliest full match; and, unless `final_pass`, minus the longest tail
// that is still a proper prefix of some stop string (it may yet become a match). `hit` is the index of the
// stop string that matched, or -1. Monotone: text once visible stays visible as `text` grows, because a
// prefix of a stop-prefix is itself a stop-prefix.
struct StopScan {
    size_t visible = 0;
    int hit = -1;
};
StopScan scan_stops(const std::string & text, const std::vector<std::string> & stops, bool final_pass) {
    StopScan r;
    r.visible = text.size();
    size_t best = std::string::npos;
    for (size_t i = 0; i < stops.size(); ++i) {
        if (stops[i].empty()) continue;
        const size_t p = text.find(stops[i]);
        if (p != std::string::npos && p < best) {
            best = p;
            r.hit = (int) i;
        }
    }
    if (best != std::string::npos) {
        r.visible = best;
        return r;
    }
    if (!final_pass) {
        size_t hold = 0;
        for (const std::string & st : stops) {
            if (st.size() < 2) continue;
            const size_t kmax = std::min(st.size() - 1, text.size());
            for (size_t k = kmax; k > hold; --k) {
                if (text.compare(text.size() - k, k, st, 0, k) == 0) {
                    hold = k;
                    break;
                }
            }
        }
        r.visible = text.size() - hold;
    }
    return r;
}

// True when any of the penalty stages would change a logit.
bool penalties_active(const SamplingConfig & s) {
    return s.repeat_last_n != 0 &&
           (s.repeat_penalty != 1.0f || s.freq_penalty != 0.0f || s.presence_penalty != 0.0f);
}

// The sampler chain for one set of sampling settings, public llama_sampler_* API only (from BigMoeOnEdge+ 0.6.5):
//   [penalties] -> top_k -> top_p -> [min_p] -> temp -> dist          (temp > 0)
//   penalties -> greedy                                               (temp <= 0 with penalties)
// nullptr when nothing is asked for, which leaves the decode loop on plain argmax (the deterministic default).
// `allow_penalties` is false while guess ahead is on: the penalty stages carry token history, and a draft group
// would have to replay it exactly; kept off there as upstream does.
llama_sampler * build_sampler_chain(const SamplingConfig & s, int n_vocab, int n_ctx, bool allow_penalties) {
    const bool penalties = allow_penalties && penalties_active(s);
    if (s.temp <= 0.0f && !penalties) return nullptr;
    llama_sampler * chain = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (penalties) {
        const int32_t last_n = s.repeat_last_n < 0 ? std::max(1, n_ctx) : s.repeat_last_n;
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(n_vocab, last_n, s.repeat_penalty,
                                                                    s.freq_penalty, s.presence_penalty));
    }
    if (s.temp > 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(s.top_k));
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(s.top_p, /*min_keep*/ 1));
        if (s.min_p > 0.0f) llama_sampler_chain_add(chain, llama_sampler_init_min_p(s.min_p, /*min_keep*/ 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(s.temp));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(s.seed));
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    }
    return chain;
}

llama_token argmax(const float * logits, int n_vocab) {
    llama_token best = 0;
    float best_v = logits[0];
    for (int v = 1; v < n_vocab; ++v)
        if (logits[v] > best_v) {
            best_v = logits[v];
            best = v;
        }
    return best;
}

// The generation phase's running measurement state, and the one place a generated token's cost is
// written down. The cursors hold the source's absolute totals as of the previous token — its stats
// are cumulative across a warm session, so every per-token flash figure is a delta against these —
// and the totals are what the summary averages over n_gen. Grouped into one object so the per-token
// metrics block can be a method instead of ten more locals threaded through generate().
struct GenTally {
    // Fixed for the run; kept here so record() needs only the token's own measurements.
    bool overlap = false;

    long long prev_bytes = 0;
    double prev_io_s = 0.0;
    double prev_mgmt_s = 0.0;
    double prev_stall_s = 0.0;

    uint64_t read_bytes = 0;
    double io_seconds = 0.0;
    double mgmt_seconds = 0.0;
    double stall_seconds = 0.0;
    double drain_seconds = 0.0;
    double adopt_seconds = 0.0;
    double prev_drain_s = 0.0;
    double prev_adopt_s = 0.0;
    uint64_t majflt = 0;
    double cpu_seconds = 0.0;

    // Fill in everything a generated token is measured by — its wall/fault/CPU decomposition, the
    // memory picture, and (when streaming) the flash figures taken as deltas against the cursors
    // above — then advance those cursors and the run totals. The token's TEXT stays with the
    // caller: what a token says depends on chat state, what it cost does not.
    //
    // `wall` is the decode's wall time in seconds and `faults`/`cpu_s` the deltas measured around
    // that same decode; `st` is the expert source's stats, or null when streaming is off.
    void
    record(TokenMetrics & m, double wall, uint64_t faults, double cpu_s, int turn,
           const IExpertSource::Stats * st, bool collect_memory_metrics) {
        m.wall_ms = wall * 1000.0;
        // Fault/CPU decomposition is independent of streaming — dense-weight faults show up in the
        // mmap baseline too — so record it for every token before the moe/no-moe split below.
        m.majflt = faults;
        m.cpu_ms = cpu_s * 1000.0;
        m.majflt_mib = (double) m.majflt * (double) pio::fault_bytes() / (1024.0 * 1024.0);
        m.turn = turn;
        majflt += m.majflt;
        cpu_seconds += cpu_s;

        // These /proc snapshots populate CSV-only diagnostic columns. They are outside the
        // token's decode bracket, but still delay the next decode, so skip them entirely when
        // no metrics sink is attached. The inference path and RunSummary counters are unchanged.
        if (collect_memory_metrics) {
            pio::ProcessMemory pm;
            if (pio::process_memory(&pm)) {
                m.rss_mib = pm.rss_bytes / (1024.0 * 1024.0);
                m.rss_anon_mib = pm.rss_anon_bytes / (1024.0 * 1024.0);
                m.rss_file_mib = pm.rss_file_bytes / (1024.0 * 1024.0);
                m.swap_mib = pm.swap_bytes / (1024.0 * 1024.0);
            }
            pio::DeviceMemory dm;
            if (pio::device_memory(&dm)) {
                m.mem_available_mib = dm.available_bytes / (1024.0 * 1024.0);
                m.mem_free_mib = dm.free_bytes / (1024.0 * 1024.0);
                m.swap_free_mib = dm.swap_free_bytes / (1024.0 * 1024.0);
            }
        }
        if (!st) {
            m.compute_ms = m.wall_ms;
            m.cache_hit_pct = -1.0;
            return;
        }

        m.dense_resident_frac = st->dense_resident_frac;
        m.cache_budget_mib = st->cache_budget_bytes / (1024.0 * 1024.0);
        m.read_bytes = (uint64_t) ((long long) st->read_bytes - prev_bytes);
        m.io_ms = (st->read_seconds - prev_io_s) * 1000.0;
        m.mgmt_ms = (st->mgmt_seconds - prev_mgmt_s) * 1000.0;
        if (overlap) {
            // stall is already wall-additive (the union of stalled intervals), so no thread-count
            // normalization: dividing summed thread time by n_threads was a mean that understated
            // the stall whenever a minority of threads did the waiting, and the difference quietly
            // became "compute".
            m.stall_ms = (st->stall_seconds - prev_stall_s) * 1000.0;
            m.compute_ms = m.wall_ms - m.stall_ms - m.mgmt_ms;
        } else {
            m.compute_ms = m.wall_ms - m.io_ms - m.mgmt_ms;
        }
        if (m.compute_ms < 0) m.compute_ms = 0;
        m.cache_hit_pct = st->cache_lookups > 0 ? 100.0 * st->cache_hits / st->cache_lookups : -1.0;
        m.drain_ms = (st->drain_wait_seconds - prev_drain_s) * 1000.0;
        m.adopt_ms = (st->adopt_wait_seconds - prev_adopt_s) * 1000.0;

        prev_bytes = (long long) st->read_bytes;
        prev_io_s = st->read_seconds;
        prev_mgmt_s = st->mgmt_seconds;
        prev_stall_s = st->stall_seconds;
        prev_drain_s = st->drain_wait_seconds;
        prev_adopt_s = st->adopt_wait_seconds;
        read_bytes += m.read_bytes;
        io_seconds += m.io_ms / 1000.0;
        mgmt_seconds += m.mgmt_ms / 1000.0;
        stall_seconds += m.stall_ms / 1000.0;
        drain_seconds += m.drain_ms / 1000.0;
        adopt_seconds += m.adopt_ms / 1000.0;
    }
};

// The names of the expert weight tensors the streamer rebinds. "Dense" is defined by subtraction —
// everything the model has that is NOT one of these — so both consumers below start by asking this
// same question, and used to answer it with their own copy of the same triple loop.
std::unordered_set<std::string> expert_tensor_names(const std::vector<LayerExperts> & layers) {
    std::unordered_set<std::string> names;
    for (const LayerExperts & L : layers) {
        if (!L.bound) continue;
        for (int p = 0; p < MoeRecipe::max_exps; ++p)
            if (L.proj[p].tensor) names.insert(L.proj[p].tensor->name);
    }
    return names;
}

// Each layer's bytes that the streamer does NOT manage: everything under blk.<il>. except the
// expert weight tensors it rebinds — attention, norms, the router, and any per-expert scale left
// mmap-resident. This is what the layer costs to page in, and it is a static property of the
// file: nothing about decoding changes it, which is why the route trace states it once in the
// static block instead of pretending to measure it per step.
std::vector<uint64_t>
dense_bytes_per_layer(const GgufOffsets & offs, const std::vector<LayerExperts> & layers, int n_layer) {
    const std::unordered_set<std::string> streamed = expert_tensor_names(layers);
    std::vector<uint64_t> out((size_t) std::max(0, n_layer), 0);
    for (const auto & kv : offs.size_by_name) {
        int il = -1;
        if (std::sscanf(kv.first.c_str(), "blk.%d.", &il) != 1) continue;
        if (il < 0 || il >= n_layer || streamed.count(kv.first)) continue;
        out[(size_t) il] += kv.second;
    }
    return out;
}

// Width of one prefill piece under a prefill device: one ubatch, so a decode call is one graph.
int prefill_piece(const SessionConfig & cfg) {
    return cfg.n_ubatch > 0 ? std::min(cfg.n_ubatch, cfg.n_batch) : cfg.n_batch;
}

} // namespace

// All native state lives here, behind the pimpl. Built once by Session::open(); every
// generate() reuses the loaded model, the live context and the warm expert cache.
struct Session::Impl {
    // Growing cache (MoeStreamConfig::cache_keep_mib): the budget the app asked for while a generation ran, taken
    // by the eval thread between two tokens (-1 = none); and what the cache holds, for the app's controller.
    std::atomic<int> pending_budget_mib{-1};
    std::atomic<int> snap_budget_mib{0};
    std::atomic<int> snap_resident_mib{0};
    void publish_cache();
    void take_budget_request();
    SessionConfig cfg;
    std::string arch;
    // A recipe read off the file's tensor shapes (bmoe/expert_layout.h) when the architecture is not
    // in arch_registry.cpp, or when the registry's row does not name the tensors the file holds. The
    // recipe's suffix pointers point into `discovered_suffix`, which lives as long as the hook.
    std::string discovered_suffix[MoeRecipe::max_exps];
    MoeRecipe discovered_recipe{};
    double load_seconds = 0.0;

    // Ownership order matters at teardown: the source's I/O pool holds fds into the mmap'd
    // file and its buffers back the rebound expert tensors, so it must be shut down before
    // the context and model are freed. The destructor does that explicitly.
    std::unique_ptr<llama_model, void (*)(llama_model *)> model{nullptr, llama_model_free};
    // A detached draft model must outlive its context; declare it before ctx_dft for teardown order.
    std::unique_ptr<llama_model, void (*)(llama_model *)> model_dft{nullptr, llama_model_free};
    std::unique_ptr<llama_context, void (*)(llama_context *)> ctx{nullptr, llama_free};
#ifdef BMOE_HAVE_MTMD
    mtmd::context_ptr mtmd;
    // The projector is loaded only for a turn that carries images and freed when that turn ends (about 0.9 GB for a
    // 35B model's F16 mmproj, which a 12 GB phone cannot spare beside the expert cache). Path and parameters are kept
    // from the session open.
    std::string mmproj_path;
    mtmd_context_params mmproj_params{};
#endif
    bool kv_has_media = false;
    // True until Session::open() has finished: only then may a cancelled load stop a decode (the
    // abort callback), so a late cancel request can never stop a generation.
    std::atomic<bool> opening{true};
    std::unique_ptr<RouterHook> hook; // heap: its address is baked into cparams.cb_eval_user_data
    ExpertStreamSource source;

    // Prefill on an accelerator (SessionConfig::prefill); null when off. Created before the model
    // load, whose device list it holds, and opened after it.
    std::unique_ptr<detail::PrefillPath> prefill;

    void place_prefill(bool on_device) {
        if (prefill) prefill->place(on_device);
    }
    int decode_placed(llama_context * c, const llama_batch & b) {
        return prefill ? prefill->decode(c, b) : llama_decode(c, b);
    }
    // Every exit from a prefill (errors and cancellation included) leaves the weights on the host:
    // the next graph may be a decode, and the CPU cannot read a device buffer.
    struct PlacementGuard {
        Impl & im;
        ~PlacementGuard() { im.place_prefill(false); }
    };
    // Every drop of a context's memory goes through here (a new chat whose prefix nothing stands in
    // for, a rollback with no boundary to rewind to, perplexity, a discarded capture or warm-up). It
    // forgets the cells and leaves the buffers as they are. A data clear memsets the whole KV, and the
    // positions a conversation never reached are zero pages from llama.cpp's own clear at allocation,
    // which a kernel with compressed swap parks there at almost no cost: the memset faults all of them
    // back in as real memory at once, on a phone right when a new chat arrives. The buffers do not need
    // it: a free cell is masked out of attention, and the graph zeroes the recurrent state of a cell
    // that has no source before reading it (rs_z). A partial seq_rm and a checkpoint restore leave the
    // same stale-but-free cells behind on every turn. A state a prefill device moved needs it no more:
    // the mask and rs_z are read from the cells, which stay llama.cpp's wherever the bytes live.
    // (Upstream #711.)
    void clear_memory(llama_context * c) { llama_memory_clear(llama_get_memory(c), /*data=*/false); }

    // The MTP draft source (SpecConfig::source == mtp). A SECOND context over the SAME model,
    // created with ctx_type = MTP so llama.cpp builds the nextn graph instead of the trunk one. It
    // carries the same eval callback as the target — the hook is per-context, not per-model — so the
    // MTP block's expert layer is captured and streamed by the one source both contexts share.
    //
    // The n-gram source has no equivalent state: it drafts from the token history alone, which is
    // why it costs no context, no memory and no expert read. Everything below this pair is shared by
    // both sources, because the verify half of the loop does not care who drafted.
    std::unique_ptr<llama_context, void (*)(llama_context *)> ctx_dft{nullptr, llama_free};
    common_speculative_ptr mtp;

    // Persistent ggml compute threads for decode and batched graphs (one pool when both match), shared by the
    // target and the draft context, which never compute at the same time. Without them ggml creates and joins its
    // worker threads for every graph, several times per token: the scheduler never sees a lasting load on them and
    // the CPU governor keeps the clocks low (seen: 1.2 of 3.5 GHz while decoding, t/s varying up to 3x).
    ggml_threadpool_t tp = nullptr;
    ggml_threadpool_t tp_batch = nullptr;
    int tp_threads = 0, tp_threads_batch = 0;
    unsigned long long tp_mask = 0, tp_mask_batch = 0;
    std::atomic<unsigned long long> want_mask{0}, want_mask_batch{0};
    void sync_threadpools();
    void free_threadpools();
    // Cores the app asked for at any time (Session::request_cores), taken by the eval thread between two tokens or
    // at the start of a generation; the callback tells the app's graph hook the new cores.
    std::mutex core_req_mu;
    bool core_req = false;
    int core_req_n = 0, core_req_nb = 0;
    unsigned long long core_req_mask = 0, core_req_mask_b = 0;
    std::function<void(unsigned long long, unsigned long long)> on_cores;
    bool take_core_request();
    // Live decode speed for the app's Auto cores: tokens emitted and decode wall time over all generations, and
    // the core requests taken. live_mark is the eval thread's own: the end of the last counted token group.
    std::atomic<long long> live_tokens{0}, live_decode_ns{0};
    std::atomic<int> cores_taken{0};
    std::chrono::steady_clock::time_point live_mark{};
    // Serves both roles on the speculative path, never both at once: a prefill chunk (up to
    // n_batch tokens, logits on the last) and a verify pass (1 + draft_max tokens, logits on all).
    llama_batch mtp_batch{};
    bool mtp_batch_owned = false; // whether mtp_batch holds a llama_batch_init allocation to free
    std::vector<llama_token> draft_buf;
    long long mtp_drafted = 0;
    long long mtp_accepted = 0;
    long long mtp_decodes = 0;
    // Steps that drafted anything at all. Against mtp_decodes this is the n-gram source's match
    // rate — the fraction of the run where it had evidence and widened the verify batch. For the
    // head it is all of them, since it drafts unconditionally unless p_min stops it.
    long long drafted_steps = 0;
    // Time spent drafting and catching the draft context up, i.e. everything speculation adds
    // OUTSIDE the target decode. It used to land in loop_overhead_ms together with sampling and
    // rendering, where it could only be inferred by differencing against an unspeculated run.
    double mtp_draft_seconds = 0.0;
    // Flash bytes those passes streamed. The MTP block is a MoE layer of its own, so drafting has
    // an I/O cost as well as a compute one — and it is invisible to the route trace, whose framing
    // brackets the target decode only. Without this the growth in bytes/token under speculation
    // cannot be split between the widened verify union on the trunk and the head's own routing,
    // which are attacked in completely different ways.
    uint64_t mtp_draft_read_bytes = 0;

    const llama_vocab * vocab = nullptr;
    int n_vocab = 0;
    int n_expert_used = 0; // effective routing width, after any override (0 = not MoE)
    // The expert cache's brake (cache_brake.h): its reference is this session's own decode speed, so
    // it lives as long as the session; a reload starts from the configured budget again.
    CacheBrake brake;
    int n_layer = 0;
    // Trained MTP heads in this gguf (0 = no nextn block). The MTP block occupies layer indices
    // [n_layer, n_layer + n_layer_nextn), contiguous with the trunk and using the same tensor
    // naming, so widening the streamer's layer bound by it is all the streamer needs to reach it.
    int n_layer_nextn = 0;
    bool chat_on = false;
    common_chat_templates_ptr chat_tmpls;
    // How a think=false request can be honoured on this model; probed once at open(). Template
    // (the fail-open default) means the flag alone does the job and generate() adds nothing.
    ThinkControl think_ctl = ThinkControl::Template;
    std::vector<std::string> effort_levels;
    bool backend_inited = false;
    // What release_file_mappings left behind on purpose; released only after `model` is gone
    // (its teardown still unmaps/closes what it believes is its mapping; see mapping_release.h).
    pio::MappingPlaceholders mapping_placeholders;

    // Sampling chain, built once at open() only when sampling is requested (temp > 0); null on the
    // greedy default, where the decode loop stays on the argmax fast path. See open()/generate().
    llama_sampler * smpl = nullptr;

    // Multi-turn chat state (chat mode only). chat_history is the running conversation the
    // template is re-rendered over each turn; kv_tokens mirrors the tokens currently decoded
    // into the context's KV (seq 0), in order, so the next turn can reuse the common prefix
    // and prefill only the diverging suffix instead of re-running the whole conversation.
    std::vector<common_chat_msg> chat_history;
    std::vector<llama_token> kv_tokens;
    // What a refused cut of the KV rolls back to (context_checkpoints.h, ported from upstream 0.36).
    // They describe a prefix of kv_tokens, so they go wherever it goes.
    detail::ContextCheckpoints checkpoints;
    bool checkpoint_size_logged = false; // the size is the model's, so said once per session
    int checkpoint_turn = 0;             // which request took a checkpoint (ContextCheckpoints::create)
    detail::CheckpointContexts checkpoint_contexts() { return {ctx.get(), ctx_dft.get(), mtp.get()}; }
    void forget_kv_tokens() {
        kv_tokens.clear();
        checkpoints.clear();
    }
    // Keep the first n tokens of the KV and drop the rest. Where the memory refuses the cut, the
    // newest checkpoint at or before n stands in for it; returns how many tokens are still held,
    // 0 with the context cleared when no checkpoint helps. The draft context is the caller's.
    // A sliding-window memory (Gemma) "accepts" every cut, but the window before the cut may already be
    // evicted: after rolling back hundreds of tokens (Regenerate, an edited message) the SWA layers then
    // hold too little or nothing before the cut while the full layers hold it all, and the next decode
    // reads a broken context (wrong language, nonsense) or fails with inconsistent positions. Same test
    // as the llama.cpp server: the window must still reach back to n - n_swa and end at n - 1.
    bool kv_prefix_intact(size_t n) {
        const int32_t n_swa = llama_model_n_swa(llama_get_model(ctx.get()));
        if (n_swa <= 0 || n == 0) return true;
        llama_memory_t mem = llama_get_memory(ctx.get());
        const llama_pos pmin = llama_memory_seq_pos_min(mem, 0);
        const llama_pos pmax = llama_memory_seq_pos_max(mem, 0);
        const llama_pos thold = std::max<llama_pos>(0, (llama_pos) n - n_swa);
        const bool ok = pmax == (llama_pos) n - 1 && pmin >= 0 && pmin <= thold;
        if (!ok)
            std::fprintf(stderr, "bmoe: sliding window cannot keep %zu tokens (holds %d..%d, window %d): using a checkpoint\n",
                         n, (int) pmin, (int) pmax, (int) n_swa);
        return ok;
    }

    size_t keep_kv_prefix(size_t n) {
        size_t kept = n;
        if (!llama_memory_seq_rm(llama_get_memory(ctx.get()), 0, (llama_pos) n, -1) || !kv_prefix_intact(n)) {
            kept = (size_t) checkpoints.restore(checkpoint_contexts(), (int64_t) n);
            if (kept == 0) clear_memory(ctx.get());
        }
        kv_tokens.resize(std::min(kept, kv_tokens.size()));
        checkpoints.drop_after((int64_t) kept);
        return kept;
    }

    // decide()'s kept prefix state. Chosen at the first decide() (the policy needs the backend's
    // answer on prefill cost), null when the policy keeps none.
    std::unique_ptr<detail::IPrefixCache> decide_cache;
    bool decide_cache_chosen = false;
    // The experimental decide() probe, and how many decisions it has written.
    std::unique_ptr<DecideProbe> decide_probe;
    int decide_seq = 0;

    // Route trace (diagnostics): null unless requested AND streaming is on — there is no routing
    // to trace otherwise.
    IRouteTraceSink * route_trace = nullptr;

    // Which generate() this is, 0-based. It labels a trace's rows, and it labels every token's
    // metrics — a multi-turn CSV is unreadable without it, and the two-turn A/B (a fast turn, an
    // idle, then the turn that pays for it) is exactly what this engine is measured by.
    int turn = 0;

    // Decode traces (diagnostics): null unless requested. The compute trace needs no streaming —
    // it measures the graph, which a dense mmap run has too; the I/O trace needs the streamer,
    // since there are no engine-issued reads without it. See bmoe/decode_trace.h.
    IComputeTraceSink * compute_trace = nullptr;
    IIoTraceSink * io_trace = nullptr;
    std::vector<IoTraceRow> io_rows_scratch;

    // Stated once to a metrics sink, before the first token: the model and configuration every row
    // it writes was produced under. info_sent guards a session's many generate() calls from
    // interleaving preambles between turns.
    RunInfo info;
    bool info_sent = false;

    std::atomic<bool> cancel_requested{false};
    // The current generate()'s caller-owned stop flag (GenerateRequest::stop_flag); borrowed only while it runs.
    std::atomic<const std::atomic<bool> *> caller_stop{nullptr};
    bool cancelled() const {
        if (cancel_requested.load(std::memory_order_relaxed)) return true;
        const std::atomic<bool> * f = caller_stop.load(std::memory_order_relaxed);
        return f && f->load(std::memory_order_relaxed);
    }
    // The image encoder has no abort hook; its scheduler's eval callback is the one way in (upstream #486). Asking
    // for one node in every k makes the graph k-node pieces, each followed by one question that can end it.
    unsigned encoder_asked = 0;

    ~Impl() {
        // Deterministic teardown order: stop the I/O pool (it holds fds into the mmap and its
        // buffers back the rebound expert tensors), then the context (its eval callback points
        // at the hook), then the hook, then unmap the model, then release the backend. The hook's
        // prediction worker goes first of all: it reads gate weights the source frees (upstream #446).
        if (hook) hook->predict_worker_stop();
        source.shutdown();
        // Hands every weight back to its mapping, then frees the device copy: before the model goes.
        prefill.reset();
        if (smpl) llama_sampler_free(smpl); // independent of ctx/model; free before them
        // The speculative driver holds both contexts and detaches the backend samplers it
        // installed on the draft one, so it goes before either context is freed.
        mtp.reset();
        if (mtp_batch_owned) llama_batch_free(mtp_batch);
        ctx_dft.reset();
        model_dft.reset();
        ctx.reset();
        free_threadpools(); // after both contexts that used them
        hook.reset();
        model.reset();
        mapping_placeholders.release();
        if (backend_inited) llama_backend_free();
    }
};

Session::Session() : impl_(std::make_unique<Impl>()) {}
Session::~Session() = default;

double Session::load_seconds() const {
    return impl_->load_seconds;
}
const std::string & Session::arch() const {
    return impl_->arch;
}
int Session::n_ctx() const {
    return impl_->cfg.n_ctx;
}
bool Session::supports_vision() const {
#ifdef BMOE_HAVE_MTMD
    return impl_ && (impl_->mtmd != nullptr || !impl_->mmproj_path.empty());
#else
    return false;
#endif
}
int Session::n_expert_used() const {
    return impl_->n_expert_used;
}
ThinkControl Session::think_control() const {
    return impl_->think_ctl;
}
const std::vector<std::string> & Session::effort_levels() const {
    return impl_->effort_levels;
}
void Session::set_cache_budget_mb(int mib) {
    impl_->pending_budget_mib.store(-1, std::memory_order_relaxed);
    impl_->source.set_cache_budget((size_t) std::max(0, mib) * 1024ull * 1024ull);
    impl_->publish_cache();
}

void Session::request_cache_budget_mb(int mib) {
    if (mib > 0) impl_->pending_budget_mib.store(mib, std::memory_order_relaxed);
}

void Session::cache_mib(int & budget, int & resident) const {
    // Before the first token or resize nothing was published: the cache as init left it (nothing runs yet).
    if (impl_->snap_budget_mib.load(std::memory_order_relaxed) == 0) impl_->publish_cache();
    budget = impl_->snap_budget_mib.load(std::memory_order_relaxed);
    resident = impl_->snap_resident_mib.load(std::memory_order_relaxed);
}

void Session::Impl::publish_cache() {
    snap_budget_mib.store((int) (source.cache_budget() >> 20), std::memory_order_relaxed);
    snap_resident_mib.store((int) (source.cache_resident() >> 20), std::memory_order_relaxed);
}

// Between two tokens on the eval thread (nothing in flight, as for the cache brake): a budget the app asked for.
void Session::Impl::take_budget_request() {
    const int mib = pending_budget_mib.exchange(-1, std::memory_order_relaxed);
    if (mib > 0) source.set_cache_budget((size_t) mib * 1024ull * 1024ull);
    publish_cache();
}

void Session::set_threads(int n_threads, int n_threads_batch) {
    auto & im = *impl_;
    if (n_threads < 1 || n_threads_batch < 1) return;
    {
        std::lock_guard<std::mutex> lk(im.core_req_mu);
        im.core_req = false; // a direct setting replaces a request not taken yet
    }
    im.cfg.n_threads = n_threads;
    im.cfg.n_threads_batch = n_threads_batch;
    if (im.ctx) llama_set_n_threads(im.ctx.get(), n_threads, n_threads_batch);
    if (im.ctx_dft) llama_set_n_threads(im.ctx_dft.get(), n_threads, n_threads_batch);
}

void Session::set_cpu_masks(unsigned long long decode_mask, unsigned long long prefill_mask) {
    impl_->want_mask.store(decode_mask, std::memory_order_relaxed);
    impl_->want_mask_batch.store(prefill_mask, std::memory_order_relaxed);
}

void Session::request_cores(int n_threads, int n_threads_batch, unsigned long long decode_mask,
                            unsigned long long prefill_mask) {
    if (n_threads < 1 || n_threads_batch < 1) return;
    auto & im = *impl_;
    std::lock_guard<std::mutex> lk(im.core_req_mu);
    im.core_req = true;
    im.core_req_n = n_threads;
    im.core_req_nb = n_threads_batch;
    im.core_req_mask = decode_mask;
    im.core_req_mask_b = prefill_mask;
}

void Session::set_cores_callback(std::function<void(unsigned long long, unsigned long long)> cb) {
    std::lock_guard<std::mutex> lk(impl_->core_req_mu);
    impl_->on_cores = std::move(cb);
}

void Session::live_decode(long long & tokens, long long & decode_ns, int & cores_taken) const {
    tokens = impl_->live_tokens.load(std::memory_order_relaxed);
    decode_ns = impl_->live_decode_ns.load(std::memory_order_relaxed);
    cores_taken = impl_->cores_taken.load(std::memory_order_relaxed);
}

// On the eval thread with no graph in flight (between two tokens, or before a generation): a core request from the
// app. Sets the thread counts and the cores; the caller rebuilds the compute threads (sync_threadpools).
bool Session::Impl::take_core_request() {
    int n, nb;
    unsigned long long m, mb;
    std::function<void(unsigned long long, unsigned long long)> cb;
    {
        std::lock_guard<std::mutex> lk(core_req_mu);
        if (!core_req) return false;
        core_req = false;
        n = core_req_n; nb = core_req_nb; m = core_req_mask; mb = core_req_mask_b;
        cb = on_cores;
    }
    cfg.n_threads = n;
    cfg.n_threads_batch = nb;
    if (ctx) llama_set_n_threads(ctx.get(), n, nb);
    if (ctx_dft) llama_set_n_threads(ctx_dft.get(), n, nb);
    want_mask.store(m, std::memory_order_relaxed);
    want_mask_batch.store(mb, std::memory_order_relaxed);
    if (cb) cb(m, mb);
    cores_taken.fetch_add(1, std::memory_order_relaxed);
    return true;
}

// A pool of n threads on `mask` (limited to the cores this process may use); nothing allowed = inherit.
// With at least n cores every worker gets one core of its own (strict): ggml gives the n-1 workers the
// mask's lowest n-1 cores, and the graph-compute hook in native-bridge.cpp puts the calling thread on the n-th, the
// one they leave free (only for graphs of this pool: ggml's own per-graph workers inherit the caller's cores). Left
// to the scheduler, Android stacked two compute threads on one core while another
// chosen core idled (Galaxy S25 Ultra: two threads at 50 % each for seconds); every barrier then waits for
// the descheduled one while the rest spin, and decode fell from about 6 to about 1.2 t/s.
// The allowed cores come from the process's main thread, not the calling one: creating a strict pool pins the
// caller to that pool's one core, so the prefill pool built right after the decode pool saw that single core and
// put all its threads there (7.38 with different decode and prefill cores: five threads on cpu4).
static ggml_threadpool_t new_threadpool(int n, unsigned long long mask) {
    ggml_threadpool_params p = ggml_threadpool_params_default(n);
#if defined(__linux__)
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(getpid(), sizeof(set), &set) == 0) {
        unsigned long long allowed = 0;
        for (int i = 0; i < 64 && i < CPU_SETSIZE; i++)
            if (CPU_ISSET(i, &set)) allowed |= 1ULL << i;
        mask &= allowed;
    }
#endif
    for (int i = 0; i < 64 && i < GGML_MAX_N_THREADS; i++) p.cpumask[i] = ((mask >> i) & 1ULL) != 0;
    p.strict_cpu = mask != 0 && __builtin_popcountll(mask) >= n;
    return ggml_threadpool_new(&p);
}

void Session::Impl::free_threadpools() {
    if (ctx) llama_detach_threadpool(ctx.get());
    if (ctx_dft) llama_detach_threadpool(ctx_dft.get());
    if (tp_batch && tp_batch != tp) ggml_threadpool_free(tp_batch);
    if (tp) ggml_threadpool_free(tp);
    tp = tp_batch = nullptr;
    tp_threads = tp_threads_batch = 0;
}

// Before a generation (no graph in flight): (re)builds the pools when the thread counts or cores changed.
void Session::Impl::sync_threadpools() {
    if (!ctx) return;
    const int n = std::max(1, cfg.n_threads);
    const int nb = std::max(1, cfg.n_threads_batch);
    const unsigned long long m = want_mask.load(std::memory_order_relaxed);
    const unsigned long long mb = want_mask_batch.load(std::memory_order_relaxed);
    if (tp && n == tp_threads && nb == tp_threads_batch && m == tp_mask && mb == tp_mask_batch) return;
    free_threadpools();
    tp = new_threadpool(n, m);
    tp_batch = (nb == n && mb == m) ? tp : new_threadpool(nb, mb);
    tp_threads = n; tp_threads_batch = nb; tp_mask = m; tp_mask_batch = mb;
    llama_attach_threadpool(ctx.get(), tp, tp_batch);
    if (ctx_dft) llama_attach_threadpool(ctx_dft.get(), tp, tp_batch);
    std::fprintf(stderr, "bmoe: persistent compute threads: decode %d (cores 0x%llx), prefill %d (cores 0x%llx)%s\n",
                 n, m, nb, mb, tp_batch == tp ? ", one pool" : "");
}
// Teacher-forced perplexity. See PplRequest for why the batch is labelled decode.
PplResult Session::perplexity(const PplRequest & req) {
    auto & im = *impl_;
    PplResult r;
    const auto t0 = clock_t_::now();
    llama_context * ctx = im.ctx.get();

    std::vector<llama_token> tokens(req.text.size() + 8);
    int n = llama_tokenize(im.vocab, req.text.c_str(), (int) req.text.size(), tokens.data(), (int) tokens.size(),
                           /*add_special*/ true, /*parse_special*/ false);
    if (n < 0) {
        tokens.resize(-n);
        n = llama_tokenize(im.vocab, req.text.c_str(), (int) req.text.size(), tokens.data(), (int) tokens.size(), true,
                           false);
    }
    if (n < 2) {
        r.error = "text too short to score";
        return r;
    }
    tokens.resize(n);
    if (n > im.cfg.n_ctx) {
        r.error =
            "text of " + std::to_string(n) + " tokens exceeds the session n_ctx (" + std::to_string(im.cfg.n_ctx) + ")";
        return r;
    }
    r.n_tokens = n;

    im.clear_memory(ctx);
    im.forget_kv_tokens();

    // Warm-up graph, discarded. Both routing policies decide at the terminal node of each layer's
    // weight chain, and which node that is gets LEARNED from the first graph of a run — so on a
    // single-batch pass they would never fire at all, and every cell would score the baseline. One
    // throwaway decode teaches the hook the shape; the scoring pass then runs with the policy live.
    {
        llama_batch warm = llama_batch_init(1, 0, 1);
        batch_fill(warm, tokens.data(), 1, 0, false);
        im.hook->set_batch_phase(req.as_decode ? 1 : 0);
        const int rc = llama_decode(ctx, warm);
        llama_batch_free(warm);
        if (rc != 0) {
            r.error = "warm-up decode failed";
            return r;
        }
        im.clear_memory(ctx);
    }
    const long long routed0 = im.hook->experts_routed();
    const long long dropped0 = im.hook->experts_dropped();
    const long long reranked0 = im.hook->experts_reranked();
    const long long substituted0 = im.hook->experts_substituted();

    // Logits at EVERY position, so one pass scores every token — llama_batch_get_one would ask for
    // the last position only.
    llama_batch b = llama_batch_init(im.cfg.n_batch, /*embd*/ 0, /*n_seq_max*/ 1);
    struct BatchGuard {
        llama_batch & b;
        ~BatchGuard() { llama_batch_free(b); }
    } guard{b};

    double nll = 0.0;
    int scored = 0, top1 = 0;
    int last_row = 0; // logits row of the text's final position, for the choices
    // Score the logits at row `row` of the last decode against the token at `pos + 1`.
    auto score = [&](int row, int pos) -> bool {
        const float * lg = llama_get_logits_ith(ctx, row);
        if (!lg) {
            r.error = "no logits at position " + std::to_string(pos);
            return false;
        }
        // log softmax at the token that actually follows.
        const double logp = detail::log_norm(lg, im.n_vocab).logp(lg[tokens[pos + 1]]);
        nll -= logp;
        ++scored;
        if (argmax(lg, im.n_vocab) == tokens[pos + 1]) ++top1;
        return true;
    };

    if (req.step) {
        // The decode regime, token by token (see PplRequest::step). The unscored prefix goes in as
        // one prefill batch — labelled as such, so a decode-only policy stays out of it exactly as
        // it does in generation — and every scored position is its own one-token decode.
        const int prefix = std::max(1, std::min(req.skip, n - 1));
        batch_fill(b, tokens.data(), prefix, /*pos0*/ 0, /*all_logits*/ false);
        im.hook->set_batch_phase(0);
        if (llama_decode(ctx, b) != 0) {
            r.error = "prefill decode failed";
            return r;
        }
        // With choices the last token is fed too, so the final distribution exists.
        const int last = req.choices.empty() ? n - 1 : n;
        for (int pos = prefix; pos < last; ++pos) {
            batch_fill(b, tokens.data() + pos, 1, pos, /*all_logits*/ true);
            im.hook->set_batch_phase(1);
            if (llama_decode(ctx, b) != 0) {
                r.error = "decode failed at position " + std::to_string(pos);
                return r;
            }
            last_row = 0;
            if (pos < req.skip || pos + 1 >= n) continue;
            if (!score(0, pos)) return r;
        }
    } else {
        // Same placement rule as generate()'s prefill, so --ppl scores exactly the numerics a prompt
        // gets: wide pieces on the prefill device, a narrow tail on the CPU.
        // Every row here wants its logits, so a piece is also capped by the output rows the context
        // reserved (PrefillDeviceConfig::max_outputs).
        const int step =
            im.prefill ? std::min(prefill_piece(im.cfg), PrefillDeviceConfig::max_outputs) : im.cfg.n_batch;
        Impl::PlacementGuard placement_guard{im};
        for (int i = 0; i < n; i += step) {
            const int chunk = std::min(step, n - i);
            im.place_prefill(im.prefill && chunk >= im.cfg.prefill.min_tokens);
            batch_fill(b, tokens.data() + i, chunk, /*pos0*/ i, /*all_logits*/ true);
            im.hook->set_batch_phase(req.as_decode ? 1 : 0);
            if (im.decode_placed(ctx, b) != 0) {
                r.error = "decode failed at position " + std::to_string(i);
                return r;
            }
            // Position p predicts token p+1, so the last token of the whole text is never scored
            // and the last row of a chunk predicts the first token of the next one.
            for (int j = 0; j < chunk; ++j) {
                const int pos = i + j;
                if (pos + 1 >= n || pos < req.skip) continue;
                if (!score(j, pos)) return r;
            }
            last_row = chunk - 1;
        }
    }
    if (!req.choices.empty()) {
        const float * lg = llama_get_logits_ith(ctx, last_row);
        if (!lg) {
            r.error = "no logits after the text";
            return r;
        }
        const detail::LogNorm z = detail::log_norm(lg, im.n_vocab);
        for (const std::string & c : req.choices) {
            llama_token ct[8];
            const int nc = llama_tokenize(im.vocab, c.c_str(), (int) c.size(), ct, 8, false, false);
            if (nc < 1) {
                r.error = "choice '" + c + "' does not tokenize";
                return r;
            }
            r.choice_logp.push_back(z.logp(lg[ct[0]]));
        }
    }
    if (scored == 0 && req.choices.empty()) {
        r.error = "nothing scored — text shorter than skip + 1";
        return r;
    }
    r.nll = scored > 0 ? nll / scored : 0.0;
    r.ppl = std::exp(r.nll);
    r.n_scored = scored;
    r.n_top1 = top1;
    r.experts_routed = im.hook->experts_routed() - routed0;
    r.experts_dropped = im.hook->experts_dropped() - dropped0;
    r.experts_reranked = im.hook->experts_reranked() - reranked0;
    r.experts_substituted = im.hook->experts_substituted() - substituted0;
    r.seconds = secs(t0, clock_t_::now());
    r.ok = true;
    return r;
}

DecideResult Session::decide(const DecideRequest & req) {
    Impl & im = *impl_;
    if (!im.cfg.decide.enabled) {
        DecideResult off;
        off.error = "decide is off for this session (open it with decide enabled)";
        return off;
    }
    im.cancel_requested.store(false, std::memory_order_relaxed);

    // A decision is not a conversation turn: whatever generate() was continuing is gone once the
    // context is overwritten, so forget it rather than let a later turn diff against stale tokens.
    im.chat_history.clear();
    im.forget_kv_tokens();

    detail::LlamaDecideDeps deps;
    deps.ctx = im.ctx.get();
    deps.ctx_dft = im.ctx_dft.get();
    deps.vocab = im.vocab;
    deps.n_vocab = im.n_vocab;
    deps.n_ctx = im.cfg.n_ctx;
    // With a prefill device each piece is one graph whose width we choose, as in generate().
    deps.n_batch = im.prefill ? prefill_piece(im.cfg) : im.cfg.n_batch;
    deps.hook = im.hook.get();
    deps.source = &im.source;
    deps.moe_on = im.cfg.moe.enabled;
    deps.tmpls = im.chat_on ? im.chat_tmpls.get() : nullptr;
    deps.think_ctl = im.think_ctl;
    deps.prefill = im.prefill.get();
    deps.prefill_min_tokens = im.cfg.prefill.min_tokens;
    detail::LlamaDecideBackend backend(deps);

    if (!im.decide_cache_chosen) {
        // No kept state with a prefill device: llama.cpp would save and restore it through KV views
        // that still point where the state was before PrefillPath moved it (validation refuses `on`).
        im.decide_cache = detail::make_prefix_cache(im.prefill ? PrefixCacheMode::Off : im.cfg.decide.prefix_cache,
                                                    backend.prefill_cost_scales_with_tokens());
        im.decide_cache_chosen = true;
    }
    if (im.decide_probe) {
        std::vector<int32_t> ids;
        for (const std::string & c : req.choices) {
            const std::vector<detail::Token> t = backend.tokenize_plain(c);
            ids.push_back(t.empty() ? -1 : t[0]);
        }
        im.decide_probe->begin(ids);
    }
    DecideResult r = detail::run_decide(backend, im.decide_cache.get(), req);
    if (im.decide_probe) {
        im.decide_probe->end();
        if (r.ok)
            im.decide_probe->write(im.decide_seq, r.n_tokens, r.prefill.seconds, req.choices, r.choice_logp, r.best);
        ++im.decide_seq;
    }
    // The abort callback turns a cancel into a failed decode; that is a request honoured, not a
    // context gone bad, and run_decide has already emptied the sequence.
    if (!r.ok && r.fatal && im.cancel_requested.load(std::memory_order_relaxed)) {
        r.fatal = false;
        r.cancelled = true;
        r.error = "cancelled";
    }
    return r;
}

void Session::cancel() {
    impl_->cancel_requested.store(true, std::memory_order_relaxed);
}

std::unique_ptr<Session> Session::open(const SessionConfig & cfg,
                                       std::string & error,
                                       IRouteTraceSink * route_trace,
                                       IComputeTraceSink * compute_trace,
                                       IIoTraceSink * io_trace) {
    // A load the user cancelled (bmoe/load_progress.h) fails wherever it notices, and whatever fails
    // while the request stands is reported as the cancel it is.
    auto fail = [&](std::string msg) -> std::unique_ptr<Session> {
        error = load_cancel_requested() ? std::string(k_load_cancelled) : std::move(msg);
        return nullptr;
    };
    if (load_cancel_requested()) return fail("");

    // Create the session first so its Impl destructor owns backend teardown from this point
    // on: any failure below returns nullptr, destroying `self`, which frees the backend once.
    std::unique_ptr<Session> self(new Session());
    Impl & im = *self->impl_;
    im.cfg = cfg;
    load_progress_set(LoadStep::Model, 0.0f);

    // llama_backend_init/free is process-global and reference counted; init here, free in ~Impl.
    llama_backend_init();
    im.backend_inited = true;

    const auto t_load0 = clock_t_::now();

    // The gguf header answers several separate questions below — the arch-prefixed key for a
    // top-k override, the route trace's effective top-k, the run info's top-k/expert count, and
    // the streamer's per-tensor file offsets — and each used to reopen and reparse the file for
    // its own answer. Parse it at most once, lazily: the callers are conditional (a run with no
    // override, no trace and no streaming asks nothing), so an eager read would be work the
    // common path never needs. One parse serves both the model info and the offsets.
    GgufMeta gguf_meta;
    bool gguf_meta_read = false;
    auto meta = [&]() -> const GgufMeta & {
        if (!gguf_meta_read) {
            gguf_meta = read_gguf_meta(cfg.model_path.c_str(), &cfg.extra_shards);
            gguf_meta_read = true;
        }
        return gguf_meta;
    };
    auto gguf = [&]() -> const GgufModelInfo & { return meta().info; };

    // Load with the layout the streamer requires: file-backed mmap, no repack (a repacked
    // q4_K buffer would break the rebind), experts on CPU.
    llama_model_params mparams = llama_model_default_params();
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP;
    mparams.use_extra_bufts = false;
    mparams.n_gpu_layers = 0;
    // The nextn/MTP block is skipped at load unless asked for: llama.cpp marks its tensors
    // TENSOR_SKIP by default, and only --mtp builds a graph over them. n_layer_nextn comes from
    // the gguf metadata either way, so the "this model has no trained head" check below is
    // unaffected by this flag.
    mparams.load_mtp = cfg.spec.is_mtp() && cfg.spec.draft_model_path.empty();

    // The prefill device joins the scheduler as the model's only non-CPU device, with no layer
    // assigned to it: every weight still loads from the mmap, and the device runs nothing until
    // PrefillDevice moves layer weights onto it for a wide graph. Since the caller explicitly asked
    // for HTP, a missing or non-openable device is a load error, never a silent CPU fallback.
    std::vector<ggml_backend_dev_t> auto_devices;
    if (cfg.prefill.enabled()) {
        std::string derr;
        if (ggml_backend_dev_t dev = detail::PrefillPath::find_device(cfg.prefill.device, derr)) {
            im.prefill = std::make_unique<detail::PrefillPath>(dev);
            mparams.devices = im.prefill->model_devices();
            // With a device listed, llama.cpp would put CPU weights in the device's host buffer type,
            // which is an allocation and a copy, not the file mapping. The mapping is load-bearing.
            mparams.no_host = true;
        } else {
            // A requested accelerator must never silently become a CPU-only run: that would leave
            // the saved setting looking active while no HTP graph can execute.
            return fail(" was requested but could not be opened: " + derr + "; refusing CPU fallback");
        }
    }
    if (!im.prefill) {
        if (const ggml_backend_dev_t * devs = detail::PrefillPath::devices_without_prefill(auto_devices)) {
            mparams.devices = const_cast<ggml_backend_dev_t *>(devs);
        }
    }

    // Optional active-expert override: reduce the model's top-k routing (e.g. 8 -> 6) to cut
    // per-token compute and — under streaming — flash I/O, at a quality cost. Applied purely
    // through llama.cpp's public kv_overrides on the arch-prefixed expert_used_count key: the
    // graph then routes to fewer experts and the whole streaming path adapts automatically
    // (the router hook reads the top-k width from the graph). The array must outlive the load
    // call below. See docs/adding-a-model.md — no llama.cpp patch, no per-arch constants.
    llama_model_kv_override kv_overrides[2];
    std::memset(kv_overrides, 0, sizeof(kv_overrides)); // second entry stays the key[0]==0 terminator
    if (cfg.n_expert_used > 0) {
        const GgufModelInfo & info = gguf();
        if (!info.ok) return fail("cannot read gguf metadata: " + cfg.model_path);
        if (info.arch.empty()) return fail("gguf has no general.architecture; cannot set n_expert_used");
        if (info.n_expert <= 0)
            return fail("n_expert_used was set but the model is not MoE (no " + info.arch + ".expert_count)");
        if (cfg.n_expert_used > info.n_expert)
            return fail("n_expert_used=" + std::to_string(cfg.n_expert_used) + " exceeds the model's expert count (" +
                        std::to_string(info.n_expert) + ")");
        const std::string key = info.arch + ".expert_used_count";
        kv_overrides[0].tag = LLAMA_KV_OVERRIDE_TYPE_INT;
        std::snprintf(kv_overrides[0].key, sizeof(kv_overrides[0].key), "%s", key.c_str());
        kv_overrides[0].val_i64 = cfg.n_expert_used;
        mparams.kv_overrides = kv_overrides;
    }

    // llama.cpp's own loading progress (tensor bytes), for the app's progress bar (bmoe/load_progress.h).
    mparams.progress_callback = [](float p, void *) {
        load_progress_set(LoadStep::Model, p);
        return !load_cancel_requested(); // false makes llama.cpp give the load up
    };
    llama_model * model = nullptr;
    if (cfg.extra_shards.empty()) {
        model = llama_model_load_from_file(cfg.model_path.c_str(), mparams);
    } else {
        // An attached engram: the parts by path, so one table file can serve several quants of a model.
        std::vector<const char *> parts{cfg.model_path.c_str()};
        for (const std::string & p : cfg.extra_shards) parts.push_back(p.c_str());
        model = llama_model_load_from_splits(parts.data(), parts.size(), mparams);
    }
    if (!model) return fail("failed to load model: " + cfg.model_path);
    im.model.reset(model);

    im.vocab = llama_model_get_vocab(model);
    im.n_vocab = llama_vocab_n_tokens(im.vocab);
    im.n_layer = llama_model_n_layer(model);
    // Excluded from n_layer by llama.cpp, so ask for it separately. Zero on every model without a
    // trained MTP head — which is most ggufs, including quants of MTP-capable models that were
    // converted without the nextn tensors.
    im.n_layer_nextn = llama_model_n_layer_nextn(model);
    char arch[128] = {0};
    llama_model_meta_val_str(model, "general.architecture", arch, sizeof(arch));
    im.arch = arch;
    if (cfg.spec.is_mtp() && cfg.spec.draft_model_path.empty() && im.n_layer_nextn <= 0)
        return fail("MTP requested, but this GGUF has no embedded nextn/MTP block. Attach a separate MTP-only GGUF in Models, or use n-gram speculation.");
    // A separate MTP-only GGUF (llama.cpp's convert_hf_to_gguf.py --mtp) works for any architecture whose head
    // llama.cpp can draft with (qwen35, qwen35moe, qwen4exp, ...), as upstream BigMoeOnEdge's --mtp-head does. The
    // sidecar is checked against the target below: same architecture, an MTP block, same width and vocabulary.

    const MoeRecipe * recipe = nullptr;
    if (cfg.moe.enabled) {
        // Which tensors are the routed experts. An architecture the registry names keeps its row (and
        // its slot order) whenever the file holds exactly those tensors, so every model that streamed
        // before streams the same way. Any other MoE file - an architecture llama.cpp learned after the
        // registry was written, or a variant whose tensors differ from its row - is read off the file's
        // shapes, as upstream BigMoeOnEdge does since 0.34 (#266): a block's 3-D `.weight` whose third
        // extent is the declared expert count is a routed expert, every other tensor stays resident.
        const MoeRecipe * row = find_moe_recipe(arch);
        const ExpertLayout layout = discover_expert_layout(meta().offsets.extents, gguf().n_expert);
        bool row_matches = row != nullptr;
        if (row && layout.ok) {
            int n_row = 0;
            for (int p = 0; p < MoeRecipe::max_exps; ++p) {
                if (!row->exps_suffix[p]) continue;
                ++n_row;
                bool found = false;
                for (int q = 0; q < layout.n_slots; ++q)
                    if (layout.suffix[q] == row->exps_suffix[p]) found = true;
                if (!found) row_matches = false;
            }
            if (n_row != layout.n_slots) row_matches = false;
        }
        if (row_matches) {
            recipe = row;
        } else if (layout.ok) {
            for (int p = 0; p < MoeRecipe::max_exps; ++p) {
                im.discovered_suffix[p] = p < layout.n_slots ? layout.suffix[p] : std::string();
                im.discovered_recipe.exps_suffix[p] = p < layout.n_slots ? im.discovered_suffix[p].c_str() : nullptr;
            }
            im.discovered_recipe.arch = im.arch.c_str();
            recipe = &im.discovered_recipe;
            std::fprintf(stderr, "bmoe: architecture '%s': %d expert tensors per layer read from the file (%s%s%s%s%s)\n",
                         arch, layout.n_slots, layout.suffix[0].c_str(), layout.n_slots > 1 ? ", " : "",
                         layout.n_slots > 1 ? layout.suffix[1].c_str() : "", layout.n_slots > 2 ? ", " : "",
                         layout.n_slots > 2 ? layout.suffix[2].c_str() : "");
        } else {
            return fail(std::string("not a MoE this engine streams (architecture '") + arch + "'): " + layout.error);
        }
    }

    // Chat templates are model-bound: initialise once here, apply per prompt in generate().
    if (cfg.chatml) {
        try {
            im.chat_tmpls = common_chat_templates_init(model, "");
            im.chat_on = true;
            // Which "thinking off" mechanism this template supports is a property of the model, so
            // it is settled once here rather than re-derived on every turn.
            im.think_ctl = detail::probe_think_control(im.chat_tmpls.get());
            try {
                const auto caps = common_chat_templates_get_caps(im.chat_tmpls.get());
                if (caps.contains("reasoning_effort_levels") && caps["reasoning_effort_levels"].is_array()) {
                    for (const auto & l : caps["reasoning_effort_levels"]) {
                        if (l.is_string()) im.effort_levels.push_back(l.get<std::string>());
                    }
                }
            } catch (const std::exception &) {
                im.effort_levels.clear();
            }
        } catch (const std::exception & e) {
            std::fprintf(stderr, "bmoe: chat template unavailable (%s); using raw prompts\n", e.what());
            im.chat_on = false;
        }
    }

    // The MTP block lives at layer index n_layer and routes experts of its own, so with speculation
    // on the hook and the streamer must span the trunk PLUS the head. The index space is contiguous
    // and the tensor naming identical, so this bound is the only thing standing between the streamer
    // and the MTP experts — left at n_layer they are silently skipped and stay mmap-resident.
    const int n_layer_streamed = im.n_layer + ((cfg.spec.is_mtp() && cfg.spec.draft_model_path.empty()) ? im.n_layer_nextn : 0);
    im.hook = std::make_unique<RouterHook>(recipe ? *recipe : MoeRecipe{}, n_layer_streamed);
    im.hook->set_prefetch_layers(cfg.moe.prefetch_layers);
    im.hook->set_drop_policy(cfg.moe.drop_cold_frac, cfg.moe.drop_renorm, cfg.moe.drop_prefill);
    im.hook->set_expert_substitute(cfg.moe.substitute_lambda);
    im.hook->set_predict_log(cfg.moe.predict_log);
    im.hook->set_predict_prefetch(cfg.moe.predict_prefetch, cfg.moe.predict_spec_max);
    im.hook->set_route_ahead(cfg.moe.route_ahead);
    if (cfg.decide.enabled && !cfg.decide.probe_path.empty()) {
        im.decide_probe = std::make_unique<DecideProbe>(cfg.model_path, im.n_layer, gguf().n_expert,
                                                        llama_model_n_embd(model), cfg.decide.probe_path);
        if (!im.decide_probe->ok()) return fail("decide probe: " + im.decide_probe->error());
        im.hook->set_probe(im.decide_probe.get());
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = cfg.n_ctx;
    cparams.n_batch = cfg.n_batch;
    // The graph is reserved for the widest ubatch, so this is what sets the resident compute
    // buffers — the memory this engine is always short of. 0 keeps the historical behaviour
    // (one graph as wide as the batch); a smaller value chunks prefill to buy that memory back.
    cparams.n_ubatch = cfg.n_ubatch > 0 ? (uint32_t) cfg.n_ubatch : (uint32_t) cfg.n_batch;
    // A sliding-window layer keeps its window (plus one ubatch), not the whole context (upstream #580).
    // llama.cpp's own default is a full-size cache on those layers too (common/, which its server and
    // CLI use, turns it off); on a mostly windowed model (Gemma) that is most of the context's memory
    // spent on cells no token reads: Gemma 4 26B-A4B at 16384 context held ~2 GiB for its context where
    // the window needs a fraction. A cut further back than the window is served from a context
    // checkpoint instead (kv_prefix_intact), and the checkpoints copy only the window. The draft
    // context copies these parameters.
    cparams.swa_full = false;
    // The streamer needs the callback to see routing; the compute trace needs it to time nodes.
    // Installing it for the trace alone is what lets a NON-streamed run be measured — the dense
    // mmap baseline the streamed numbers are argued against.
    // The prefill device needs it once, for the capture that finds the layer weights.
    if (cfg.moe.enabled || compute_trace || im.prefill) {
        cparams.cb_eval = &RouterHook::c_eval;
        cparams.cb_eval_user_data = im.hook.get();
    }
    // Placement is decided here, by moving weights; a backend's own offload heuristic would move
    // ops of CPU-resident weights to the device on its own (GPU backends do for wide batches).
    if (im.prefill) {
        cparams.op_offload = false;
        cparams.n_outputs_max = (uint32_t) PrefillDeviceConfig::max_outputs;
    }
    // Rejecting a draft means rewinding the KV to the last accepted position. With recurrent-state
    // snapshots the rewind is a cheap restore; without them llama.cpp has to fall back to replaying
    // the sequence, which would hand back exactly the decode the speculation just saved.
    if (cfg.spec.enabled()) cparams.n_rs_seq = (uint32_t) cfg.spec.draft_max;
    // KV cache type (per model in the app). Flash attention stays on llama.cpp's "auto", which a quantized V
    // cache requires; the draft context below copies these parameters, so it uses the same type.
    if (cfg.kv_cache_type == 1 || cfg.kv_cache_type == 2) {
        const ggml_type t = cfg.kv_cache_type == 1 ? GGML_TYPE_Q8_0 : GGML_TYPE_Q4_0;
        cparams.type_k = t;
        cparams.type_v = t;
        std::fprintf(stderr, "bmoe: KV cache type %s\n", ggml_type_name(t));
    }

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) return fail("failed to create context");
    im.ctx.reset(ctx);
    llama_set_n_threads(ctx, cfg.n_threads, cfg.n_threads_batch);

    // Optional LoRA adapter. llama.cpp frees it together with the model, so it needs no handle of its own.
    llama_adapter_lora * lora = nullptr;
    float lora_scale = cfg.lora_scale;
    if (!cfg.lora_path.empty()) {
        lora = llama_adapter_lora_init(model, cfg.lora_path.c_str());
        if (!lora) return fail("failed to load the LoRA adapter (it must be made for this model): " + cfg.lora_path);
        if (llama_set_adapters_lora(ctx, &lora, 1, &lora_scale) != 0)
            return fail("failed to apply the LoRA adapter: " + cfg.lora_path);
    }

    // Optional multimodal projector; kept CPU-side. It coexists with speculative decoding: a turn that
    // carries images decodes plainly (spec_on / mtp_on are off for it) and both contexts' KV is wiped
    // before and after it, so the draft context never sees media positions.
    if (!cfg.mmproj_path.empty()) {
#ifdef BMOE_HAVE_MTMD
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = false;
        mp.print_timings = false;
        mp.warmup = false;
        mp.n_threads = cfg.n_threads;
        // Stop during an image's encoder (upstream #486): it has no decode boundary for the abort callback, so
        // without this a Stop waited for the whole encode. An encode ended early yields an output no one reads:
        // the decode that follows is aborted by the same flags and the turn ends as cancelled.
        mp.cb_eval = [](ggml_tensor *, bool ask, void * user) -> bool {
            auto * p = static_cast<Impl *>(user);
            if (ask) return ++p->encoder_asked % 16u == 0;
            return !p->cancelled();
        };
        mp.cb_eval_user_data = &im;
        // Not loaded here: only a turn with images loads it (see generate), so it costs no memory meanwhile.
        if (FILE * f = std::fopen(cfg.mmproj_path.c_str(), "rb")) std::fclose(f);
        else return fail("cannot read the vision projector (mmproj): " + cfg.mmproj_path);
        im.mmproj_path = cfg.mmproj_path;
        im.mmproj_params = mp;
#else
        return fail("this build has no multimodal support (BMOE_ENABLE_MULTIMODAL was off)");
#endif
    }

    // MTP's draft context is either the target's embedded nextn head, or an independently loaded
    // MTP-only GGUF. A detached head reads the target's hidden states through ctx_other (a Qwen4Exp head
    // converted with --mtp-shared-embd also borrows the token embeddings/output there).
    if (cfg.spec.is_mtp()) {
        llama_model * draft_model = model;
        if (!cfg.spec.draft_model_path.empty()) {
            llama_model_params draft_mparams = llama_model_default_params();
            draft_mparams.load_mode = LLAMA_LOAD_MODE_MMAP;
            draft_mparams.use_extra_bufts = false;
            draft_mparams.n_gpu_layers = 0;
            draft_mparams.load_mtp = true;
            // With a prefill device the target's device list is the accelerator alone. The detached
            // head runs on the host in every phase, so it gets an empty list (CPU only) rather than
            // llama.cpp's default, which would open the same HTP device a second time.
            static ggml_backend_dev_t cpu_only_devices[1] = {nullptr};
            if (im.prefill) draft_mparams.devices = cpu_only_devices;
            draft_mparams.progress_callback = [](float p, void *) {
                load_progress_set(LoadStep::Draft, p);
                return !load_cancel_requested();
            };
            draft_model = llama_model_load_from_file(cfg.spec.draft_model_path.c_str(), draft_mparams);
            if (!draft_model) return fail("failed to load separate MTP draft GGUF: " + cfg.spec.draft_model_path);
            im.model_dft.reset(draft_model);
            char draft_arch[128] = {0};
            llama_model_meta_val_str(draft_model, "general.architecture", draft_arch, sizeof(draft_arch));
            if (std::strcmp(draft_arch, arch) != 0)
                return fail("MTP draft architecture mismatch: target is '" + std::string(arch) + "', draft is '" + draft_arch + "'.");
            if (llama_model_n_layer_nextn(draft_model) <= 0)
                return fail("The selected draft GGUF has no MTP/nextn block. Convert it with llama.cpp's --mtp option.");
            if (llama_model_n_embd(draft_model) != llama_model_n_embd(model) ||
                llama_vocab_n_tokens(llama_model_get_vocab(draft_model)) != llama_vocab_n_tokens(llama_model_get_vocab(model)))
                return fail("MTP draft does not match the target embedding width/vocabulary; choose the matching draft GGUF.");
        }

        llama_context_params dparams = cparams;
        dparams.ctx_type = LLAMA_CONTEXT_TYPE_MTP;
        dparams.n_rs_seq = 0;
        if (draft_model != model) {
            dparams.ctx_other = ctx;
            // A detached head has its own file and is not part of the target streamer's offset map.
            // A stream conflict is rejected above; keep diagnostics/prefill hooks from treating this
            // independent model's layer ids as the target's layers.
            dparams.cb_eval = nullptr;
            dparams.cb_eval_user_data = nullptr;
        }
        dparams.n_ubatch = (uint32_t) std::max(cfg.spec.draft_max + 1, mtp_draft_ubatch);
        if (dparams.n_ubatch > cparams.n_ubatch) dparams.n_ubatch = cparams.n_ubatch;
        llama_context * ctx_dft = llama_init_from_model(draft_model, dparams);
        if (!ctx_dft) return fail("failed to create the MTP draft context");
        im.ctx_dft.reset(ctx_dft);
        llama_set_n_threads(ctx_dft, cfg.n_threads, cfg.n_threads_batch);
        // The model's own MTP head drafts with the same weights the target runs, LoRA included; a separate
        // drafter file is a model of its own the adapter was not made for.
        if (lora && draft_model == model && llama_set_adapters_lora(ctx_dft, &lora, 1, &lora_scale) != 0)
            return fail("failed to apply the LoRA adapter to the MTP draft context: " + cfg.lora_path);
    }

    // Opt-in sampling. temp <= 0 leaves smpl null and the decode loop on argmax — the deterministic
    // default the byte-identity gates rely on. temp > 0 builds the standard chain, using only the
    // public llama_sampler_* API (hard rule 1): common_sampler lives in the non-stable common layer.
    static_assert(SamplingConfig{}.seed == LLAMA_DEFAULT_SEED,
                  "SamplingConfig::seed default must mirror LLAMA_DEFAULT_SEED");
    im.smpl = build_sampler_chain(cfg.sampling, im.n_vocab, cfg.n_ctx, /*allow_penalties*/ !cfg.spec.enabled());

    // One abort callback for the session's whole life, checking two independent predicates:
    // an explicit cancel() request (any mode) and a fatal streaming I/O error (overlap only).
    // Installing it unconditionally is what lets cancel() interrupt a serial decode too.
    llama_set_abort_callback(
        ctx,
        [](void * ud) -> bool {
            auto * p = static_cast<Impl *>(ud);
            // While the session is being opened, a cancelled load also stops the warm-up decode (which
            // pages the weights in through the mapping - minutes from slow storage).
            return p->cancelled() || p->source.fatal() ||
                   (p->opening.load(std::memory_order_relaxed) && load_cancel_requested());
        },
        &im);

    // Built before the capture warm-up on purpose: the driver's constructor turns on nextn
    // extraction for both contexts, which is what the target graph looks like for the rest of the
    // session. Capturing the graph it actually runs beats capturing the one it briefly had.
    if (cfg.spec.is_mtp()) {
        common_params_speculative sp;
        sp.types = {COMMON_SPECULATIVE_TYPE_DRAFT_MTP};
        sp.draft.n_max = cfg.spec.draft_max;
        sp.draft.n_min = 0; // never skip a whole draft; width is bounded by n_max and p_min below
        // The head's own confidence floor for continuing to draft. At 0 (the default) it drafts
        // n_max tokens however unsure it is, which is what the host was measured at; above 0 the
        // width becomes adaptive per step. See SpecConfig::draft_p_min for why that pays twice on a
        // streamed device.
        sp.draft.p_min = cfg.spec.draft_p_min;
        sp.draft.ctx_tgt = ctx; // self-speculation: one model, two contexts over it
        sp.draft.ctx_dft = im.ctx_dft.get();
        im.mtp.reset(common_speculative_init(sp, /*n_seq*/ 1));
        if (!im.mtp) return fail("failed to initialise MTP speculative decoding");
    }

    // The wide verify batch belongs to the loop, not to a source: whoever drafted, the target is
    // handed 1 + draft_max positions in one decode. Allocated for any speculation, which is what
    // lets the n-gram source reuse the whole verify half without a draft context.
    if (cfg.spec.enabled()) {
        // One batch for the session, wide enough for the larger of its two roles.
        im.mtp_batch = llama_batch_init(std::max(cfg.n_batch, cfg.spec.draft_max + 1), /*embd*/ 0, /*n_seq_max*/ 1);
        im.mtp_batch_owned = true;
        im.draft_buf.reserve((size_t) cfg.spec.draft_max);
    }

    if (load_cancel_requested()) return fail("");
    if (cfg.moe.enabled) {
        load_progress_set(LoadStep::Experts, 0.0f);
        // Capture warm-up: one mmap-resident decode so the eval-callback can harvest the expert
        // tensor pointers from the graph. Any valid token builds the same graph (the expert
        // tensor structure is prompt-independent), so use BOS; KV is wiped afterwards.
        im.hook->begin_capture();
        llama_token warm_tok = llama_vocab_bos(im.vocab);
        if (warm_tok < 0) warm_tok = 0;
        if (cfg.spec.is_mtp()) {
            batch_fill(im.mtp_batch, &warm_tok, 1, /*pos0*/ 0, /*all_logits*/ true);
            if (llama_decode(ctx, im.mtp_batch) != 0) return fail("capture warm-up decode failed");
            // With an embedded head, the MTP graph shares the target model and its eval callback,
            // so capture its experts in the same file-offset space. A separate sidecar has its own
            // GGUF and deliberately has no target RouterHook callback; process it during capture
            // only for the embedded case. The target model's experts remain streamed either way.
            if (cfg.spec.draft_model_path.empty() &&
                !common_speculative_process(im.mtp.get(), to_common_batch(im.mtp_batch)))
                return fail("MTP capture warm-up failed: the draft context could not process the batch");
        } else {
            llama_batch warm = llama_batch_get_one(&warm_tok, 1);
            if (llama_decode(ctx, warm) != 0) return fail("capture warm-up decode failed");
        }
        im.hook->end_capture();

        const GgufOffsets & offs = meta().offsets;
        if (!offs.ok) return fail("cannot read gguf offsets: " + cfg.model_path);

        std::vector<LayerExperts> layers = im.hook->captured();
        int n_expert = 0;
        int n_bound = 0;
        for (LayerExperts & L : layers) {
            if (!L.bound) continue;
            ++n_bound;
            for (int p = 0; p < MoeRecipe::max_exps; ++p) {
                if (!recipe->exps_suffix[p]) continue; // slot unused by this architecture
                ggml_tensor * t = L.proj[p].tensor;
                if (!t)
                    return fail(std::string("captured MoE layer is missing expert tensor '") + recipe->exps_suffix[p] +
                                "'");
                auto it = offs.off_by_name.find(t->name);
                if (it == offs.off_by_name.end()) return fail(std::string("no gguf offset for tensor ") + t->name);
                L.proj[p].file_off = it->second;
                L.proj[p].file_idx = offs.file_by_name.at(t->name); // same parse as the offset, so present
                const int ne2 = (int) t->ne[2];
                if (n_expert == 0)
                    n_expert = ne2;
                else if (ne2 != n_expert)
                    return fail(std::string("inconsistent expert count: tensor ") + t->name + " has " +
                                std::to_string(ne2) + ", expected " + std::to_string(n_expert));
            }
        }
        if (n_bound == 0) return fail("no MoE expert tensors captured — is this a MoE model?");

        // Computed before init consumes `layers`: the dense split needs the captured expert
        // tensor names and the gguf sizes together.
        std::vector<uint64_t> dense_bytes;
        if (route_trace) dense_bytes = dense_bytes_per_layer(offs, layers, n_layer_streamed);

        // Hand the streamer the dense (non-expert) model weights: every captured weight leaf that IS
        // a gguf tensor (dropping graph inputs and KV, which share the leaf shape) and is NOT one of
        // the streamed experts. Built before init consumes `layers`. Anonymous/Pinned read these into
        // their own buffers; every mode needs the list to hold back a tensor too large to be
        // resident at all (qwen4exp's n-gram table), which must also leave the warm sweep and the
        // residency sensor — see DenseWeights::hold_back_oversized.
        std::vector<std::string> unaccounted; // file tensors no policy owns; decides release-mmap below
        {
            const std::unordered_set<std::string> expert_names = expert_tensor_names(layers);
            // The subset the graph only row-gathers, when the run asked for the row policy. Their
            // membership is the hook's verdict on what the graph did, and this is a filter over the
            // dense list rather than a second list, so a table cannot be both resident and streamed.
            const std::unordered_set<std::string> row_names =
                cfg.moe.row_stream ? im.hook->row_gathered_weights() : std::unordered_set<std::string>();
            // Walk the captured OBJECTS, not the name map: a tied output head gives two tensors
            // one name over one file range, and a name-keyed walk would rebind only one of them
            // and leave the other reading the mmap for the life of the run. Twins are folded into
            // one entry's alias list so the bytes are still read and allocated exactly once.
            std::vector<DenseTensorRef> dense, rows;
            std::unordered_map<uint64_t, size_t> dense_at; // (shard, file offset) -> index in `dense`
            for (ggml_tensor * t : im.hook->captured_weight_objects()) {
                if (!t) continue;
                const std::string name = t->name;
                if (expert_names.count(name)) continue;
                auto off = offs.off_by_name.find(name);
                auto sz = offs.size_by_name.find(name);
                if (off == offs.off_by_name.end() || sz == offs.size_by_name.end()) continue; // not a file tensor
                const int file_idx = offs.file_by_name.at(name);
                const uint64_t key = ((uint64_t) (uint32_t) file_idx << 48) ^ off->second;
                auto seen = dense_at.find(key);
                if (seen != dense_at.end()) {
                    dense[seen->second].aliases.push_back(t);
                    continue;
                }
                DenseTensorRef d;
                d.tensor = t;
                d.file_off = off->second;
                d.size = sz->second;
                d.file_idx = file_idx;
                // qwen4exp's n-gram table is made to stay on flash (the graph gathers a few rows per
                // token). Qwen4-35B's (~11 GB at Q4) fits under MemAvailable, so the size rule alone
                // read all of it into RAM; it now stays mmap'd unless the row policy takes it.
                d.keep_mapped = im.arch == "qwen4exp" && name == "per_layer_token_embd.weight" &&
                                !row_names.count(name);
                dense_at.emplace(key, dense.size());
                dense.push_back(d);
                // A table with a twin is by definition also read some other way, so it cannot have
                // qualified as row-gathered; the guard costs nothing and keeps that coupling explicit.
                if (row_names.count(name)) rows.push_back(d);
            }
            for (const DenseTensorRef & d : dense)
                if (!d.aliases.empty())
                    std::fprintf(stderr, "bmoe: '%s' is bound %zu times over one range (tied head) — all rebound\n",
                                 d.tensor->name, d.aliases.size() + 1);
            // Every gguf tensor that is neither streamed nor in the dense list is one the capture
            // decode never touched. With speculation off that is a tensor llama.cpp did not even load
            // (load_mtp is off, so the MTP block stays in the file): nothing in this session can
            // reach it. With the MTP draft on, a second context builds a second graph, and a tensor
            // the capture missed may be one that graph reads, so the list then blocks release-mmap.
            // Only release-mmap reads this list, so only a run that asked for it pays to build it.
            if (cfg.moe.release_mmap) {
                std::unordered_set<std::string> owned;
                owned.reserve(dense.size());
                for (const DenseTensorRef & d : dense)
                    if (d.tensor) owned.insert(d.tensor->name);
                for (const auto & kv : offs.off_by_name)
                    if (!expert_names.count(kv.first) && !owned.count(kv.first)) unaccounted.push_back(kv.first);
            }
            const uint64_t row_budget = (uint64_t) std::max(0, cfg.moe.row_stream_mb) * 1024ull * 1024ull;
            im.source.set_dense_tensors(std::move(dense));
            im.source.set_row_tensors(std::move(rows), row_budget);
        }

        if (im.prefill) im.prefill->keep_stream_layout(layers, offs.shard_paths);
        if (im.prefill) im.prefill->read_experts_from(&im.source);
        if (load_cancel_requested()) return fail("");
        load_progress_set(LoadStep::Weights, 0.0f); // the dense weights' reads report by bytes from here
        if (!im.source.init(offs.shard_paths, n_expert, std::move(layers), cfg.moe))
            return fail("expert stream source init failed");
        {
            // The effective top-k tells the cache a wide (prefill) graph from a decode (cache_prefill_cold).
            int top_k = cfg.n_expert_used;
            if (top_k <= 0) {
                const GgufModelInfo & mi = gguf();
                top_k = mi.ok ? mi.n_expert_used : 0;
            }
            im.source.set_top_k(top_k);
            im.source.set_drop_floor(im.source.worst_cycle_bytes(top_k));
        }
        im.hook->set_source(&im.source);
        // The row policy exists only once dense_.init has taken the tables over; null means nothing
        // qualified or the takeover declined, and the hook then costs exactly nothing per node.
        im.hook->set_row_source(im.source.row_source());

        // Drop the model file's mapping once nothing reads through it (core/src/io/mapping_release.h).
        // Safety is decided here, not in the module, and it is decided by looking rather than by
        // reasoning: the release is correct only while nothing still dereferences the mapping, so the
        // engine asks the OS whether any weight the graph read still points inside it. That covers
        // every residency policy at once — a dense set left mmap'd, a table held back as oversized,
        // and the twin a tied output head creates, which carries the same name as the embedding table
        // and which no name-based accounting can see.
        //
        // It is a check over the pointers the capture pass observed, not a proof about the ones it
        // did not: a graph shape this session never built could hold another. That residue, plus the
        // gguf tensors no policy owns once the MTP draft adds a second graph, is why the flag is
        // opt-in rather than on by default.
        std::vector<const void *> weight_addrs;
        if (cfg.moe.release_mmap) {
            weight_addrs.reserve(im.hook->captured_weight_objects().size());
            for (const ggml_tensor * t : im.hook->captured_weight_objects())
                if (t && t->data) weight_addrs.push_back(t->data);
        }
        const size_t still_mapped =
            cfg.moe.release_mmap ? pio::addresses_in_file_mappings(offs.shard_paths, weight_addrs) : 0;
        if (cfg.moe.release_mmap) {
            if (still_mapped) {
                std::fprintf(stderr, "bmoe: release-mmap skipped: %zu weight(s) still read the model's mapping\n",
                             still_mapped);
            } else if (!unaccounted.empty() && cfg.spec.is_mtp()) {
                std::fprintf(stderr, "bmoe: release-mmap skipped: %zu file tensor(s) no policy owns (first: %s)\n",
                             unaccounted.size(), unaccounted.front().c_str());
            } else {
                const pio::MappingReleaseReport r =
                    pio::release_file_mappings(offs.shard_paths, &im.mapping_placeholders);
                // Lanes opened while the section was alive stay serialised against it even once it
                // is gone (measured: iobench S3 vs S4), so the readers are reopened after the release.
                if (r.supported && (r.views_unmapped || r.sections_closed) && !im.source.reopen_readers())
                    std::fprintf(stderr, "bmoe: release-mmap: reader reopen failed; reads stay serialised\n");
                if (r.supported) // POSIX has nothing to undo and says nothing
                    std::fprintf(stderr,
                                 "bmoe: release-mmap: %d view(s) unmapped (%llu MiB), %d section(s) closed%s%s%s\n",
                                 r.views_unmapped, (unsigned long long) (r.bytes >> 20), r.sections_closed,
                                 r.plugs_missed ? ", handle slot not reclaimed" : "", r.error.empty() ? "" : "; ",
                                 r.error.c_str());
            }
        }

        if (route_trace) {
            im.route_trace = route_trace;
            im.hook->set_trace(true);

            RouteTraceStatic st;
            st.model = cfg.model_path;
            st.arch = im.arch;
            // The streamed span, not the trunk: with speculation on, the MTP block is a layer the
            // streamer manages like any other, and a trace that stopped at the trunk would drop it.
            st.n_layer = n_layer_streamed;
            st.n_expert = n_expert;
            // The effective top-k: an override IS the applied width, otherwise the model's own.
            st.n_expert_used = cfg.n_expert_used;
            if (st.n_expert_used <= 0) {
                const GgufModelInfo & info = gguf();
                st.n_expert_used = info.ok ? info.n_expert_used : 0;
            }
            st.dense_bytes_per_layer = std::move(dense_bytes);
            st.expert_bytes_per_layer.resize((size_t) n_layer_streamed);
            for (int il = 0; il < n_layer_streamed; ++il)
                st.expert_bytes_per_layer[(size_t) il] = im.source.expert_bytes(il);
            route_trace->on_static(st);
        }

        if (io_trace) {
            im.io_trace = io_trace;
            im.source.set_io_trace(true);
        }

        if (cfg.moe.overlap) {
#ifdef BMOE_HAVE_EXPERT_READY_HOOK
            im.source.enable_overlap_hook();
#else
            return fail("--overlap requires the bmoe llama.cpp fork (expert-ready hook not compiled in)");
#endif
        }

        im.clear_memory(ctx); // discard warm-up KV
        if (im.ctx_dft) llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
    }
    // The window a checkpoint is judged against is the attention's, and a memory with a recurrent part
    // reports that part's one position as its minimum, never the window's start: such a model is judged
    // as one without a window, as llama.cpp's server judges it. A windowed model with a recurrent state
    // otherwise never found a checkpoint it could restore. (Upstream #683.)
    const bool recurrent_state = llama_model_is_recurrent(model) || llama_model_is_hybrid(model);
    im.checkpoints.configure(cfg.ctx_checkpoints, cfg.checkpoint_min_step, recurrent_state ? 0 : llama_model_n_swa(model),
                             (size_t) cfg.checkpoint_budget_mib << 20);

    if (load_cancel_requested()) return fail("");
    if (im.prefill) {
        load_progress_set(LoadStep::Npu, 0.0f);
        std::string perr;
        bool opened_dev = false;
        try {
            opened_dev = im.prefill->open(ctx, im.vocab, *im.hook, cfg.prefill, cfg.moe, im.n_layer, perr);
        } catch (const std::exception & e) {
            perr = std::string("prefill device open threw: ") + e.what();
        }
        if (!opened_dev) return fail(perr);
        load_progress_set(LoadStep::Npu, 1.0f);
    }
    if (load_cancel_requested()) return fail(""); // also what a cancel during the NPU step comes to
    load_progress_set(LoadStep::Finish, 0.0f);

    // Decode traces. Outside the streaming block on purpose: the compute trace measures the graph,
    // which exists with or without the streamer, so a dense mmap baseline can be traced and
    // compared. The I/O trace was armed above (it needs the source) and only reports here.
    if (compute_trace || im.io_trace) {
        DecodeTraceStatic st;
        st.model = cfg.model_path;
        st.arch = im.arch;
        st.n_layer = im.n_layer;
        st.n_threads = cfg.n_threads;
        st.io_threads = cfg.moe.enabled ? cfg.moe.io_threads : 0;
        st.o_direct = cfg.moe.enabled && im.source.stats().o_direct; // the open's outcome, not the request
        st.overlap = cfg.moe.enabled && cfg.moe.overlap;
        if (compute_trace) {
            im.compute_trace = compute_trace;
            im.hook->set_compute_trace(true, cfg.compute_trace_layers);
            compute_trace->on_static(st);
        }
        if (im.io_trace) im.io_trace->on_static(st);
    }

    // What this session IS, for any metrics sink that will describe what it DOES. Built here, where
    // every fact is resolved: cache_mb in particular is what the streamer settled on, which under
    // auto-sizing is a number no flag ever mentioned.
    {
        RunInfo & ri = im.info;
        const std::string & p = cfg.model_path;
        const size_t slash = p.find_last_of("/\\");
        ri.model = slash == std::string::npos ? p : p.substr(slash + 1);
        ri.arch = im.arch;
        ri.n_layer = im.n_layer;
        ri.engine_version = version();
        ri.n_threads = cfg.n_threads;
        ri.n_ctx = cfg.n_ctx;
        ri.n_ubatch = cfg.n_ubatch;
        ri.chatml = cfg.chatml;
        ri.compute_trace_layers = cfg.compute_trace_layers;
        ri.spec = cfg.spec.is_mtp() ? "mtp" : cfg.spec.is_ngram() ? "ngram" : "off";
        ri.spec_draft_max = cfg.spec.enabled() ? cfg.spec.draft_max : 0;
        ri.mtp_p_min = cfg.spec.is_mtp() ? cfg.spec.draft_p_min : 0.0f;
        ri.ngram_min_match = cfg.spec.is_ngram() ? cfg.spec.ngram_min_match : 0;
        ri.temp = cfg.sampling.temp;
        ri.top_k = cfg.sampling.top_k;
        ri.top_p = cfg.sampling.top_p;
        ri.seed = cfg.sampling.seed;
        ri.moe_stream = cfg.moe.enabled;
        ri.cache_auto = cfg.moe.cache_auto;
        ri.cache_floor_mb = cfg.moe.cache_floor_mb;
        ri.cache_ceil_mb = cfg.moe.cache_ceil_mb;
        ri.force_cache = cfg.moe.force_cache;
        ri.load_all = cfg.moe.enabled && cfg.moe.load_all;
        ri.io_threads = cfg.moe.enabled ? cfg.moe.io_threads : 0;
        ri.overlap = cfg.moe.enabled && cfg.moe.overlap;
        ri.io_two_wave = cfg.moe.enabled && cfg.moe.io_two_wave;
        ri.prefetch_layers = cfg.moe.enabled ? cfg.moe.prefetch_layers : 0;
        ri.route_ahead = cfg.moe.enabled ? cfg.moe.route_ahead : 0;
        ri.predict_prefetch = cfg.moe.enabled && cfg.moe.predict_prefetch;
        ri.predict_log = cfg.moe.enabled && cfg.moe.predict_log;
        ri.predict_spec_max = cfg.moe.enabled ? cfg.moe.predict_spec_max : 0;
        ri.prefetch_sync = cfg.moe.enabled && cfg.moe.prefetch_sync;
        ri.drop_cold_frac = cfg.moe.enabled ? cfg.moe.drop_cold_frac : 0.0f;
        ri.drop_renorm = cfg.moe.drop_renorm;
        ri.drop_prefill = cfg.moe.drop_prefill;
        ri.substitute_lambda = cfg.moe.enabled ? cfg.moe.substitute_lambda : 0.0f;
        // The CSV keeps the two familiar flags, derived from the resolved dense-weights policy.
        ri.dense_weights = cfg.moe.dense_weights == DenseWeightsMode::Mmap        ? "mmap"
                           : cfg.moe.dense_weights == DenseWeightsMode::Anonymous ? "anon"
                           : cfg.moe.dense_weights == DenseWeightsMode::Pinned    ? "ahwb"
                                                                                  : "warm";
        if (cfg.moe.enabled) {
            const IExpertSource::Stats st = im.source.stats();
            ri.cache_mb = (int) (st.cache_budget_bytes / (1024ull * 1024ull));
            // o_direct from the same sample: whether the shard readers actually got cache bypass
            // (O_DIRECT honoured, or F_NOCACHE applied on Apple), never what the flag asked for.
            ri.o_direct = st.o_direct;
        }
        // The EFFECTIVE top-k: an override IS the applied width, otherwise the model's own. Same
        // resolution the route trace does, and worth a header read — a run whose top-k is unknown
        // cannot be compared against one whose top-k differs, which is most of the point.
        ri.n_expert_used = cfg.n_expert_used;
        if (ri.n_expert_used <= 0 || ri.n_expert == 0) {
            const GgufModelInfo & mi = gguf();
            if (mi.ok) {
                ri.n_expert = mi.n_expert;
                if (ri.n_expert_used <= 0) ri.n_expert_used = mi.n_expert_used;
            }
        }
        // Last, because it needs both numbers above: the budget the streamer settled on and the
        // width that was actually applied. Rounded UP — a cycle reported as smaller than it is
        // would put a budget on the wrong side of the cliff in exactly the borderline case.
        ri.cache_cycle_mb =
            (int) ((im.source.worst_cycle_bytes(ri.n_expert_used) + 1024ull * 1024ull - 1) / (1024ull * 1024ull));
    }

    // The effective routing width, resolved once: an override IS the applied width, otherwise the
    // model's own count. Exposed so a UI can interpret drop_cold_frac, and used by the warning below.
    im.n_expert_used = cfg.n_expert_used;
    if (im.n_expert_used <= 0) {
        const GgufModelInfo & mi = gguf();
        im.n_expert_used = mi.ok ? mi.n_expert_used : 0;
    }

    // Cache-aware dropping on a narrow routing: say so once, at load.
    //
    // The threshold is a fraction of the uniform share 1/top-k, so what it removes scales with how
    // wide the routing is. At top-k 8 (where it was measured) it trims a long tail; at top-k 2 the
    // same fraction can discard the whole minority expert on every miss, which is closer to halving
    // the routing than to trimming it. The engine has no way to know whether that is acceptable for
    // a given model, so it states the fact rather than clamping the flag — a silent adjustment
    // would be worse than a loud caveat.
    if (cfg.moe.enabled && cfg.moe.drop_cold_frac > 0.0f) {
        const int k = im.n_expert_used;
        if (k > 0 && k <= MoeStreamConfig::drop_low_topk_warn)
            std::fprintf(stderr,
                         "bmoe: WARNING drop-cold-experts=%.2f with top-k %d — the threshold is %.1f%% of the "
                         "routing here, against 12.5%% at the top-k 8 this was measured on. Expect it to discard "
                         "much more, and check output quality on your own task.\n",
                         (double) cfg.moe.drop_cold_frac, k, 100.0 * cfg.moe.drop_cold_frac / k);
    }

    // A cache budget below one token's worst-case cycle: say so once, at load.
    //
    // The number is computable from the model's shape alone, so this costs nothing and is available
    // at the only moment it can still be acted on. It is a warning, not a rejection: the budget is
    // legal, the run is byte-correct, and cache_min_mb already rejects the band it was drawn for.
    // What this catches is the case that number cannot see — a budget comfortably above the fixed
    // floor and still under THIS model's cycle, which --n-expert-used widens without touching the
    // budget. Below the cycle no entry survives to the next token, so the run pays management and
    // RAM for a cache that cannot hit. The engine states the fact; what to do about it is
    // docs/cache-sizing.md's business, not a knob the engine should editorialize about.
    if (im.info.cache_mb > 0 && im.info.cache_cycle_mb > 0 && im.info.cache_mb < im.info.cache_cycle_mb) {
        std::fprintf(stderr,
                     "bmoe: WARNING expert cache %d MiB is below this model's worst-case token cycle of %d MiB "
                     "at top-k %d — no entry can survive to the next token, so expect a hit rate near zero.\n",
                     im.info.cache_mb, im.info.cache_cycle_mb, im.info.n_expert_used);
    }

    im.load_seconds = secs(t_load0, clock_t_::now());
    if (load_cancel_requested()) return fail("");
    im.opening.store(false, std::memory_order_relaxed); // from here on only cancel() stops a decode
    load_progress_set(LoadStep::Finish, 1.0f);
    return self;
}

RunResult Session::generate(const GenerateRequest & req,
                            const std::function<void(const TokenMetrics &)> & on_token,
                            IMetricsSink * sink) {
    Impl & im = *impl_;
    const MoeStreamConfig & moe = im.cfg.moe;
    llama_context * ctx = im.ctx.get();
    im.take_budget_request(); // a growing cache's request from while nothing ran
    im.take_core_request();   // Auto cores' request from while nothing ran
    im.sync_threadpools();    // compute threads that live across graphs (new thread counts or cores take effect)

    // Before anything is written about what this run did, say what it was.
    if (sink && !im.info_sent) {
        sink->on_run_info(im.info);
        im.info_sent = true;
    }

    // Fresh cancel latch for this generation; a stale request from a prior aborted call must
    // not carry over. (cancel() sets it; the abort callback reads it.)
    im.cancel_requested.store(false, std::memory_order_relaxed);
    // The caller's own stop flag is read with the latch for this call only (the abort callback outlives it).
    im.caller_stop.store(req.stop_flag, std::memory_order_relaxed);
    struct CallerStopGuard {
        Impl & im;
        ~CallerStopGuard() { im.caller_stop.store(nullptr, std::memory_order_relaxed); }
    } caller_stop_guard{im};

    // A kept decide() prefix is worth its RAM only while decisions follow one another. Back in a
    // conversation it would sit, until close, in the memory the expert cache lives in, so it goes
    // now; the next decide() builds a fresh one.
    im.decide_cache.reset();
    im.decide_cache_chosen = false;

    RunResult res;
    auto fail = [&](std::string msg) {
        res.ok = false;
        res.error = std::move(msg);
        return res;
    };

    // Stateless chat mode (patch 0004): the whole conversation arrives as OpenAI-format JSON each time.
    const bool stateless = !req.chat_messages_json.empty();
    if (stateless && !im.chat_on) return fail("chat API requests need chat mode (a model with a chat template)");
    if (stateless && !req.images.empty()) return fail("images are not supported on the chat API path");

    // Per-request sampling (patch 0004). `smpl_use` is what the decode loop draws from: the session's own
    // chain by default, a request-scoped one when overridden (freed on every exit path), or null = greedy.
    std::unique_ptr<llama_sampler, void (*)(llama_sampler *)> smpl_req(nullptr, llama_sampler_free);
    llama_sampler * smpl_use = im.smpl;
    if (req.sampling_override) {
        smpl_req.reset(build_sampler_chain(req.sampling, im.n_vocab, im.cfg.n_ctx, /*allow_penalties*/ !im.cfg.spec.enabled()));
        smpl_use = smpl_req.get(); // null = plain greedy argmax
    }

    // Tool-call grammar (app chat path only). It wraps smpl_use (or argmax) and, while active, is the ONLY thing the
    // loop draws tokens from, drafts included, so the grammar sees every emitted token in order. Skipped when the turn
    // may reason first: a trigger word mentioned inside a reasoning span would switch the grammar on there.
    std::unique_ptr<detail::ToolGrammarSampler> tool_gs;
    if (!stateless && !req.tool_grammar.empty()) {
        if (req.think || im.think_ctl == ThinkControl::None) {
            std::fprintf(stderr, "bmoe: tool-call grammar skipped (reasoning turn)\n");
        } else {
            tool_gs = std::make_unique<detail::ToolGrammarSampler>(im.vocab, req.tool_grammar,
                                                                   req.tool_grammar_trigger, smpl_use);
            if (!tool_gs->active()) tool_gs.reset();
        }
    }
    // Once the model has started a tool call (the trigger word, e.g. "<tool_call>", is in the output), the rest of the
    // turn is drawn greedily: the call's name and JSON are taken as the model's most likely tokens instead of being
    // sampled at the chat's temperature. Text before the call keeps the user's sampling. Set where tokens are emitted.
    const std::string & call_word = req.tool_grammar_trigger;
    bool in_call = false;
    // The next token after logits row `row` (-1 = last), by whichever sampler this turn uses.
    auto draw = [&](int32_t row) -> llama_token {
        if (tool_gs) return tool_gs->sample(llama_get_logits_ith(ctx, row), /*greedy*/ in_call);
        return (smpl_use && !in_call) ? llama_sampler_sample(smpl_use, ctx, row) : argmax(llama_get_logits_ith(ctx, row), im.n_vocab);
    };
    // Drafts are verified by drawing the target's token (rather than comparing argmax) whenever the turn does not
    // draw greedily: a sampling chain (temperature > 0) or the tool grammar. See the accept loop.
    const bool verify_by_draw = tool_gs != nullptr || smpl_use != nullptr;

    const bool image_turn = !req.images.empty();
#ifdef BMOE_HAVE_MTMD
    // A projector loaded for this turn is freed on every exit path of the turn.
    struct ProjectorRelease {
        Impl & im;
        bool armed = false;
        ~ProjectorRelease() { if (armed) im.mtmd.reset(); }
    } projector_release{im};
#endif
    if (image_turn) {
#ifdef BMOE_HAVE_MTMD
        if (!im.mtmd && !im.mmproj_path.empty()) {
            im.mmproj_params.n_threads = im.cfg.n_threads;
            im.mtmd.reset(mtmd_init_from_file(im.mmproj_path.c_str(), im.model.get(), im.mmproj_params));
            if (!im.mtmd) return fail("failed to load the vision projector (mmproj): " + im.mmproj_path);
            projector_release.armed = true;
            if (!mtmd_support_vision(im.mtmd.get())) return fail("the mmproj has no vision encoder");
        }
        if (!im.mtmd) return fail("this session was opened without a vision projector (mmproj)");
        if (!im.chat_on) return fail("images need chat mode");
        for (const ImageRGB & img : req.images) {
            if (img.width <= 0 || img.height <= 0 ||
                img.rgb.size() != (size_t) img.width * (size_t) img.height * 3u)
                return fail("an attached image has invalid pixel data");
        }
#else
        return fail("this build has no multimodal support");
#endif
    }
    if (im.kv_has_media || image_turn) {
        im.clear_memory(ctx);
        if (im.ctx_dft) llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
        im.forget_kv_tokens();
        im.kv_has_media = false;
    }

    // clear_kv = "new chat": drop the engine-held conversation; the app replays it (system prompt and
    // history) with this request - after an edit, a regenerate, a chat switch or a reload. Otherwise
    // this turn continues the conversation, reusing the KV prefix already decoded from earlier turns.
    //
    // The KV itself is kept when it can be described (chat mode, kv_tokens tracks it exactly): the
    // replayed conversation is rendered and tokenized like any other turn, and the prefix reuse below
    // keeps exactly the tokens it shares with what the context holds - token for token, so a different
    // chat shares at most its system prompt - and prefills the rest, as the stateless API path does.
    // An edit of the last message or a regenerate then prefills only the end of the conversation (on a
    // recurrent or sliding-window model from the newest context checkpoint before the change). Without
    // a tracked prefix (raw prompts, a decide() that overwrote the context, nothing yet) it is cleared.
    bool replay_keeps_kv = false;
    if (stateless) {
        // The KV is deliberately kept (prefix reuse below). The engine-held chat_history belongs to the
        // app's own conversation protocol and is meaningless to this request, so drop it.
        im.chat_history.clear();
    } else if (req.clear_kv) {
        replay_keeps_kv = im.chat_on && !im.kv_tokens.empty();
        if (!replay_keeps_kv) {
            im.clear_memory(ctx);
            // The draft context tracks the target's positions and must be dropped with it, or the first
            // draft of the new conversation is conditioned on the previous one. (When the KV is kept, the
            // prefix reuse below rewinds the draft context to the same point as the target.)
            if (im.ctx_dft) llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
            im.forget_kv_tokens();
        }
        im.chat_history.clear();
        // A new chat resets the sampler RNG, so a fixed seed reproduces the same transcript from a
        // fresh conversation. A continued turn (clear_kv=false) keeps the stream going, matching the
        // KV it decodes against.
        if (im.smpl) llama_sampler_reset(im.smpl);
    }

    // Format the prompt. With chat on, render the model's OWN chat template (real Jinja) over the
    // WHOLE conversation so far, and set up reasoning parsing so a thinking model's internal
    // reasoning is stripped from the shown answer. req.think drives enable_thinking, per prompt.
    std::string prompt = req.prompt;
    bool chat_on = im.chat_on;
    bool history_pushed = false;   // did we append this turn's user message to chat_history?
    bool prefilled_answer = false; // closed the reasoning span in the prompt, so skip reasoning parse
    common_chat_parser_params parse_params;
    // The template's own message delimiters (llama.cpp reads them off the template): where each user
    // message starts, so the prefill stops there for a checkpoint (upstream #603). Empty without them.
    common_chat_msg_delimiters message_delimiters;
    const size_t history_base = im.chat_history.size();
    if (stateless) {
        try {
            std::vector<common_chat_msg> msgs =
                common_chat_msgs_parse_oaicompat(common_json::parse(req.chat_messages_json));
            const bool have_tools = !req.chat_tools_json.empty();
            common_chat_templates_inputs inputs;
            // With tools the "closed reasoning span" prefill cannot be used: a prefilled turn is not run
            // through the parser, and the parser is what finds the tool calls. Such a model then reasons
            // despite think=false; the reasoning is still split out of the answer.
            prefilled_answer = detail::build_turn_inputs(inputs, std::move(msgs), req.think,
                                                         have_tools ? ThinkControl::Template : im.think_ctl);
            if (req.think && !req.reasoning_effort.empty()) {
                inputs.chat_template_kwargs["reasoning_effort"] = "\"" + req.reasoning_effort + "\"";
            }
            if (have_tools) inputs.tools = common_chat_tools_parse_oaicompat(common_json::parse(req.chat_tools_json));
            if (!req.chat_tool_choice.empty())
                inputs.tool_choice = common_chat_tool_choice_parse_oaicompat(common_json(req.chat_tool_choice), inputs.tools);
            inputs.parallel_tool_calls = true;
            common_chat_params cp = common_chat_templates_apply(im.chat_tmpls.get(), inputs);
            prompt = cp.prompt.str();
            parse_params = detail::build_parse_params(cp, im.vocab);
            message_delimiters = cp.message_delimiters;
        } catch (const std::exception & e) {
            // No raw-prompt fallback here: there is no single "prompt" to fall back to.
            return fail(std::string("chat request could not be rendered with this model's template: ") + e.what());
        }
    } else if (chat_on) {
        try {
            if (req.clear_kv) {
                if (!req.system_prompt.empty()) {
                    common_chat_msg sys_msg;
                    sys_msg.role = "system";
                    sys_msg.content = req.system_prompt;
                    im.chat_history.push_back(sys_msg);
                }
                for (const ChatTurn & t : req.history) {
                    if (t.content.empty()) continue;
                    common_chat_msg m;
                    m.role = (t.role == "assistant" || t.role == "system") ? t.role : "user";
                    m.content = t.content;
                    im.chat_history.push_back(m);
                }
            }
            common_chat_msg user_msg;
            user_msg.role = "user";
            user_msg.content = req.prompt;
#ifdef BMOE_HAVE_MTMD
            if (image_turn) {
                std::string markers;
                for (size_t k = 0; k < req.images.size(); ++k) markers += std::string(mtmd_default_marker()) + "\n";
                user_msg.content = markers + req.prompt;
            }
#endif
            im.chat_history.push_back(user_msg);
            history_pushed = true;

            // The full conversation, not just this turn. The reasoning span and the turn header a
            // prefilled turn resumes after are rendered by llama.cpp's own handler for this
            // template, so no marker for any family is spelled out here. See thinking_control.h.
            common_chat_templates_inputs inputs;
            prefilled_answer = detail::build_turn_inputs(inputs, im.chat_history, req.think, im.think_ctl);
            if (req.think && !req.reasoning_effort.empty()) {
                inputs.chat_template_kwargs["reasoning_effort"] = "\"" + req.reasoning_effort + "\"";
            }

            common_chat_params cp = common_chat_templates_apply(im.chat_tmpls.get(), inputs);
            prompt = cp.prompt.str();
            parse_params = detail::build_parse_params(cp, im.vocab);
            message_delimiters = cp.message_delimiters;
        } catch (const std::exception & e) {
            std::fprintf(stderr, "bmoe: chat template apply failed (%s); using raw prompt\n", e.what());
            im.chat_history.resize(history_base);
            history_pushed = false;
            chat_on = false;
            // A raw prompt is not diffed against the KV, so a context kept for the replay must go now.
            if (replay_keeps_kv) {
                im.clear_memory(ctx);
                if (im.ctx_dft) llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
                im.forget_kv_tokens();
                replay_keeps_kv = false;
            }
        }
    }

    std::vector<llama_token> tokens(prompt.size() + 8);
    int n_prompt = llama_tokenize(im.vocab, prompt.c_str(), (int) prompt.size(), tokens.data(), (int) tokens.size(),
                                  /*add_special*/ true, /*parse_special*/ true);
    if (n_prompt < 0) {
        tokens.resize(-n_prompt);
        n_prompt = llama_tokenize(im.vocab, prompt.c_str(), (int) prompt.size(), tokens.data(), (int) tokens.size(),
                                  true, true);
    }
    auto fail_undo = [&](std::string msg) {
        if (history_pushed) {
            im.chat_history.pop_back();
            history_pushed = false;
        }
        return fail(std::move(msg));
    };
    if (n_prompt < 1) return fail_undo("empty prompt after tokenization");
    std::vector<size_t> user_starts; // token indices where a user message starts, ascending
    if (chat_on && !message_delimiters.delimiters.empty()) {
        message_delimiters.tokenize(im.vocab);
        const llama_tokens rendered(tokens.begin(), tokens.begin() + n_prompt);
        for (const common_chat_msg_span & sp : message_delimiters.split(rendered).spans)
            if (sp.role == COMMON_CHAT_ROLE_USER) user_starts.push_back(sp.pos);
    }
    tokens.resize(n_prompt);

    int n_prompt_eff = n_prompt;
    llama_pos n_pos_img = 0;
#ifdef BMOE_HAVE_MTMD
    mtmd::input_chunks_ptr img_chunks(mtmd_input_chunks_init());
    if (image_turn) {
        std::vector<mtmd::bitmap_ptr> bitmaps;
        std::vector<const mtmd_bitmap *> bitmap_ptrs;
        for (const ImageRGB & img : req.images) {
            // mtmd_bitmap_init copies width*height*3 bytes without looking at the buffer's real length, so a
            // mismatch would read past the end of the buffer. Refuse it here with a readable message instead.
            const size_t expect = (size_t) std::max(img.width, 0) * (size_t) std::max(img.height, 0) * 3u;
            if (img.width <= 0 || img.height <= 0 || img.rgb.size() != expect)
                return fail_undo("invalid image buffer: " + std::to_string(img.width) + "x" + std::to_string(img.height) +
                                 " needs " + std::to_string(expect) + " bytes, got " + std::to_string(img.rgb.size()));
            bitmaps.emplace_back(mtmd_bitmap_init((uint32_t) img.width, (uint32_t) img.height, img.rgb.data()));
            if (!bitmaps.back()) return fail_undo("could not wrap an image for the vision encoder");
            bitmap_ptrs.push_back(bitmaps.back().get());
        }
        // mtmd needs exactly one media marker per image in the text. The marker is put into the user message
        // before the chat template is applied, but a template that renders the content its own way, or the
        // raw-prompt fallback (no template / template error), can leave the text without it, and mtmd then
        // refuses the turn ("number of media markers in text (0) does not match number of bitmaps (1)").
        // Count what actually arrived and repair the text instead of failing the turn.
        {
            const std::string marker = mtmd_default_marker();
            size_t present = 0;
            for (size_t at = prompt.find(marker); at != std::string::npos; at = prompt.find(marker, at + marker.size()))
                ++present;
            if (present < bitmap_ptrs.size()) {
                std::string missing;
                for (size_t k = present; k < bitmap_ptrs.size(); ++k) missing += marker + "\n";
                // Best place: right in front of the user's own words, so the image sits inside the user turn.
                size_t where = req.prompt.empty() ? std::string::npos : prompt.rfind(req.prompt);
                if (where == std::string::npos) where = 0;
                prompt.insert(where, missing);
                std::fprintf(stderr, "bmoe: media marker missing from the rendered prompt (chat_on=%d, found %zu of %zu); inserted\n",
                             chat_on ? 1 : 0, present, bitmap_ptrs.size());
            }
        }
        // Value-initialise: this mtmd version reads the text by (pointer, text_len), not as a NUL-terminated
        // string. Leaving text_len unset made it garbage from the stack: 0 -> "media markers in text (0)",
        // huge -> std::bad_alloc, in between -> a crash inside memcpy in the tokenizer's constructor.
        mtmd_input_text itext{};
        itext.text = prompt.c_str();
        itext.text_len = prompt.size();
        itext.add_special = true;
        itext.parse_special = true;
        MtmdErrorCapture mtmd_err;
        mtmd_log_set(mtmd_capture_log, &mtmd_err);
        const int32_t trc = mtmd_tokenize(im.mtmd.get(), img_chunks.get(), &itext, bitmap_ptrs.data(), bitmap_ptrs.size());
        mtmd_log_set(nullptr, nullptr);  // back to mtmd's default logger
        if (trc != 0) {
            if (trc == 1) return fail_undo("image count does not match the media markers in the prompt");
            std::string msg = "image preprocessing failed in the vision encoder (mtmd code " + std::to_string(trc) + ")";
            if (!mtmd_err.last_error.empty()) msg += ": " + mtmd_err.last_error;
            msg += " [images:";
            for (const ImageRGB & img : req.images) msg += " " + std::to_string(img.width) + "x" + std::to_string(img.height);
            const long avail = mem_available_mib();
            if (avail >= 0) msg += "; free RAM " + std::to_string(avail) + " MiB";
            msg += "; " + process_memory_summary();
            msg += "]";
            return fail_undo(msg);
        }
        n_prompt_eff = (int) mtmd_helper_get_n_tokens(img_chunks.get());
        n_pos_img = mtmd_helper_get_n_pos(img_chunks.get());
    }
#endif
    int n_predict = req.n_predict;
    if (n_predict <= 0) n_predict = im.cfg.n_ctx - n_prompt_eff - 8;
    // API clients ask for max_tokens far beyond what is left (Claude Code sends 32000+): cap it to the room.
    else if (stateless && n_prompt_eff + n_predict + 8 > im.cfg.n_ctx) n_predict = im.cfg.n_ctx - n_prompt_eff - 8;
    if (n_predict < 1 || n_prompt_eff + n_predict + 8 > im.cfg.n_ctx)
        return fail_undo("prompt + n_predict exceeds the session n_ctx (" + std::to_string(im.cfg.n_ctx) +
                         "); open the session with a larger n_ctx");

    // The text to surface: with chat on, parse the raw output so a reasoning model's internal
    // thinking is separated from the answer. The answer is shown inline; the reasoning is handed to
    // the UI as a distinct thinking block rather than dropped, so a Thinking-on run does not sit on a
    // blank screen while the model reasons. Generation always uses the raw tokens.
    struct ShownView {
        std::string content;   // the answer, reasoning stripped
        std::string reasoning; // the thinking span, empty unless the parser split one out
    };
    auto shown_view = [&](const common_chat_input & in, bool partial) -> ShownView {
        const std::string & raw = in.text;
        if (!chat_on) return {raw, ""};
        // A prefilled turn resumes mid-answer: the reasoning span and the turn header the parser
        // anchors on are already in the prompt, not in the stream, so there is nothing to strip —
        // the raw stream already IS the answer. (If a model reasons anyway despite the closed span,
        // that reasoning surfaces verbatim rather than being cut out here. Hiding it would only
        // disguise a model this mechanism does not work on; the honest report is ThinkControl::None.)
        if (prefilled_answer) return {raw, ""};
        try {
            common_chat_msg msg = common_chat_parse(in, partial, parse_params);
            int spans = 0;
            // An answer that so far is only (the start of) empty spans shows as nothing: text sent to
            // the app cannot be taken back, and a retried turn would then never stream.
            if (partial && detail::only_empty_think(msg.content, spans)) msg.content.clear();
            return {detail::strip_empty_think(msg.content), msg.reasoning_content};
        } catch (const std::exception & e) {
            detail::warn_parse_failed_once(e.what());
            int spans = 0;
            if (partial && detail::only_empty_think(raw, spans)) return {"", ""};
            return {detail::strip_empty_think(raw), ""};
        }
    };

    // Reuse the KV prefix already decoded from earlier turns (chat mode only): find how many
    // leading tokens still match the cache, drop the divergent tail, and prefill only the suffix.
    // Keeping at least one token to decode means a turn is never a no-op. clear_kv leaves
    // kv_tokens empty, so n_common = 0 and this reduces to a full prefill — the one-shot path the
    // byte-identity gates exercise stays unchanged.
    size_t n_common = 0;
    int kv_reuse = KV_REUSE_NONE; // reported in RunSummary::kv_reuse
    int kv_diverge = -1;          // reported in RunSummary::kv_diverge
    if (chat_on && !im.kv_tokens.empty()) {
        const size_t max_common = tokens.size() > 0 ? tokens.size() - 1 : 0;
        while (n_common < im.kv_tokens.size() && n_common < max_common && im.kv_tokens[n_common] == tokens[n_common])
            ++n_common;
        kv_diverge = (int) n_common;
        if (n_common < im.kv_tokens.size()) {
            // A recurrent state (Qwen3.5/3.6) or a sliding window (Gemma) can refuse a partial removal.
            // Then the newest context checkpoint before the divergence stands in for the cut, and only a
            // context with none starts again with a full re-prefill.
            if (llama_memory_seq_rm(llama_get_memory(ctx), 0, (llama_pos) n_common, -1) && im.kv_prefix_intact(n_common)) {
                im.kv_tokens.resize(n_common);
                im.checkpoints.drop_after((int64_t) n_common);
                kv_reuse = KV_REUSE_PARTIAL;
            } else {
                const size_t want = n_common;
                n_common = im.keep_kv_prefix(n_common);
                kv_reuse = n_common > 0 ? KV_REUSE_CHECKPOINT : KV_REUSE_REFUSED;
                if (n_common > 0)
                    std::fprintf(stderr, "bmoe: context checkpoint restored: %zu of %zu tokens kept\n", n_common, want);
            }
        } else {
            kv_reuse = KV_REUSE_FULL;
        }
        // The draft context mirrors the target's positions, so it has to be rewound to the SAME
        // point — including when n_common did not move, since the previous turn left it holding
        // everything it generated. Miss this and the first prefill batch of the turn starts at a
        // position the draft context already has, which llama.cpp rejects outright: the second
        // message of a conversation fails while the first always works.
        if (im.ctx_dft && !llama_memory_seq_rm(llama_get_memory(im.ctx_dft.get()), 0, (llama_pos) n_common, -1))
            llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
    }

    // Where a rollback leaves the KV. Normally the state before this turn (n_common). A stateless chat
    // turn that was cancelled AFTER its prefill keeps the prompt (set right after the prefill below): the
    // prompt is exactly what a client's retry will send again, and re-prefilling it is the expensive part.
    size_t rollback_keep = n_common;

    // Roll this turn back to the state before it started: drop the KV added this turn, forget the
    // tokens we fed, and un-append the user message. Used on cancel so prior turns stay usable.
    auto rollback_turn = [&]() {
        if (chat_on) {
            // A memory that refuses the cut goes back to the newest checkpoint at or before it.
            rollback_keep = im.keep_kv_prefix(rollback_keep);
            if (history_pushed) {
                im.chat_history.pop_back();
                history_pushed = false;
            }
        } else {
            im.clear_memory(ctx);
        }
        // Whatever the target rolled back to, the draft context follows: a cancelled turn that left
        // the two at different positions would fail the NEXT turn, not this one.
        if (im.ctx_dft) {
            const llama_pos keep = chat_on ? (llama_pos) rollback_keep : 0;
            if (!llama_memory_seq_rm(llama_get_memory(im.ctx_dft.get()), 0, keep, -1))
                llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
        }
    };

    // Route trace: frame one decode's rows, then hand them to the sink once it has returned —
    // never from inside the callback, which runs on a compute thread mid-graph. `base_pos` is
    // the context position of the batch's first token, so prefill rows carry real step numbers.
    // The frame the I/O rows are stamped with at flush; the other traces carry their own.
    int trace_phase = 0, trace_step = 0;
    auto trace_begin = [&](int base_pos, int n_tokens, int phase) {
        // Not a trace concern, but the same per-decode frame: the drop policy is decode-only
        // unless armed for prefill, so it has to be told which phase this batch is.
        im.hook->set_batch_phase(phase);
        if (im.route_trace) im.hook->begin_trace_batch(base_pos, n_tokens, phase, im.turn);
        // A node is computed once for the whole batch, not per token, so a prefill chunk's graph is
        // attributed to its last position rather than pretending to split across the chunk.
        if (im.compute_trace) im.hook->begin_compute_batch(base_pos + n_tokens - 1, phase, im.turn);
        trace_phase = phase;
        trace_step = base_pos + n_tokens - 1;
    };
    auto trace_flush = [&]() {
        // Close the compute trace's dangling interval FIRST: at layer granularity the "post" row
        // is charged the wall since the last boundary, and everything trace_flush does before the
        // close would be billed to the LM head.
        if (im.compute_trace) im.hook->end_compute_batch();
        if (im.route_trace) {
            im.hook->end_trace_batch();
            std::vector<RouteTraceRow> & rows = im.hook->trace_rows();
            if (!rows.empty()) im.route_trace->on_rows(rows.data(), rows.size());
            rows.clear();
        }
        if (im.compute_trace) {
            std::vector<ComputeTraceRow> & rows = im.hook->compute_rows();
            if (!rows.empty()) im.compute_trace->on_rows(rows.data(), rows.size());
            rows.clear();
        }
        if (im.io_trace) {
            // The reads carry no frame of their own — a lane does not know which token it serves —
            // so stamp them with the decode they were drained after.
            im.source.take_io_trace_rows(im.io_rows_scratch);
            for (IoTraceRow & r : im.io_rows_scratch) {
                r.turn = im.turn;
                r.phase = trace_phase;
                r.step = trace_step;
            }
            if (!im.io_rows_scratch.empty()) im.io_trace->on_rows(im.io_rows_scratch.data(), im.io_rows_scratch.size());
            im.io_rows_scratch.clear();
        }
    };

    // ── prefill (chunked by n_batch; positions auto-continue from the reused prefix) ──
    // Prefill attribution (#173): the cumulative counters are pinned before the prompt chunks so
    // their deltas across prefill carry the same wall-additive terms the decode phase reports.
    // The session layer already holds everything needed; the streamer is untouched.
    PrefillTally prefill_tally;
    prefill_tally.begin(moe.enabled, im.source);
    const auto t_prefill0 = clock_t_::now();
    // Two predicates, deliberately distinct. spec_on is "the verify loop runs" — a wide batch, an
    // accept pass, a rollback — and both sources need all of it. mtp_on is "the draft comes from the
    // head", which is the only thing that needs the second context and llama.cpp's `common`
    // speculative driver. Conflating them is what would make the n-gram source pay for a draft
    // context it never uses.
    const bool spec_on = im.cfg.spec.enabled() && !image_turn;
    const bool mtp_on = im.mtp != nullptr && !image_turn;
#ifdef BMOE_HAVE_MTMD
    if (image_turn) {
        im.kv_has_media = true;
        trace_begin(0, n_prompt_eff, /*phase*/ 0);
        llama_pos new_n_past = 0;
        const int32_t erc = mtmd_helper_eval_chunks(im.mtmd.get(), ctx, img_chunks.get(), 0, 0,
                                                    im.cfg.n_batch, true, &new_n_past);
        if (erc != 0) {
            if (im.cancelled()) {
                rollback_turn();
                res.ok = true;
                res.cancelled = true;
                return res;
            }
            if (im.source.fatal()) return fail("expert stream I/O failed during prefill");
            return fail("image prefill failed");
        }
        trace_flush();
        n_pos_img = new_n_past;
    }
#endif
    const int n_prompt_text_end = image_turn ? 0 : n_prompt;
    // With a prefill device the prompt goes in one ubatch per decode, so each graph's width is one we
    // chose and can place: wide pieces on the device, a narrow tail on the CPU. Left to llama_decode,
    // a batch would be split into ubatches whose last one could be one token wide — the shape of the
    // decode graph that follows, which llama.cpp would then reuse without re-scheduling it.
    const int pf_step = im.prefill ? prefill_piece(im.cfg) : im.cfg.n_batch;
    Impl::PlacementGuard placement_guard{im};
    int prefill_device_tokens = 0;
    const uint64_t arena_read0 = im.prefill ? im.prefill->arena_read_bytes() : 0;
    const double arena_stall0 = im.prefill ? im.prefill->arena_stall_seconds() : 0.0;
    const long long device_nodes0 = im.hook->device_nodes();
    const int ckpt_turn = ++im.checkpoint_turn;
    const detail::ContextCheckpoints::Stops ckpt_stops{&user_starts, n_prompt, pf_step, (int) llama_n_ubatch(ctx),
                                                       /*device*/ im.prefill != nullptr};
    for (int i = (int) n_common, chunk = 0; i < n_prompt_text_end; i += chunk) {
        chunk = std::min(pf_step, n_prompt - i);
        // A piece stops where a checkpoint is due (a user message's start, the prompt's last tokens,
        // as llama.cpp's server places them, upstream #603); the checkpoint is taken at the start of
        // the piece, before it is decoded.
        if (chat_on && !image_turn) {
            chunk = (int) (im.checkpoints.next_stop(ckpt_stops, i, chunk) - i);
            if (i > (int) n_common && im.checkpoints.wanted_at(ckpt_stops, i, chunk))
                im.checkpoints.create(im.checkpoint_contexts(), i, ckpt_turn,
                                      !user_starts.empty() && (size_t) i == user_starts.front());
        }
        if (im.prefill) {
            const bool on_dev = chunk >= im.cfg.prefill.min_tokens;
            im.place_prefill(on_dev);
            if (on_dev) prefill_device_tokens += chunk;
        }
        llama_batch pf;
        if (mtp_on) {
            // Positions are absolute here — the prompt token at index i sits at position i, reused
            // prefix included — which is exactly what llama_batch_get_one would have inferred.
            batch_fill(im.mtp_batch, tokens.data() + i, chunk, /*pos0*/ i, /*all_logits*/ false);
            pf = im.mtp_batch;
        } else {
            pf = llama_batch_get_one(tokens.data() + i, chunk);
        }
        trace_begin(i, chunk, /*phase*/ 0);
        if (im.decode_placed(ctx, pf) != 0) {
            if (im.cancelled()) {
                rollback_turn();
                res.ok = true;
                res.cancelled = true;
                return res;
            }
            if (im.source.fatal()) return fail("expert stream I/O failed during prefill");
            return fail("prefill decode failed");
        }
        trace_flush();
        // The draft context has to walk the prompt too: its KV must reach the last prompt position
        // or the first draft is made from a hidden state that never saw the prompt.
        if (mtp_on) {
            // The draft context is a host context. Its graph must never be built or scheduled while
            // the target's weights are rebound to the device, and with the arena hooked in, the router
            // callback it shares with the target would take the device-graph branch and skip the host
            // streamer for the MTP head's experts. place() is idempotent and the next chunk (or the
            // line after the loop) places again, so this costs three stores per tensor.
            im.place_prefill(false);
            if (!common_speculative_process(im.mtp.get(), to_common_batch(pf)))
                return fail("MTP draft context failed to process the prefill batch");
        }
    }
    im.place_prefill(false); // decode reads the host bindings
    const long long prefill_device_nodes = im.hook->device_nodes() - device_nodes0;
    // The suffix is now in the KV; record it so the next turn can diff against it.
    if (chat_on && !image_turn)
        for (int i = (int) n_common; i < n_prompt; ++i)
            im.kv_tokens.push_back(tokens[i]);
    // The end of this prompt is where the next request most often diverges: an edit or a regenerate
    // of the answer, a template that renders the answer back without its thinking, an API client
    // that resends the answer as text.
    if (chat_on && !image_turn && im.checkpoints.create(im.checkpoint_contexts(), n_prompt, ckpt_turn) &&
        !im.checkpoint_size_logged) {
        im.checkpoint_size_logged = true;
        std::fprintf(stderr, "bmoe: context checkpoints: %.1f MiB each, up to %d kept\n",
                     (double) im.checkpoints.bytes() / (double) im.checkpoints.count() / (1024.0 * 1024.0),
                     im.cfg.ctx_checkpoints);
    }
    // Prefill is done: a cancel from here on keeps the prompt. Not with an MTP draft context: its own KV is not
    // guaranteed to cover the whole prompt at this point, so a cancelled turn rolls back to the old state instead.
    if (stateless && !im.ctx_dft) rollback_keep = (size_t) n_prompt;
    // Announced only once the prompt is in both contexts: begin() checks how far the draft context
    // has actually got, so calling it before prefill would warn about a gap that is about to close.
    if (mtp_on) common_speculative_begin(im.mtp.get(), /*seq_id*/ 0, tokens);
    const double prefill_seconds = secs(t_prefill0, clock_t_::now());
    // Prefill attribution, closed here (the begin() snapshot sits above the chunk loop): deltas
    // of the cumulative counters across the prompt, the quantities the decode phase reports per
    // token. Read with the same rules: io is summed lane busy time under overlap, stall is the
    // union of stalled intervals, cpu is whole-process (upper bound on compute-thread time).
    prefill_tally.end(moe.enabled, im.source);
    const float * logits = llama_get_logits_ith(ctx, -1);

    // ── greedy generation ──
    res.ok = true;
    std::string gen;
    // `gen` with the id of each token it came from, the input the template's parser reads: its special
    // markers are matched by id (chat_parse.h). Kept in step with `gen`.
    common_chat_input gen_in;
    int n_gen = 0;
    double gen_seconds = 0.0;

    // Baseline seeded from prefill's closing sample: the summary reports the generation phase
    // only, from real per-token deltas (prefill routes near the whole bank, so folding it into a
    // per-token average would badly inflate the flash-I/O figure). Nothing runs between the two
    // phases, so end()'s snapshot IS the decode baseline — one reading of the counters at the
    // boundary instead of two that could drift apart. In a warm session these counters carry the
    // prior prompts' totals; the deltas make each prompt self-relative.
    GenTally tally;
    tally.overlap = moe.overlap;
    if (moe.enabled) {
        const IExpertSource::Stats & st0 = prefill_tally.post;
        tally.prev_bytes = (long long) st0.read_bytes;
        tally.prev_io_s = st0.read_seconds;
        tally.prev_mgmt_s = st0.mgmt_seconds;
        tally.prev_stall_s = st0.stall_seconds;
        tally.prev_drain_s = st0.drain_wait_seconds;
        tally.prev_adopt_s = st0.adopt_wait_seconds;
    }
    const IExpertSource::Stats st_spec0 = moe.enabled ? im.source.stats() : IExpertSource::Stats{};
    long long prev_spec_bytes = (long long) st_spec0.spec_read_bytes;
    long long prev_spec_experts = st_spec0.spec_experts;
    long long prev_spec_useful = st_spec0.spec_useful;
    // Taken after prefill, so the drop counters describe generation — the phase the policy is armed
    // for and the one the tok/s number is about.
    const long long prev_routed = im.hook->experts_routed();
    const long long prev_dropped = im.hook->experts_dropped();
    const long long prev_reranked = im.hook->experts_reranked();
    const long long prev_substituted = im.hook->experts_substituted();
    // Per-token cursors for the hook's own eval-thread meters (route-ahead issue + watchdog): the
    // hook accumulates for the session, the rows want this token's share.
    long long prev_ra_issue_ns = im.hook->route_ahead_issue_ns();
    long long prev_ra_wd_ns = im.hook->route_ahead_wd_ns();

    // The decode bracket below measures llama_decode and nothing else, which is what makes
    // compute_ms a clean residual — but it also means everything BETWEEN two decodes (sampling,
    // detokenization, rendering, the sinks) is charged to nobody and disappears from tok/s. Mark
    // where the last decode ended so each token can report the gap it actually waited through.
    auto loop_mark = clock_t_::now();
    double loop_overhead_s = 0.0;

    // Absolute position the next decoded token occupies. Prefill left the context filled up to
    // n_prompt-1; without speculation this simply tracks n_prompt + n_gen, but a verify decode
    // advances it by a whole accepted group, so it is carried explicitly.
    llama_pos n_past = image_turn ? n_pos_img : (llama_pos) n_prompt;
    // The token sequence the draft source conditions on: the prompt plus everything confirmed since.
    // Only built when speculating — the plain path has no use for it. The head reads it as the
    // sequence to seed from; the n-gram source searches it, and it IS the whole corpus.
    std::vector<llama_token> mtp_ctx;
    if (spec_on) mtp_ctx = tokens;
    std::vector<llama_token> verify_toks; // [confirmed token, drafts...] for the verify batch
    std::vector<llama_token> confirmed;   // what one decode confirmed, in order
    // Tokens the LAST decode group left in the KV without handing them to the caller: an accepted end-of-generation
    // token (decoded as a draft, never emitted) or confirmed tokens cut off by n_predict / a stop string.
    std::vector<llama_token> group_surplus;
    const long long mtp0_drafted = im.mtp_drafted;
    const long long mtp0_accepted = im.mtp_accepted;
    const long long mtp0_decodes = im.mtp_decodes;
    const long long mtp0_drafted_steps = im.drafted_steps;
    const double mtp0_draft_s = im.mtp_draft_seconds;
    const uint64_t mtp0_draft_bytes = im.mtp_draft_read_bytes;

    // The token the last decode settled on, not yet in the KV. Greedy stays argmax (byte-identical
    // to the resident reference the gates check); with a sampling chain, draw from the context's
    // last-position logits, which llama_sampler_sample reads at index -1 — the same logits argmax
    // would have read.
    llama_token tok = draw(-1);
    // With the tool grammar, drafts are verified by drawing through it (below), and the draw that rejects a draft IS
    // the next token: it has been accepted into the grammar already and must not be drawn a second time.
    bool have_next = false;
    llama_token next_tok = 0;

    bool stop_hit = false;     // a stateless-chat stop string matched
    std::string stop_seq;
    bool natural_end = false;  // the model ended the turn itself (end-of-generation token)
    double last_compute_s = 0.0; // the last decode's compute time, what the cache brake reads
    bool last_wide = false;      // the last decode verified drafts (1 + k tokens): its compute is not one token's
    // Between two decodes, the only time the budget may move. A stalled token is asked about first,
    // because it is the cheap signal; the residency sample is the expensive one and runs only to
    // confirm it, so a run that never stalls never pays for it.
    // The first decodes of a turn are not asked: pages Android took back while the app sat idle
    // between two turns fault back in once and are fine again, which is no reason to halve the cache
    // for the rest of the session. Pressure that lasts shows on the tokens after them.
    int brake_quiet = 4;
    auto brake_cache = [&]() {
        if (!moe.enabled || !moe.cache_brake || im.source.cache_budget() == 0) return;
        if (brake_quiet > 0) {
            --brake_quiet;
            return;
        }
        // A verify decode runs 1 + k tokens through every layer and routes the experts of all of them, so it is
        // slower than a plain decode by design. Measured against the plain decodes' median it looked like a stall
        // and, with any page of the sample gone, halved the cache with gigabytes free (perf log 2026-11-21: 6000 ->
        // 1371 MiB at 5.4 GB free). It neither enters the reference nor is judged.
        if (last_wide) return;
        const double ref = im.brake.reference();
        if (!im.brake.stalled(last_compute_s)) return;
        const double lost = im.source.cache_lost_frac(/*sample*/ 64);
        // Slow, but not because memory went: the cores, the clock (a hot device halves it), a neighbour. One page of
        // 64 gone is not a memory crisis either — it took a real share of the cache to justify halving it.
        if (lost < kBrakeLostMin) return;
        const size_t budget = im.source.cache_budget();
        const size_t floor = im.source.worst_cycle_bytes(im.n_expert_used);
        const size_t next = CacheBrake::braked(budget, floor);
        if (next >= budget) return;
        im.source.brake_cache_budget(next);
        std::fprintf(stderr,
                     "bmoe: cache brake: a token took %.0f ms of compute against %.0f, and %.0f%% of the cache's "
                     "sampled pages were no longer in RAM; cache %zu -> %zu MiB\n",
                     last_compute_s * 1000.0, ref * 1000.0, lost * 100.0, budget >> 20, next >> 20);
    };
    im.live_mark = clock_t_::now(); // decode time counts from here (the prefill is done)
    while (n_gen < n_predict) {
        if (llama_vocab_is_eog(im.vocab, tok)) {
            natural_end = true;
            break;
        }

        // ── draft ──
        // The source proposes a continuation of `tok`, capped at the caller's remaining budget: a
        // draft accepted past n_predict would be verified, charged for, and then discarded. The cap
        // goes in BEFORE drafting, so no source is ever asked for tokens with nowhere to go.
        int n_draft = 0;
        double draft_s = 0.0;                       // this group's drafting + catch-up (see below)
        const int room = n_predict - n_gen - 1; // tokens still wanted after `tok` itself
        if (spec_on && room > 0) {
            const auto d0 = clock_t_::now();
            const uint64_t db0 = moe.enabled ? im.source.stats().read_bytes : 0;
            im.draft_buf.clear();
            if (mtp_on) {
                common_speculative_draft_params & dp = common_speculative_get_draft_params(im.mtp.get(), /*seq*/ 0);
                dp.drafting = true;
                dp.n_max = std::min(im.cfg.spec.draft_max, room);
                dp.pos0 = n_past; // upstream renamed n_past -> pos0 (#28715); text-only, so the same value
                dp.id_last = tok;
                dp.prompt = &mtp_ctx;
                dp.result = &im.draft_buf;
                common_speculative_draft(im.mtp.get());
                if ((int) im.draft_buf.size() > room) im.draft_buf.resize((size_t) room);
                n_draft = (int) im.draft_buf.size();

                // Drafting WROTE into the draft context's KV at the very positions the catch-up
                // below is about to occupy. Rewind to where the draft started, or the second decode
                // collides with the first (llama.cpp requires a batch to begin strictly after the
                // last stored position). The catch-up is what replaces those rows with ones
                // conditioned on the target's own hidden states instead of the head's guesses.
                if (!llama_memory_seq_rm(llama_get_memory(im.ctx_dft.get()), /*seq*/ 0, n_past, -1))
                    return fail("the MTP draft context does not support rewinding its KV cache");
            } else {
                // The n-gram source reads the text and nothing else: no draft context, no decode, no
                // expert read, so the bytes bracketed around this arm are zero by construction. When
                // it finds no confident match it returns 0 and the step below is an ordinary
                // single-token decode — the property the head does not have, and the reason the
                // floor of this source is the baseline rather than a loss.
                n_draft = ngram_draft(mtp_ctx, tok, std::min(im.cfg.spec.draft_max, room), im.cfg.spec.ngram_min_match,
                                      im.cfg.spec.ngram_max_match, im.draft_buf);
            }
            im.mtp_drafted += n_draft;
            if (n_draft > 0) ++im.drafted_steps;
            draft_s += secs(d0, clock_t_::now());
            if (moe.enabled) im.mtp_draft_read_bytes += im.source.stats().read_bytes - db0;
        }

        // ── verify batch: the confirmed token, then every draft, all asking for logits ──
        //
        // With nothing drafted there is nothing to verify, so the step takes the plain path — one
        // token, one logits row, no rollback. That is not an optimisation of the speculative loop,
        // it IS the loop's floor: a step that drafts nothing must cost exactly what it would have
        // cost with speculation off, or a source that abstains would still be paying for the
        // scaffolding. It applies to the head too, whenever p_min stops it drafting.
        const bool wide = spec_on && n_draft > 0;
        llama_batch step;
        if (spec_on) {
            verify_toks.clear();
            verify_toks.push_back(tok);
            // n_draft, not draft_buf.size(): on the last token of a run there is no room to draft
            // and the buffer still holds the previous step's proposal.
            verify_toks.insert(verify_toks.end(), im.draft_buf.begin(), im.draft_buf.begin() + n_draft);
        }
        if (wide) {
            batch_fill(im.mtp_batch, verify_toks.data(), (int) verify_toks.size(), n_past, /*all_logits*/ true);
            step = im.mtp_batch;
        } else {
            step = llama_batch_get_one(&tok, 1);
        }

        // Bracket ONLY the decode: major faults and CPU-time deltas here decompose this token's
        // compute residual into flash-fault stalls vs. genuine (or throttled) computation.
        const uint64_t f0 = pio::major_faults();
        const double c0 = pio::process_cpu_seconds();
        auto s0 = clock_t_::now();
        const double overhead = secs(loop_mark, s0); // everything since the previous decode returned
        loop_overhead_s += overhead;
        trace_begin(n_past, /*n_tokens*/ 1 + n_draft, /*phase*/ 1);
        int dec = llama_decode(ctx, step);
        auto s1 = clock_t_::now();
        loop_mark = s1; // the next token's overhead is measured from here
        const uint64_t f1 = pio::major_faults();
        const double c1 = pio::process_cpu_seconds();
        if (dec != 0) {
            if (im.cancelled()) {
                res.cancelled = true;
                break;
            }
            if (im.source.fatal()) return fail("expert stream I/O failed during decode");
            return fail("decode failed during generation");
        }
        trace_flush(); // outside the s0..s1 bracket: the trace's own writes must not bill wall_ms
        ++im.mtp_decodes;

        // ── accept ──
        // `tok` was settled before the decode, so it is confirmed unconditionally. Each draft is
        // confirmed only while it matches what the target itself would have produced at that
        // position — no approximation enters here. The batch's arithmetic is still not bit-identical
        // to a single-token pass, so a near-tie can land differently; see docs/mtp.md.
        confirmed.clear();
        confirmed.push_back(tok);
        int n_acc = 0;
        bool eog_hit = false;
        for (int i = 0; i < n_draft; ++i) {
            // Greedy: the target's argmax. Sampling (or the tool grammar): the target's own DRAW at this position;
            // the draft stays while the draw equals it, and the first draw that differs is the next token, so each
            // emitted token is a sample from the target given the tokens before it (see config.cpp).
            const llama_token want = verify_by_draw ? draw(i) : argmax(llama_get_logits_ith(ctx, i), im.n_vocab);
            if (want != im.draft_buf[i]) {
                if (verify_by_draw) {
                    have_next = true;
                    next_tok = want;
                }
                break;
            }
            ++n_acc; // accepted: it is in the KV whether or not the caller gets to see it
            if (llama_vocab_is_eog(im.vocab, want)) {
                eog_hit = true; // end-of-generation is never emitted, here as on the plain path
                break;
            }
            confirmed.push_back(want);
        }
        if (spec_on) {
            im.mtp_accepted += n_acc;

            // Catch the draft context up on the ACCEPTED PREFIX ONLY.
            //
            // The catch-up re-runs the MTP block over the batch so the draft context holds rows
            // conditioned on the target's own hidden states, and accept() below seeds the next draft
            // from the row at index n_acc. Handing it the whole verify batch — the obvious ordering,
            // and the one upstream's own loop uses — computes the rejected tail as well, and that
            // tail is deleted a few statements later: those drafts were wrong and nothing ever reads
            // their rows. Acceptance depends only on the target's logits, which are already in hand
            // by this point, so the tail simply never has to be submitted.
            //
            // Identical state, strictly less work. accept() seeds from row min(n_acc, n_rows-1),
            // which is row n_acc under either batch, and the KV this leaves behind is exactly the
            // range the rollback used to carve out. What it saves is (n_draft - n_acc) positions
            // through the MTP block — and that block routes experts of its own, so on a streamed
            // device the saving is flash reads, not just arithmetic.
            //
            // The n-gram source has no state to catch up: its next draft is read off the token
            // history the emit block appends to, which is already correct by the time it is read.
            if (mtp_on) {
                const auto p0 = clock_t_::now();
                const uint64_t pb0 = moe.enabled ? im.source.stats().read_bytes : 0;
                batch_fill(im.mtp_batch, verify_toks.data(), 1 + n_acc, n_past, /*all_logits*/ false);
                if (!common_speculative_process(im.mtp.get(), to_common_batch(im.mtp_batch)))
                    return fail("MTP draft context failed to process the verify batch");
                draft_s += secs(p0, clock_t_::now());
                if (moe.enabled) im.mtp_draft_read_bytes += im.source.stats().read_bytes - pb0;
            }
            im.mtp_draft_seconds += draft_s;

            // Drop the rejected tail from the target; the bounded-rollback snapshots asked for at
            // context creation are what make this a restore rather than a replay. The draft context
            // needs no rollback of its own — it was never given the tail.
            if (n_acc < n_draft) {
                const llama_pos keep = n_past + 1 + n_acc;
                if (!llama_memory_seq_rm(llama_get_memory(ctx), /*seq*/ 0, keep, -1))
                    return fail("failed to roll back the rejected draft tokens from the KV cache");
            }
            if (mtp_on) common_speculative_accept(im.mtp.get(), /*seq*/ 0, (uint16_t) n_acc);
        }

        // ── emit ──
        // One metrics row per confirmed token, but ONE decode produced them all: its cost goes to
        // the first row and the rest carry zeros (see TokenMetrics::mtp_batch). Splitting the wall
        // evenly would read as several equally-cheap tokens, which is not what happened.
        const double wall = secs(s0, s1);
        gen_seconds += wall;
        const IExpertSource::Stats st = moe.enabled ? im.source.stats() : IExpertSource::Stats{};
        // Route-ahead's eval-thread meters accumulate per DECODE, and one decode can confirm a whole
        // group, so they are read once here and charged to the group's first row like every other
        // group cost. Reading them inside the loop would advance the cursors once per token and
        // credit the second and later rows with a delta of zero for the wrong reason.
        double ra_issue_ms = 0.0, ra_wd_ms = 0.0;
        {
            const long long ri = im.hook->route_ahead_issue_ns(), rw = im.hook->route_ahead_wd_ns();
            ra_issue_ms = (ri - prev_ra_issue_ns) / 1e6;
            ra_wd_ms = (rw - prev_ra_wd_ns) / 1e6;
            prev_ra_issue_ns = ri;
            prev_ra_wd_ns = rw;
        }
        size_t n_emitted_here = 0;
        for (size_t e = 0; e < confirmed.size() && n_gen < n_predict; ++e) {
            const llama_token out = confirmed[e];
            char piece[256];
            int np = llama_token_to_piece(im.vocab, out, piece, sizeof(piece), 0, true);
            std::string delta = np > 0 ? std::string(piece, np) : std::string();
            gen += delta;
            if (chat_on && !delta.empty()) gen_in.append(delta, out);
            if (!in_call && !call_word.empty() &&
                gen.find(call_word, gen.size() > delta.size() + call_word.size() ? gen.size() - delta.size() - call_word.size() : 0) != std::string::npos)
                in_call = true;
            if (chat_on) im.kv_tokens.push_back(out); // this token is now in the KV
            if (spec_on) mtp_ctx.push_back(out);
            ++n_gen;
            ++n_emitted_here;

            TokenMetrics m;
            m.step = n_gen;
            m.steps = n_predict;
            m.mtp_batch = (int) confirmed.size();
            m.n_ctx_used = (image_turn ? (int) n_pos_img : n_prompt) + n_gen;
            m.loop_overhead_ms = e == 0 ? overhead * 1000.0 : 0.0;
            // Charged to the group's first row like every other group cost. This is a SLICE of
            // loop_overhead_ms, not an addition to it: both measure time outside the decode.
            m.mtp_draft_ms = e == 0 ? draft_s * 1000.0 : 0.0;
            m.ra_issue_ms = e == 0 ? ra_issue_ms : 0.0;
            m.ra_wd_ms = e == 0 ? ra_wd_ms : 0.0;
            m.piece = delta;
            // Only when someone will read it: the parser cannot resume, so this re-parses everything
            // generated so far on every token, and off the chat path it is a full copy of the same.
            if (req.render_text || stateless) {
                ShownView sv = shown_view(gen_in, /*partial*/ true);
                m.text = std::move(sv.content);
                m.reasoning = std::move(sv.reasoning);
                if (stateless && !req.stop.empty()) {
                    // Stop strings act on the answer only. Hold back a possible partial match; on a full
                    // match show only what precedes it and end the turn after this token.
                    const StopScan sc = scan_stops(m.text, req.stop, /*final_pass*/ false);
                    m.text.resize(sc.visible);
                    if (sc.hit >= 0) {
                        stop_hit = true;
                        stop_seq = req.stop[(size_t) sc.hit];
                    }
                }
            }
            if (e == 0) {
                tally.record(m, wall, f1 - f0, c1 - c0, im.turn, moe.enabled ? &st : nullptr, sink != nullptr);
                last_compute_s = m.compute_ms / 1000.0;
                last_wide = wide;
            } else
                tally.record(m, 0.0, 0, 0.0, im.turn, moe.enabled ? &st : nullptr, sink != nullptr);
            if (on_token) on_token(m);
            if (sink) sink->on_token(m);
            if (stop_hit) break;
        }

        {
            const auto t_live = clock_t_::now();
            im.live_decode_ns.fetch_add(
                (long long) std::chrono::duration_cast<std::chrono::nanoseconds>(t_live - im.live_mark).count(),
                std::memory_order_relaxed);
            im.live_mark = t_live;
            im.live_tokens.fetch_add((long long) n_emitted_here, std::memory_order_relaxed);
        }
        brake_cache();
        im.take_budget_request();
        // Auto cores asked for other cores while this answer runs: nothing is in flight here, so the threads and
        // the compute pools change before the next token (the same as at the start of a generation).
        if (im.take_core_request()) im.sync_threadpools();

        // verify_toks = [tok, drafts...]; after the rejected tail was rolled back the KV holds the first 1 + n_acc of
        // them, and the caller got the first n_emitted_here. The rest is KV content nobody was shown.
        group_surplus.clear();
        if (spec_on)
            for (size_t k = n_emitted_here; k < (size_t) (1 + n_acc); ++k) group_surplus.push_back(verify_toks[k]);

        if (stop_hit) break;
        if (eog_hit) {
            natural_end = true;
            break;
        }
        // The accepted group is now KV-resident, and the logits at the first unverified position
        // hold the target's own continuation — the next token, arrived at for free. Off the
        // speculative path the row index stays -1, exactly as before: one token, one row.
        n_past += 1 + n_acc;
        const int32_t row = wide ? n_acc : -1;
        logits = llama_get_logits_ith(ctx, row);
        if (have_next) {
            tok = next_tok;
            have_next = false;
        } else {
            tok = draw(row);
        }
    }
    if (tool_gs && (tool_gs->corrections() > 0 || tool_gs->dead_end()))
        std::fprintf(stderr, "bmoe: tool-call grammar corrected %d token(s)%s\n", tool_gs->corrections(),
                     tool_gs->dead_end() ? ", ended the turn at a dead end" : "");

    // Speculation can leave the KV ahead of what the caller received: an accepted end-of-generation
    // token is decoded but never emitted, and a group can be cut short by n_predict. The KV and
    // kv_tokens must agree exactly or the next turn's prefix reuse decodes from a state that never
    // produced this answer, so trim back to what was actually emitted.
    //
    // The context the turn occupies is fixed HERE, from counters, before any trim: the trim below can wipe
    // kv_tokens, and the summary used to read the length back from them (a reply that ended inside the first
    // speculative group then reported "0 / n_ctx"). The two agree whenever the KV survived.
    const int n_ctx_used = (image_turn ? (int) n_pos_img : n_prompt) + n_gen;
    bool kept_surplus = false;
    if (spec_on) {
        const llama_pos emitted_end = (image_turn ? n_pos_img : (llama_pos) n_prompt) + n_gen;
        // Nothing sits beyond emitted_end unless the last group left a surplus (or the turn was cancelled inside a
        // decode, when the whole verify batch may be in there): without one the KV already ends where it should.
        const bool need_trim = res.cancelled || !group_surplus.empty();
        if (need_trim && !llama_memory_seq_rm(llama_get_memory(ctx), 0, emitted_end, -1)) {
            if (chat_on && !res.cancelled && !image_turn) {
                // A recurrent / hybrid memory (e.g. Qwen3.5) cannot drop the tail: its state only goes forward. The
                // tail is real, decoded context (typically the end-of-generation token a draft got accepted), so
                // KEEP it and record it: kv_tokens then describes the KV exactly and nothing is lost. The next turn
                // re-renders the answer followed by the same end token, so this prefix usually still matches.
                for (llama_token t : group_surplus) im.kv_tokens.push_back(t);
                kept_surplus = true;
            } else {
                // Keep what a context checkpoint still describes (at worst nothing) rather than leave
                // kv_tokens asserting a prefix the context no longer holds.
                if (chat_on && !image_turn) {
                    im.keep_kv_prefix((size_t) emitted_end);
                } else {
                    im.clear_memory(ctx);
                    im.forget_kv_tokens();
                }
            }
        }
        // The draft context mirrors the target's positions (process() decodes the same batches into
        // it), so it is trimmed to the same point — not cleared, or a continued chat turn would
        // feed it only the new suffix and draft from a state that never saw the conversation. When the surplus was
        // kept the target was not trimmed, so the draft context stays where it is (it holds the same tokens).
        if (mtp_on && !kept_surplus && !llama_memory_seq_rm(llama_get_memory(im.ctx_dft.get()), 0, emitted_end, -1))
            llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
    }

    ++im.turn; // this turn is written; label the next one apart

    // ── summary ──
    RunSummary & s = res.summary;
    s.arch = im.arch;
    s.n_generated = n_gen;
    s.gen_seconds = gen_seconds;
    s.s_per_token = n_gen ? gen_seconds / n_gen : 0.0;
    s.tokens_per_second = gen_seconds > 0 ? n_gen / gen_seconds : 0.0;
    // Close the accounting: the tail after the last decode belongs to no row, so add it here.
    loop_overhead_s += secs(loop_mark, clock_t_::now());
    s.loop_overhead_s_per_token = n_gen ? loop_overhead_s / n_gen : 0.0;
    s.n_prompt = image_turn ? n_prompt_eff : n_prompt - (int) n_common;
    s.n_past = n_ctx_used; // counters (see above), not im.kv_tokens.size(): that is 0 after a wipe
    s.n_ctx_used = n_ctx_used;
    s.n_prompt_total = image_turn ? n_prompt_eff : n_prompt;
    s.n_reused = image_turn ? 0 : (int) n_common;
    s.kv_diverge = image_turn ? -1 : kv_diverge;
    s.n_prefill_eval = s.n_prompt;
    s.kv_reuse = kv_reuse;
    s.load_seconds = im.load_seconds;
    s.prefill_seconds = prefill_seconds;
    s.prefill_device_tokens = prefill_device_tokens;
    s.prefill_device_nodes = prefill_device_nodes;
    if (im.prefill) {
        s.prefill_device_read_mib = (double) (im.prefill->arena_read_bytes() - arena_read0) / (1024.0 * 1024.0);
        s.prefill_device_stall_seconds = im.prefill->arena_stall_seconds() - arena_stall0;
    }
    s.prefill_cpu_seconds = prefill_tally.cpu_seconds;
    s.prefill_read_mib = prefill_tally.read_mib;
    s.prefill_io_seconds = prefill_tally.io_seconds;
    s.prefill_stall_seconds = prefill_tally.stall_seconds;
    s.prefill_mgmt_seconds = prefill_tally.mgmt_seconds;
    s.majflt_per_token = n_gen ? (double) tally.majflt / n_gen : 0.0;
    s.cpu_s_per_token = n_gen ? tally.cpu_seconds / n_gen : 0.0;
    if (moe.enabled) {
        IExpertSource::Stats st = im.source.stats();
        s.moe_read_mib = tally.read_bytes / (1024.0 * 1024.0);
        s.moe_io_seconds = tally.io_seconds;
        s.moe_io_s_per_token = n_gen ? tally.io_seconds / n_gen : 0.0;
        s.moe_mgmt_s_per_token = n_gen ? tally.mgmt_seconds / n_gen : 0.0;
        s.moe_stall_s_per_token = n_gen ? tally.stall_seconds / n_gen : 0.0;
        s.moe_compute_s_per_token =
            s.s_per_token - (moe.overlap ? s.moe_stall_s_per_token : s.moe_io_s_per_token) - s.moe_mgmt_s_per_token;
        if (s.moe_compute_s_per_token < 0) s.moe_compute_s_per_token = 0;
        s.cache_hit_pct = st.cache_lookups > 0 ? 100.0 * st.cache_hits / st.cache_lookups : -1.0;
        s.cache_resident_mib = st.cache_resident_bytes / (1024.0 * 1024.0);
        s.cache_budget_mib = st.cache_budget_bytes / (1024.0 * 1024.0);
        s.cache_resizes = st.cache_resizes;
        s.cache_evictions = st.evictions;
        s.cache_rereads = st.rereads;
        s.cache_cold_admits = st.cold_admits;
        s.cache_discarded = st.discarded;
        s.cache_discarded_on_hit = st.discarded_on_hit;
        const RowSourceStats rs = im.source.row_stats();
        s.row_table_mib = rs.table_bytes / (1024.0 * 1024.0);
        s.row_resident_mib = rs.resident_bytes / (1024.0 * 1024.0);
        s.row_read_mib = rs.bytes_read / (1024.0 * 1024.0);
        s.row_rows = (long long) rs.rows;
        s.row_slab_reads = (long long) rs.slab_reads;
        s.row_evictions = (long long) rs.evictions;
        s.row_io_errors = (long long) rs.io_errors;
        s.moe_drain_s_per_token = n_gen ? tally.drain_seconds / n_gen : 0.0;
        s.moe_adopt_s_per_token = n_gen ? tally.adopt_seconds / n_gen : 0.0;
        s.token_demand_mib = st.token_demand_bytes / (1024.0 * 1024.0);
        s.layer_demand_mib = st.layer_demand_bytes / (1024.0 * 1024.0);
        s.moe_spec_read_mib = ((long long) st.spec_read_bytes - prev_spec_bytes) / (1024.0 * 1024.0);
        s.moe_spec_experts = st.spec_experts - prev_spec_experts;
        s.moe_spec_useful = st.spec_useful - prev_spec_useful;
    }
    s.experts_routed = im.hook->experts_routed() - prev_routed;
    s.experts_dropped = im.hook->experts_dropped() - prev_dropped;
    s.experts_reranked = im.hook->experts_reranked() - prev_reranked;
    s.experts_substituted = im.hook->experts_substituted() - prev_substituted;
    // Per-turn deltas, like every other generation figure here: a warm session's counters are
    // cumulative, and an acceptance rate averaged over earlier prompts would describe none of them.
    s.mtp_drafted = im.mtp_drafted - mtp0_drafted;
    s.mtp_accepted = im.mtp_accepted - mtp0_accepted;
    s.mtp_decodes = im.mtp_decodes - mtp0_decodes;
    s.drafted_steps = im.drafted_steps - mtp0_drafted_steps;
    s.mtp_draft_s_per_token = n_gen > 0 ? (im.mtp_draft_seconds - mtp0_draft_s) / n_gen : 0.0;
    s.mtp_draft_read_mib = (double) (im.mtp_draft_read_bytes - mtp0_draft_bytes) / (1024.0 * 1024.0);
    if (moe.predict_log) {
        // Session totals, not a per-generation delta: these are an accuracy estimate, and every
        // turn's routings are equally valid samples of it. See RunSummary.
        s.predict_stale = im.hook->predict_stale();
        s.predict_stale2 = im.hook->predict_stale2();
        s.predict_prev = im.hook->predict_prev();
        s.predict_self = im.hook->predict_self();
        s.predict_stale_by_layer = im.hook->predict_stale_by_layer();
        s.predict_prev_by_layer = im.hook->predict_prev_by_layer();
        s.predict_self_by_layer = im.hook->predict_self_by_layer();
        s.predict_unscored = im.hook->predict_unscored();
    }
    if (moe.route_ahead > 0) {
        // Session totals, like the probe's: every overridden routing is an equally valid sample of
        // the perturbation the flag buys, whichever turn produced it.
        s.route_ahead_overridden = im.hook->route_ahead_overridden();
        s.route_ahead_passthrough = im.hook->route_ahead_passthrough();
        s.route_ahead_slots = im.hook->route_ahead_slots();
        s.route_ahead_hits = im.hook->route_ahead_hits();
        s.route_ahead_gemv_ns = im.hook->route_ahead_gemv_ns();
        s.route_ahead_gemv_jobs = im.hook->route_ahead_gemv_jobs();
        s.route_ahead_issue_ns = im.hook->route_ahead_issue_ns();
        s.route_ahead_wd_ns = im.hook->route_ahead_wd_ns();
    }
    if (sink) sink->on_summary(s);

    // One non-partial parse of the finished generation, shared by the returned text and the history
    // commit below. They asked the same question of the same string and each paid a full parse for
    // it; a reasoning model's answer is the whole turn's output, so that was not a small double.
    common_chat_msg final_msg;
    bool final_parsed = false;
    if (chat_on && !prefilled_answer) {
        try {
            final_msg = common_chat_parse(gen_in, /*is_partial*/ false, parse_params);
            final_parsed = true;
        } catch (const std::exception & e) {
            detail::warn_parse_failed_once(e.what());
        }
    }
    if (final_parsed) {
        res.generated_text = detail::strip_empty_think(final_msg.content);
        res.reasoning_text = final_msg.reasoning_content;
    } else {
        // Not chat, a prefilled turn (the stream IS the answer), or a parse that threw: the raw
        // generation stands on its own, exactly as shown_view would have reported it.
        res.generated_text = chat_on ? detail::strip_empty_think(gen) : gen;
    }

    res.n_prompt_total = image_turn ? n_prompt_eff : n_prompt;
    res.n_reused = (int) n_common;
    if (stateless) {
        if (final_parsed) {
            for (const common_chat_tool_call & tc : final_msg.tool_calls)
                res.tool_calls.push_back(ChatToolCall{tc.id, tc.name, tc.arguments});
        }
        // A stop string that only became complete in the final (non-partial) parse still counts.
        if (!stop_hit && !req.stop.empty()) {
            const StopScan fin = scan_stops(res.generated_text, req.stop, /*final_pass*/ true);
            if (fin.hit >= 0) {
                stop_hit = true;
                stop_seq = req.stop[(size_t) fin.hit];
            }
        }
        if (stop_hit) {
            const StopScan fin = scan_stops(res.generated_text, req.stop, /*final_pass*/ true);
            res.generated_text.resize(fin.visible);
            res.stop_sequence = stop_seq;
        }
        if (!res.tool_calls.empty())
            res.stop_reason = "tool_use";
        else if (stop_hit)
            res.stop_reason = "stop_sequence";
        else if (natural_end)
            res.stop_reason = "end_turn";
        else
            res.stop_reason = n_gen >= n_predict ? "max_tokens" : "end_turn";
    }

    if (res.cancelled) {
        // Undo the whole turn (KV, fed tokens, and the pushed user message) so the conversation
        // is left exactly as it was before this prompt and stays continuable.
        rollback_turn();
    } else if (chat_on && !stateless) {
        // Commit the assistant turn to the running conversation. Parsing separates a thinking
        // model's reasoning from the answer; the next turn re-renders history from these messages.
        // Reuses the parse above. A prefilled turn has no turn header in the stream to parse — the
        // generation is the answer verbatim — and is committed without the prefill, so history holds
        // a normal assistant message and the next turn re-renders cleanly whatever this turn's think
        // setting was. A parse that threw falls back the same way.
        common_chat_msg assistant;
        if (final_parsed)
            assistant = std::move(final_msg);
        else
            assistant.content = gen;
        assistant.role = "assistant";
        im.chat_history.push_back(assistant);
    }
    return res;
}

// ---------------------------------------------------------------------------------------------
// KV snapshot on disk
// ---------------------------------------------------------------------------------------------
//
// Three files, so the big part never passes through a buffer of ours: llama.cpp streams a sequence's
// state straight to a file (llama_state_seq_save_file), and on a tablet a second in-memory copy of a
// long chat's KV is exactly the memory there is none of.
//   <prefix>.kv   the target context's state for seq 0, with the tokens it stands for
//   <prefix>.dft  the MTP draft context's state, when there is one
//   <prefix>.aux  what llama.cpp's file does not carry: the speculative driver's state and the
//                 context checkpoints (without them a recurrent or sliding-window model could not
//                 cut the restored KV at the first difference and would prefill everything again).
// The .aux is removed first and written last (through a rename), so a save that was interrupted
// leaves no snapshot rather than a half one.

namespace {

constexpr char k_kv_aux_magic[8] = {'B', 'M', 'O', 'E', 'K', 'V', 'A', '2'};
constexpr uint32_t k_kv_aux_end = 0x454b5621u;

uint64_t file_bytes(const std::string & path) {
    std::FILE * f = std::fopen(path.c_str(), "rb");
    if (!f) return 0;
    uint64_t n = 0;
#if defined(_WIN32)
    if (_fseeki64(f, 0, SEEK_END) == 0) n = (uint64_t) _ftelli64(f);
#else
    if (fseeko(f, 0, SEEK_END) == 0) n = (uint64_t) ftello(f);
#endif
    std::fclose(f);
    return n;
}

} // namespace

int Session::kv_tokens_held() const {
    const Impl & im = *impl_;
    return (im.chat_on && !im.kv_has_media) ? (int) im.kv_tokens.size() : 0;
}

bool Session::forget_kv() {
    Impl & im = *impl_;
    if (!im.ctx) return false;
    im.clear_memory(im.ctx.get());
    if (im.ctx_dft) llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
    im.forget_kv_tokens();
    im.chat_history.clear();
    im.kv_has_media = false;
    std::fprintf(stderr, "bmoe: context dropped on request (chat KV forgotten)\n");
    return true;
}

Session::KvSnapshotResult Session::save_kv(const std::string & prefix) {
    KvSnapshotResult r;
    Impl & im = *impl_;
    auto fail = [&](const std::string & e) {
        r.error = e;
        return r;
    };
    if (!im.ctx) return fail("no model is loaded");
    if (!im.chat_on) return fail("snapshots need chat mode");
    if (im.kv_has_media) return fail("the context holds an image");
    if (im.kv_tokens.empty()) return fail("the context holds no conversation");

    const std::string kv = prefix + ".kv", dft = prefix + ".dft", aux = prefix + ".aux", tmp = aux + ".tmp";
    std::remove(aux.c_str());
    std::remove(dft.c_str());
    auto drop = [&]() {
        std::remove(kv.c_str());
        std::remove(dft.c_str());
        std::remove(tmp.c_str());
    };

    if (llama_state_seq_save_file(im.ctx.get(), kv.c_str(), 0, im.kv_tokens.data(), im.kv_tokens.size()) == 0) {
        drop();
        return fail("writing the context state failed");
    }
    // No tokens in the draft file (the target's file has them), but llama.cpp wants a pointer.
    const llama_token no_token = 0;
    if (im.ctx_dft && llama_state_seq_save_file(im.ctx_dft.get(), dft.c_str(), 0, &no_token, 0) == 0) {
        drop();
        return fail("writing the draft context state failed");
    }

    std::vector<uint8_t> spec;
    if (im.mtp) common_speculative_get_state(im.mtp.get(), 0, spec);
    std::FILE * f = std::fopen(tmp.c_str(), "wb");
    if (!f) {
        drop();
        return fail("cannot write " + tmp);
    }
    const uint32_t n_tokens = (uint32_t) im.kv_tokens.size();
    const uint32_t has_dft = im.ctx_dft ? 1u : 0u;
    const uint64_t n_spec = spec.size();
    bool ok = std::fwrite(k_kv_aux_magic, 1, sizeof k_kv_aux_magic, f) == sizeof k_kv_aux_magic &&
              std::fwrite(&n_tokens, sizeof n_tokens, 1, f) == 1 && std::fwrite(&has_dft, sizeof has_dft, 1, f) == 1 &&
              std::fwrite(&n_spec, sizeof n_spec, 1, f) == 1 &&
              (spec.empty() || std::fwrite(spec.data(), 1, spec.size(), f) == spec.size()) && im.checkpoints.write(f) &&
              std::fwrite(&k_kv_aux_end, sizeof k_kv_aux_end, 1, f) == 1;
    ok = (std::fclose(f) == 0) && ok;
    if (!ok || std::rename(tmp.c_str(), aux.c_str()) != 0) {
        drop();
        return fail("writing the snapshot index failed (storage full?)");
    }
    r.ok = true;
    r.n_tokens = (int) n_tokens;
    r.bytes = file_bytes(kv) + file_bytes(dft) + file_bytes(aux);
    std::fprintf(stderr, "bmoe: kv snapshot saved: %d tokens, %.1f MiB, %zu checkpoint(s)\n", r.n_tokens,
                 (double) r.bytes / (1024.0 * 1024.0), im.checkpoints.count());
    return r;
}

Session::KvSnapshotResult Session::load_kv(const std::string & prefix) {
    KvSnapshotResult r;
    Impl & im = *impl_;
    auto fail = [&](const std::string & e) {
        r.error = e;
        return r;
    };
    if (!im.ctx) return fail("no model is loaded");
    if (!im.chat_on) return fail("snapshots need chat mode");

    const std::string kv = prefix + ".kv", dft = prefix + ".dft", aux = prefix + ".aux";
    std::FILE * f = std::fopen(aux.c_str(), "rb");
    if (!f) return fail("no snapshot");
    char magic[sizeof k_kv_aux_magic];
    uint32_t n_tokens = 0, has_dft = 0;
    uint64_t n_spec = 0;
    std::vector<uint8_t> spec;
    bool ok = std::fread(magic, 1, sizeof magic, f) == sizeof magic &&
              std::memcmp(magic, k_kv_aux_magic, sizeof magic) == 0 && std::fread(&n_tokens, sizeof n_tokens, 1, f) == 1 &&
              std::fread(&has_dft, sizeof has_dft, 1, f) == 1 && std::fread(&n_spec, sizeof n_spec, 1, f) == 1 &&
              n_spec <= (64ull << 20);
    if (ok && n_spec > 0) {
        spec.resize((size_t) n_spec);
        ok = std::fread(spec.data(), 1, spec.size(), f) == spec.size();
    }
    // Everything checked before the context is touched: a snapshot that cannot be used leaves the
    // running conversation alone.
    if (!ok) {
        std::fclose(f);
        return fail("the snapshot index is damaged");
    }
    if (n_tokens == 0 || (int64_t) n_tokens >= (int64_t) im.cfg.n_ctx) {
        std::fclose(f);
        return fail("the snapshot does not fit this context size");
    }
    if ((has_dft != 0) != (im.ctx_dft != nullptr)) {
        std::fclose(f);
        return fail("the snapshot was taken with a different draft setup");
    }

    // From here on the old conversation is gone whatever happens.
    llama_context * ctx = im.ctx.get();
    auto wipe = [&]() {
        im.clear_memory(ctx);
        if (im.ctx_dft) llama_memory_clear(llama_get_memory(im.ctx_dft.get()), true);
        im.forget_kv_tokens();
        im.chat_history.clear();
        im.kv_has_media = false;
    };
    wipe();
    uint32_t end = 0;
    ok = im.checkpoints.read(f) && std::fread(&end, sizeof end, 1, f) == 1 && end == k_kv_aux_end;
    std::fclose(f);
    if (!ok) {
        wipe();
        return fail("the snapshot index is damaged");
    }

    std::vector<llama_token> tokens(n_tokens);
    size_t n_read = 0;
    if (llama_state_seq_load_file(ctx, kv.c_str(), 0, tokens.data(), tokens.size(), &n_read) == 0 || n_read != n_tokens) {
        wipe();
        return fail("the saved state does not fit this model or KV type");
    }
    if (im.ctx_dft) {
        // A null token buffer would make llama.cpp report the count and load nothing.
        llama_token no_token = 0;
        size_t n_dft = 0;
        if (llama_state_seq_load_file(im.ctx_dft.get(), dft.c_str(), 0, &no_token, 1, &n_dft) == 0) {
            wipe();
            return fail("the saved draft state does not fit");
        }
    }
    if (im.mtp && !spec.empty()) common_speculative_set_state(im.mtp.get(), 0, spec);
    im.kv_tokens = std::move(tokens);
    r.ok = true;
    r.n_tokens = (int) n_tokens;
    r.bytes = file_bytes(kv) + file_bytes(dft) + file_bytes(aux);
    std::fprintf(stderr, "bmoe: kv snapshot loaded: %d tokens, %.1f MiB, %zu checkpoint(s)\n", r.n_tokens,
                 (double) r.bytes / (1024.0 * 1024.0), im.checkpoints.count());
    return r;
}

} // namespace bmoe
