package com.bigmoe.onedge.core

/** How the expert cache is sized. Fixed at model load. */
enum class CacheMode(val code: Int) {
    /** Sized once from the device's free RAM minus a floor (optionally capped by a ceiling). */
    AUTO(0),
    /** A fixed budget in MiB. Budgets under 1500 MiB are the engine's "pathological band" and are forced. */
    FIXED(1),
    /** No cache: every routed expert is re-read from flash each token. */
    OFF(2)
}

/** How the non-expert weights are kept resident. Mirrors bmoe::DenseWeightsMode. Fixed at model load. */
enum class DenseWeights(val code: Int) {
    MMAP(0),
    WARMED(1),
    ANONYMOUS(2),
    PINNED(3)
}

/** KV cache data type, set per model on the Models page. Mirrors SessionConfig::kv_cache_type. */
enum class KvCacheType(val code: Int, val label: String) {
    F16(0, "F16"),
    Q8_0(1, "Q8_0"),
    Q4_0(2, "Q4_0")
}

/** Self-speculative decoding source. Mirrors bmoe::DraftSource. */
enum class SpecSource(val code: Int) {
    OFF(0),
    /** The model's own multi-token-prediction head; the engine refuses to open a model without one. */
    MTP(1),
    /** Prompt-lookup drafting; works on every model. */
    NGRAM(2)
}

/** Prefix-state reuse policy for the scored-choice/decision API (not ordinary chat turns). */
enum class DecisionPrefixCache(val code: Int) {
    AUTO(0), ON(1), OFF(2)
}

/**
 * Everything the engine can only take when the model is (re)loaded. Field for field this is the original
 * BigMoeOnEdge Android app's AppSettings (see docs/settings-parity.md). [toIntArray]/[toFloatArray] define
 * the wire format shared with native-bridge.cpp (IntIdx / FloatIdx) and are pinned by a unit test.
 */
data class LoadConfig(
    val nCtx: Int,
    val nThreads: Int,
    val nThreadsBatch: Int,
    /** Widest prompt graph. The engine caps this to nCtx; smaller widths conserve resident compute RAM. */
    val batchWidth: Int,
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    /** -1 = random per run, non-negative = repeatable sampler seed. */
    val seed: Int,
    /** true = llama.cpp's ordinary mmap load, no expert streaming (the original app's "mmap baseline"). */
    val mmapBaseline: Boolean,
    val cacheMode: CacheMode,
    val cacheMb: Int,
    val cacheFloorMb: Int,
    val cacheCeilMb: Int,
    val ioThreads: Int,
    val oDirect: Boolean,
    val overlap: Boolean,
    val ioTwoWave: Boolean,
    val denseWeights: DenseWeights,
    val rowStreamMb: Int,
    /** 0 = the model's own top-k; lower = faster, changes the output. */
    val nExpertUsed: Int,
    val dropColdPct: Int,
    val dropRenorm: Boolean,
    val dropInPrefill: Boolean,
    val substitutePct: Int,
    val prefetchLayers: Int,
    val predictPrefetch: Boolean,
    val predictSpecMax: Int,
    val predictionProbe: Boolean,
    val routeAhead: Int,
    val rowStream: Boolean,
    val loadAllExpertsForBenchmark: Boolean,
    val releaseMmap: Boolean,
    val spec: SpecSource,
    val draftMax: Int,
    val mtpPMinPct: Int,
    val metricsCsv: Boolean,
    /** Optional Snapdragon Hexagon prefill. Disabled by default and ignored unless the native build has it. */
    val npuPrefill: Boolean = false,
    /** Number of background loaders used by the NPU prefill path. */
    val npuLoaders: Int = 8,
    val npuMinTokens: Int = 32,
    val npuRoutedPrefill: Boolean = true,
    val npuRoutedFullPct: Int = 85,
    val ngramMinMatch: Int = 3,
    val ngramMaxMatch: Int = 12,
    /** `--decide-prefix-cache`: affects scored-choice requests only. */
    val decisionPrefixCache: DecisionPrefixCache = DecisionPrefixCache.AUTO,
    /** Retains BigMoeOnEdge+ legacy support for small, potentially thrashing cache budgets. */
    val forceCache: Boolean = true,
    /** Per model (Models page), filled in by EngineController at load; not an app-wide setting. */
    val kvCacheType: KvCacheType = KvCacheType.F16,
    /** Coldest share (%) of the expert cache Android may drop instead of keeping it; 0 = off. Wire: I_CACHE_DISCARD_PCT. */
    val cacheDiscardPct: Int = 25,
    // Extra sampler stages (neutral defaults = exactly the old chain). Wire format: F_MIN_P.. / I_REPEAT_LAST_N.
    val minP: Float = 0f,
    val repeatPenalty: Float = 1f,
    val repeatLastN: Int = 64,
    val frequencyPenalty: Float = 0f,
    val presencePenalty: Float = 0f
) {
    /** One-batch prefill for any prompt that fits the context, like the engine's own session_config_from. */
    val nBatch: Int get() = nCtx
    /** Never reserve a graph wider than the context itself (the original app passes --ubatch min(512, ctx)). */
    val nUbatch: Int get() = minOf(batchWidth.coerceAtLeast(32), nCtx)
    /**
     * Narrowest prompt graph the NPU may take. Plain decode is one token wide; with Guess ahead the CPU also
     * runs a verify batch of draftMax + 1 positions, and every NPU graph must be wider than every CPU graph.
     */
    val npuMinTokensFloor: Int get() = if (spec != SpecSource.OFF) draftMax + 2 else 2

    fun toIntArray(): IntArray = intArrayOf(
        nCtx, nBatch, nUbatch, nThreads, topK,
        cacheMode.code, cacheMb, cacheFloorMb, cacheCeilMb, ioThreads,
        denseWeights.code,
        nExpertUsed, dropColdPct, substitutePct, prefetchLayers, if (predictPrefetch) 1 else 0,
        predictSpecMax, routeAhead,
        spec.code,
        draftMax, mtpPMinPct, if (oDirect) 1 else 0, if (overlap) 1 else 0, if (rowStream) 1 else 0,
        if (releaseMmap) 1 else 0,
        if (mmapBaseline) 1 else 0,
        if (npuPrefill) 1 else 0,
        npuLoaders.coerceIn(1, 16),
        nThreadsBatch.coerceIn(1, 32), batchWidth.coerceAtLeast(32), seed,
        if (ioTwoWave) 1 else 0, rowStreamMb.coerceAtLeast(0),
        npuMinTokens.coerceAtLeast(npuMinTokensFloor),
        if (npuRoutedPrefill) 1 else 0, npuRoutedFullPct.coerceIn(1, 100),
        ngramMinMatch.coerceIn(1, 64), ngramMaxMatch.coerceIn(1, 64),
        if (dropRenorm) 1 else 0, if (dropInPrefill) 1 else 0,
        if (predictionProbe) 1 else 0, if (loadAllExpertsForBenchmark) 1 else 0,
        decisionPrefixCache.code, if (forceCache) 1 else 0,
        kvCacheType.code,
        repeatLastN.coerceIn(-1, 8192),
        cacheDiscardPct.coerceIn(0, 100)
    )

    fun toFloatArray(): FloatArray = floatArrayOf(
        temperature, topP,
        minP.coerceIn(0f, 1f), repeatPenalty.coerceIn(0.5f, 2f),
        frequencyPenalty.coerceIn(-2f, 2f), presencePenalty.coerceIn(-2f, 2f)
    )

    companion object {
        const val UBATCH = 512
        /** Length of [toIntArray]; must equal I_COUNT in native-bridge.cpp. */
        const val INT_COUNT = 47
        const val FLOAT_COUNT = 6
    }
}

data class ModelInfo(
    val path: String,
    val name: String,
    val arch: String,
    val nCtx: Int,
    val nExpertUsed: Int,
    val loadSeconds: Double,
    /** "template" | "prefill" | "none": whether the "thinking" switch can really turn reasoning off. */
    val thinkControl: String,
    /** The reasoning_effort levels the model's chat template honours, lowest first; empty = only on/off. */
    val effortLevels: List<String> = emptyList(),
    /** Whether I/O–compute overlap is really active (needs patch 0002 compiled in and streaming on). */
    val overlapActive: Boolean,
    /** True when a vision projector (mmproj) is loaded and images are accepted. */
    val visionActive: Boolean,
    val mmprojPath: String?,
    val config: LoadConfig,
    val draftModelPath: String? = null,
    /** The engram table loaded as the model's second part (attached on its card), or null. */
    val engramPath: String? = null,
    /** LoRA adapter applied at load (path + strength); null = none or it failed to load. */
    val lora: LoraChoice? = null,
    val loadWarning: String? = null,
    /** True only when the model load successfully initialized the requested HTP prefill path. */
    val npuPrefillReady: Boolean = false,
    /**
     * What this load was ASKED for from the model's own settings (Models page), before any fallback: the KV cache type,
     * the LoRA adapter, the projector and the drafter. Compared with the current settings to offer a reload, without
     * nagging forever when a fallback (e.g. F16 instead of Q8_0) was needed.
     */
    val requested: RequestedAddOns = RequestedAddOns()
)

data class RequestedAddOns(
    /** The load configuration as asked for (a fallback may have changed info.config, e.g. speculation off). */
    val config: LoadConfig? = null,
    /** The settings-derived configuration before the model's own options (card) were applied: what "settings changed" compares. */
    val globalConfig: LoadConfig? = null,
    val kvCacheType: KvCacheType = KvCacheType.F16,
    val lora: LoraChoice? = null,
    val mmprojPath: String? = null,
    val draftPath: String? = null,
    /** The guess-ahead mode set on the model's card that this load used; null = the global setting applied. */
    val modelSpec: SpecSource? = null,
    /** NPU and expert cache as set on the model's card for this load (null fields = the global setting applied). */
    val memory: ModelMemoryOptions = ModelMemoryOptions()
)

/** The steps of a model load as the engine reports them (core/include/bmoe/load_progress.h, same numbers). */
enum class LoadStep(val code: Int, val label: String) {
    NONE(0, "Starting"),
    MODEL(1, "Reading the model"),
    DRAFT(2, "Reading the MTP drafter"),
    EXPERTS(3, "Finding the experts"),
    WEIGHTS(4, "Loading the weights into RAM"),
    NPU(5, "Preparing the NPU"),
    FINISH(6, "Finishing");

    companion object {
        fun of(code: Int): LoadStep = entries.firstOrNull { it.code == code } ?: NONE
    }
}

sealed interface EngineState {
    data object Unloaded : EngineState
    /**
     * [step] and [fraction] (0..1 within the step) are what the engine reported last; NONE until it reports.
     * A step whose work is one call (EXPERTS, NPU) goes from 0 straight to done.
     */
    data class Loading(
        val path: String,
        val startedAtMs: Long,
        val step: LoadStep = LoadStep.NONE,
        val fraction: Float = 0f
    ) : EngineState
    data class Ready(val info: ModelInfo) : EngineState
    data class Failed(val path: String?, val message: String) : EngineState
}

/** A decoded image for one turn: tightly packed RGB8 ([rgb].size == width * height * 3). */
class ImageData(val width: Int, val height: Int, val rgb: ByteArray) {
    init {
        require(width > 0 && height > 0 && rgb.size == width * height * 3) { "bad image buffer" }
    }
}

/** What this libonedge-engine.so was built with (see EngineNativeBridge.nativeCapabilities). */
data class EngineCaps(val overlapHook: Boolean, val multimodal: Boolean, val npuPrefill: Boolean) {
    companion object {
        fun fromBits(bits: Int) = EngineCaps(
            overlapHook = bits and 1 != 0,
            multimodal = bits and 2 != 0,
            npuPrefill = bits and 4 != 0
        )
    }
}

/** One prior turn of the conversation as the engine's chat template will see it. */
data class ChatTurn(val role: String, val content: String) {
    companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
    }
}

data class GenerationStats(
    val nGenerated: Int = 0,
    val nPrompt: Int = 0,
    val nPast: Int = 0,
    val tokensPerSecond: Double = 0.0,
    val prefillSeconds: Double = 0.0,
    val cacheHitPct: Double = -1.0
)

sealed interface EngineEvent {
    /** [contextUsed]: prompt + tokens generated so far in this turn; 0 = unknown. */
    /** [atNs]: System.nanoTime() when the engine produced the token (taken on the engine's thread, for timing). */
    data class Progress(val generatedTokens: Int, val contextUsed: Int = 0, val atNs: Long = System.nanoTime()) : EngineEvent
    data class Answer(val delta: String) : EngineEvent
    data class Reasoning(val delta: String) : EngineEvent
    /** A line for the chat's live status while nothing streams yet (e.g. waking a server model's machine). */
    data class Status(val text: String) : EngineEvent
    data class Finished(
        val ok: Boolean,
        val cancelled: Boolean,
        val error: String,
        val answer: String,
        val reasoning: String,
        val stats: GenerationStats
    ) : EngineEvent
}

/**
 * @property expectedKey identifies the conversation state the CALLER believes the engine holds
 *   (see [ContextPlanner.stateKey]). If the engine's actual state differs, the engine is reset and the
 *   conversation is replayed from [history].
 * @property history committed turns BEFORE [prompt]; only used when a replay is needed.
 */
data class GenerationRequest(
    val system: String,
    val history: List<ChatTurn>,
    val prompt: String,
    val expectedKey: String,
    /** <= 0 = as long as the context allows. */
    val maxTokens: Int,
    val think: Boolean,
    /** Thinking effort for this turn ("low", "high", "xhigh" …; "" = the template's default). Used with think on. */
    val effort: String = "",
    /** Images for THIS turn only; needs a loaded vision projector. */
    val images: List<ImageData> = emptyList(),
    /**
     * Lazy GBNF grammar for tool calls (parser/ToolGrammar), switched on when the output reaches [toolGrammarTrigger].
     * "" = none. The engine ignores it on turns where reasoning is expected (think on, or a model that always reasons).
     */
    val toolGrammar: String = "",
    val toolGrammarTrigger: String = "",
    /** The chat's current sampling, sent with every turn so a change needs no reload; null = the load-time sampler. */
    val sampling: SamplingOverride? = null
)


/** A multiple-choice decision scored from the first token after one prompt prefill. */
data class DecisionRequest(
    val prefix: String,
    val suffix: String,
    val choices: List<String>,
    val reusePrefix: Boolean = true
)

data class ChoiceScore(
    val label: String,
    val text: String,
    val probability: Double
)

data class DecisionResult(
    val ok: Boolean,
    val error: String = "",
    val cancelled: Boolean = false,
    val scores: List<ChoiceScore> = emptyList(),
    val best: Int = -1,
    val metrics: String = ""
)

/** A LoRA adapter GGUF applied on top of a model at load, with its strength (1.0 = as trained). */
data class LoraChoice(val path: String, val scale: Float)
