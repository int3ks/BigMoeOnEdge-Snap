// A persistent engine session: load the model and warm the expert cache ONCE, then serve
// many prompts against that resident state.
//
// run() (runtime.h) is the one-shot convenience — it opens a Session, generates once, and
// closes. Session exists for the interactive case: a fresh process per prompt re-pays the
// model load (tens of seconds) and the whole expert-cache warm-up ramp every time, which is
// exactly what streaming was meant to avoid. Keeping the process alive amortises both:
//
//   auto s = Session::open(cfg, err);          // model load + capture + source.init, once
//   s->generate({.prompt = "..."});            // prefill + decode; cache survives
//   s->generate({.prompt = "..."});            // starts warm — no reload, no cold ramp
//
// This header is pure policy (no llama.cpp types) — the native state lives behind a pimpl,
// so the CLI and tests link it without pulling in the backend headers.
#pragma once

#include "bmoe/config.h"
#include "bmoe/decide.h"
#include "bmoe/metrics.h"
#include "bmoe/runtime.h"

#include <atomic>
#include <functional>
#include <memory>
#include <cstdint>
#include <string>
#include <vector>

namespace bmoe {

class IRouteTraceSink;
class IComputeTraceSink;
class IIoTraceSink;

// Everything fixed for the model's lifetime — set once at open(). n_ctx and n_batch are
// baked into the llama context at creation and cannot change per prompt, so size them for
// the longest prompt+generation the session will serve.
struct SessionConfig {
    std::string model_path;
    // Further split parts by path, in order after model_path (an engram table as part 2 of 2); empty = the
    // -0000N-of-0000M siblings of model_path, found by name as before.
    std::vector<std::string> extra_shards;
    // Multimodal projector path (.gguf); empty = text-only session.
    std::string mmproj_path;
    // Optional LoRA adapter (.gguf whose header says adapter.type = lora), applied on top of the model at load,
    // e.g. an uncensored fine-tune. It must have been trained for this base model. Empty = none.
    std::string lora_path;
    float lora_scale = 1.0f; // strength: 1.0 = as trained, higher = stronger
    // KV cache data type for K and V (and the MTP draft context, which copies the target's parameters):
    // 0 = F16 (llama.cpp's default), 1 = Q8_0, 2 = Q4_0. A quantized V cache needs flash attention, which
    // llama.cpp enables on its own (auto) where the backend supports it; if it cannot, creating the context fails.
    int kv_cache_type = 0;
    int n_threads = 4;
    int n_threads_batch = 4;
    int n_ctx = 2048;
    int n_batch = 512; // prefill chunk capacity; longer prompts are prefilled in n_batch slices
    // Widest graph actually computed at once. 0 = follow n_batch. Sizing this down trades prefill
    // throughput for resident compute buffers, which on this engine compete with the expert cache.
    // See RunConfig::n_ubatch.
    int n_ubatch = 0;
    // Context checkpoints for memories that cannot be cut anywhere. See RunConfig::ctx_checkpoints.
    int ctx_checkpoints = 4;
    int checkpoint_min_step = 8192;
    int checkpoint_budget_mib = 320;
    bool chatml = false;
    // Active-expert (top-k) override applied at load via a kv_override on the arch-prefixed
    // expert_used_count key. 0 = use the model's own count. See RunConfig::n_expert_used.
    int n_expert_used = 0;
    // Compute-trace granularity: false = a barrier per graph node, true = per layer boundary.
    // Only read when a compute-trace sink is attached. See RunConfig::compute_trace_layers.
    bool compute_trace_layers = false;
    SamplingConfig sampling; // fixed for the session; greedy by default (temp <= 0)
    MoeStreamConfig moe;
    // Self-speculative decoding, and which source drafts. Fixed for the session: it decides whether
    // open() builds the wider verify batch, and — for the MTP source only — the draft context.
    // See RunConfig::spec.
    SpecConfig spec;
    // Wide prefill graphs on an accelerator, decode on the CPU. Fixed for the session: the device
    // joins the scheduler at load. See RunConfig::prefill.
    PrefillDeviceConfig prefill;
    DecideConfig decide; // decide()'s prefix-state policy. See RunConfig::decide.
};

// The RunConfig → SessionConfig mapping, in one place. Both entry points that open a session from a
// RunConfig — run() and the CLI's interactive loop — need it, and they used to spell it out field by
// field. Two copies of a mapping is one copy too many: adding a field to RunConfig must not depend on
// remembering to touch both. n_batch = n_ctx so any prompt that fits the context prefills in one batch.
SessionConfig session_config_from(const RunConfig & cfg);

// How a GenerateRequest::think=false request can be honoured on THIS model. Decided once at
// open() by rendering the model's own chat template, never from a list of model names.
//
// Turning thinking off is a request to the template, and a template is free to ignore it: the
// flag reaches the jinja context either way, so a model whose template never reads it reasons on
// regardless and nothing reports that the setting was dropped. Probing says which case a model is
// in, so a caller can stop offering a control that does nothing.
enum class ThinkControl {
    // Passing the flag is all there is to do — either the template reads it, or the model does not
    // reason at all and there is nothing to suppress. Both leave the engine with nothing to add.
    Template,
    Prefill, // the template ignores it; the turn starts past the reasoning section instead
    None,    // the model reasons on every turn and cannot be asked not to
};

// Stable lowercase name ("template", "prefill", "none") for logs and the telemetry protocol.
const char * think_control_name(ThinkControl c);

// One prior conversation turn handed to a clear_kv=true generate().
struct ChatTurn {
    std::string role;
    std::string content;
};

// One decoded image for a multimodal turn, tightly packed RGB8.
struct ImageRGB {
    int width = 0;
    int height = 0;
    std::vector<unsigned char> rgb;
};

// Per-prompt request. clear_kv=true (the default) makes each prompt independent while the
// expert cache stays warm; clear_kv=false continues the KV cache for multi-turn chat.
struct GenerateRequest {
    std::string prompt;
    // n_predict <= 0 fills the remaining session context after the prompt.
    int n_predict = 32;
    std::string system_prompt;
    std::vector<ChatTurn> history;
    // Images for THIS turn; requires SessionConfig::mmproj_path and chat mode.
    std::vector<ImageRGB> images;
    // Optional caller-owned stop flag, read alongside cancel()'s latch for this call only and never reset by the
    // session. It must outlive generate(); the caller may raise it from another thread (upstream #495).
    const std::atomic<bool> * stop_flag = nullptr;
    bool think = true;
    // Thinking effort for templates that read `reasoning_effort` ("low", "high", "xhigh" …; empty = the template's
    // default). Only with think on; see Session::effort_levels() for what the loaded template honours.
    std::string reasoning_effort;
    bool clear_kv = true;
    // Populate TokenMetrics::text / ::reasoning on every token. Building them means parsing the
    // WHOLE generation so far — the chat parser cannot resume — so it is O(n) per token and O(n²)
    // over a turn, and in chat mode it also allocates a copy of everything generated. A UI that
    // renders a running answer needs it; a consumer that only concatenates `piece` (the CLI's
    // default output, and every benchmark run) does not, and should turn it off. Default on so an
    // embedder that does not know about this flag keeps the old behaviour.
    bool render_text = true;

    // ---- Stateless chat mode (patch 0004; used by the local API server) -------------------------
    // Non-empty = an OpenAI-format messages array (roles system/user/assistant/tool, assistant
    // `tool_calls`, tool `tool_call_id`). It REPLACES system_prompt/history/prompt and clear_kv is
    // ignored: the KV is not cleared, the rendered prompt's longest common token prefix with what the
    // KV already holds is reused, and only the rest is prefilled. If nothing matches (or the memory
    // cannot drop a tail, e.g. some SWA/recurrent models) that is simply a full prefill. A turn that is
    // cancelled after its prefill keeps the prompt in the KV so a retry does not pay for it again.
    // Needs chat mode and no images. n_predict is clamped to the room left in the context (it is an
    // error only when the prompt itself does not fit).
    std::string chat_messages_json;
    std::string chat_tools_json;   // OpenAI `tools` array, "" = none
    std::string chat_tool_choice;  // "", "auto", "required" or "none"
    // Stop strings, matched against the ANSWER text (never the reasoning). Text before the first match
    // is delivered, the match itself and everything after it are not; text that could still turn into
    // a match is held back until it cannot. Stateless chat mode only.
    std::vector<std::string> stop;
    // Per-request sampling. When false the session's own sampler (SamplingConfig at open()) is used.
    // When true: temp <= 0 is greedy, otherwise a top-k/top-p/temperature chain seeded with `sampling.seed`.
    bool sampling_override = false;
    SamplingConfig sampling;

    // ---- Tool-call grammar (app chat path only; ignored in stateless chat mode) ---------------------------
    // Non-empty = a GBNF grammar (root rule "root") applied LAZILY: sampling is free until the generated text
    // contains the literal word `tool_grammar_trigger`, and from that word on every token must continue the grammar. Only applied when this turn is not expected to reason first (think off and
    // the model can be stopped from reasoning), since a trigger mentioned inside a reasoning span would otherwise fire.
    // A grammar that fails to parse is dropped with a log line; the turn then runs unconstrained.
    std::string tool_grammar;
    // Also used on its own (with or without a grammar): once this word is in the output, the rest of the turn is drawn
    // greedily, so a tool call is written with the model's most likely tokens whatever the turn's temperature.
    std::string tool_grammar_trigger;
};

// Teacher-forced quality measurement. The text is fixed, so every cell scores the SAME token
// sequence and no cell can fork onto its own trajectory — which is what makes the number a scale
// rather than a coin flip. Comparing generated text instead does not work: measured on this
// engine, capping one layer's routing to 1 expert of 8 left the greedy output byte-identical while
// capping it to 7 changed it, because greedy only moves when a perturbation happens to cross an
// argmax boundary, and whether it does is unrelated to how large the perturbation was.
struct PplResult {
    bool ok = false;
    std::string error;
    double nll = 0.0; // mean negative log-likelihood per scored token, in nats
    double ppl = 0.0; // exp(nll)
    int n_scored = 0; // tokens that contributed (the first `skip` and the last are not scored)
    // Scored positions where the model's most likely token WAS the one that follows. Perplexity is
    // the sensitive metric and this is the legible one: it says how often the model would have
    // written the text itself, which a reader can picture without knowing what a nat is.
    int n_top1 = 0;
    int n_tokens = 0; // tokens in the text
    // Log-probability of each PplRequest::choices entry (its first token) at the position after
    // the whole text, in the request's order. Empty unless choices were given. This is what a
    // multiple-choice benchmark compares: the text is the question with its options, and the
    // choices are the answer letters.
    std::vector<double> choice_logp;
    double seconds = 0.0;
    // What the routing policy actually did during the scoring pass. A lossy setting that reports
    // 0 touched slots was inert, and the perplexity it produced is the baseline's — which is
    // exactly how a measurement quietly says nothing.
    long long experts_routed = 0;
    long long experts_dropped = 0;
    long long experts_reranked = 0; // slots the substitution examined (its own denominator)
    long long experts_substituted = 0;
};

struct PplRequest {
    std::string text;
    // Tokens at the start of the text whose prediction is made from too little context to be
    // informative. They are evaluated (the KV needs them) but not scored.
    int skip = 8;
    // Score with the routing policies armed as they are during DECODE. A perplexity pass is one
    // wide batch, which the engine would otherwise label prefill — and the lossy routing policies
    // are decode-only by default, so the measurement would run with the very policy it is meant
    // to price switched off.
    bool as_decode = true;
    // Score one token per decode instead of the whole text in one batch. A wide batch routes
    // every position of a layer before any of it is read, so the cache holds whatever the previous
    // layers left and a policy that consults residency (dropping, substitution) barely fires: on a
    // 2000 MiB budget it touched 1-3% of the slots it examined, against 30% and more in
    // generation. Stepping reproduces the decode regime exactly — one token, a warm cache shaped
    // by the previous tokens of the same text — at the cost of one decode per token. The first
    // `skip` tokens are fed as one prefill batch, and are not scored either way.
    bool step = false;
    // Strings whose first token's log-probability is reported at the end of the text. The text is
    // fed in full (its last token too), so the reported distribution is the one a generation
    // would sample its first token from.
    std::vector<std::string> choices;
};

class Session {
public:
    ~Session();

    // Load the model, discover the MoE expert tensors, and initialise the expert source.
    // Returns nullptr and sets `error` on failure. The returned session owns all native
    // state and must outlive every generate() call.
    //
    // The trace sinks (all nullable) turn on their diagnostic for every generate() on this session
    // and must outlive it. None is ever on for a benchmark run — each perturbs what it measures.
    //   * route_trace   — per-step, per-layer routing; ignored when streaming is off (no routing to
    //                     observe). See bmoe/route_trace.h.
    //   * compute_trace — per-node compute and fault attribution. Works with or without streaming,
    //                     so a dense mmap baseline can be compared against a streamed run.
    //   * io_trace      — per-read flash latency/size; ignored when streaming is off (no reads).
    // See bmoe/decode_trace.h for the latter two.
    static std::unique_ptr<Session> open(const SessionConfig & cfg,
                                         std::string & error,
                                         IRouteTraceSink * route_trace = nullptr,
                                         IComputeTraceSink * compute_trace = nullptr,
                                         IIoTraceSink * io_trace = nullptr);

    // Generate one response. Serialized: one generation at a time per session. `on_token`
    // and `sink` receive the same per-token metrics as run(). Cache state carries over from
    // the previous call. If cancel() fired, returns ok=true with cancelled=true.
    RunResult generate(const GenerateRequest & req,
                       const std::function<void(const TokenMetrics &)> & on_token = nullptr,
                       IMetricsSink * sink = nullptr);

    // Request the in-flight generation to stop. Thread-safe; may be called from another
    // thread while generate() runs. Takes effect at the next decode boundary via the abort
    // callback and leaves the model/cache intact for the next generate().
    void cancel();

    double load_seconds() const;      // model load + streaming setup, measured once at open()
    const std::string & arch() const; // model architecture ("qwen3moe", "gemma4", …)
    int n_ctx() const;

    // Experts this model actually routes per token, after any n_expert_used override — the width a
    // caller needs to interpret MoeStreamConfig::drop_cold_frac, whose threshold is a fraction of
    // 1/top-k. 0 when the model is not MoE or the count could not be read.
    int n_expert_used() const;

    // True when a vision projector is loaded and image turns are supported.
    bool supports_vision() const;

    // Which thinking-off mechanism this model supports (probed at open()). Report it to the user
    // rather than leaving a Thinking toggle that silently does nothing. Always Template when chat
    // mode is off, where no template is rendered and the question does not arise.
    ThinkControl think_control() const;
    // The reasoning_effort levels the chat template renders differently (llama.cpp caps probe), lowest first;
    // empty when the template does not read reasoning_effort.
    const std::vector<std::string> & effort_levels() const;

    // Set the expert-cache budget in MiB and evict down to it now. PRECONDITION: no generate() in
    // flight — call it between generations (e.g. from an app's memory-pressure callback). A no-op
    // when the cache is off. The only way the budget moves after init sizes it.
    void set_cache_budget_mb(int mib);
    // Any thread, also while a generation runs: ask for a budget (MiB) the eval thread sets between two tokens,
    // or the next generation at its start. For an app that grows and shrinks the cache with free RAM.
    void request_cache_budget_mb(int mib);
    // The cache's budget and resident bytes in MiB as of the last token or resize (0 before), any thread.
    void cache_mib(int & budget, int & resident) const;

    // Compute threads for single-token (decode) and batched (prompt) graphs, for the target and the MTP draft
    // context, from the next graph on. PRECONDITION as above: between generations. Values below 1 are ignored.
    void set_threads(int n_threads, int n_threads_batch);
    // CPU cores (bit i = cpu i, 0 = inherit the calling thread's) of the persistent compute threads for decode and
    // batched graphs. Thread-safe at any time: the threads are rebuilt at the start of the next generation.
    void set_cpu_masks(unsigned long long decode_mask, unsigned long long prefill_mask);
    // Any thread, also while a generation runs: thread counts and cores as set_threads + set_cpu_masks, taken by the
    // eval thread between two tokens (the compute threads are rebuilt there), or by the next generation at its start.
    // A later request replaces one not taken yet; set_threads drops it.
    void request_cores(int n_threads, int n_threads_batch, unsigned long long decode_mask,
                       unsigned long long prefill_mask);
    // Called on the eval thread with the new decode and prefill cores when a request_cores is taken.
    void set_cores_callback(std::function<void(unsigned long long, unsigned long long)> cb);
    // Any thread: tokens emitted and decode wall time (ns, prefill excluded) summed over all generations, and how
    // many request_cores were taken. Two readings give the decode speed in between.
    void live_decode(long long & tokens, long long & decode_ns, int & cores_taken) const;

    // Score a fixed text under teacher forcing. Clears the KV; leaves no conversation state behind.
    PplResult perplexity(const PplRequest & req);

    // Read one decision (bmoe/decide.h): which of req.choices the model would answer next, from a
    // single prefill and no decode. Ends any conversation generate() was continuing — a decision is
    // not a turn — and keeps only the prefix state, which the next decide() may restore.
    // cancel() stops it between prefill chunks. Refused (not fatal) unless the session was opened
    // with SessionConfig::decide.enabled.
    DecideResult decide(const DecideRequest & req);

    // KV snapshot on disk: what the context holds for the running chat (the KV / recurrent state, the
    // tokens it stands for, the context checkpoints, and the MTP draft context when there is one),
    // written to `<prefix>.kv`, `<prefix>.dft` and `<prefix>.aux` (written last: without it the
    // snapshot does not exist). Chat mode only; a context holding an image is not saved.
    //
    // load_kv() replaces whatever the context holds and ends the engine-held conversation: the caller
    // then replays the chat with clear_kv=true, and the prefix reuse keeps exactly the tokens the
    // replay shares with the snapshot - so a snapshot of another conversation costs time, never
    // correctness. It must come from the same model, KV type and adapters; a state that does not fit
    // this context is refused and the context is left empty. Never call either while generate() runs.
    struct KvSnapshotResult {
        bool ok = false;
        int n_tokens = 0;     // tokens the snapshot stands for
        uint64_t bytes = 0;   // on disk, all files
        std::string error;
    };
    KvSnapshotResult save_kv(const std::string & prefix);
    KvSnapshotResult load_kv(const std::string & prefix);
    // Tokens of the running chat the context holds (0 outside chat mode or after an image turn).
    int kv_tokens_held() const;
    // Drops whatever the context holds (KV, recurrent state, checkpoints, draft context) and ends the
    // engine-held conversation, as load_kv() does before it reads: the next turn replays with a full
    // prefill. False when no model is loaded. Never call it while generate() runs.
    bool forget_kv();

private:
    Session();
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace bmoe
