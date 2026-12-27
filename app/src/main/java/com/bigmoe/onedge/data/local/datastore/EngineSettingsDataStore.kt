package com.bigmoe.onedge.data.local.datastore

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.bigmoe.onedge.core.CacheMode
import com.bigmoe.onedge.core.DenseWeights
import com.bigmoe.onedge.core.DecisionPrefixCache
import com.bigmoe.onedge.core.KvCacheType
import com.bigmoe.onedge.core.LoadConfig
import com.bigmoe.onedge.core.SpecSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.dataStore by preferencesDataStore(name = "engine_settings")

const val DEFAULT_SYSTEM_PROMPT = ""

/** One named system prompt. Chats pick one of them; [id] is stable, [name] is only a label. */
data class SystemPromptProfile(val id: String, val name: String, val prompt: String) {
    companion object {
        /** The profile the single system prompt of older versions becomes. */
        const val LEGACY_ID = "default"

        fun newId(existing: List<SystemPromptProfile>): String {
            val used = existing.map { it.id }.toSet()
            while (true) {
                val id = java.util.UUID.randomUUID().toString().take(8)
                if (id !in used) return id
            }
        }

        fun encode(list: List<SystemPromptProfile>): String {
            val a = JSONArray()
            list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("prompt", it.prompt)) }
            return a.toString()
        }

        /** Empty for anything unreadable. Entries without an id are skipped, duplicate ids keep the first. */
        fun decode(raw: String?): List<SystemPromptProfile> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val a = JSONArray(raw)
                val out = ArrayList<SystemPromptProfile>(a.length())
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isBlank() || out.any { it.id == id }) continue
                    out.add(SystemPromptProfile(id, o.optString("name"), o.optString("prompt")))
                }
                out
            }.getOrDefault(emptyList())
        }

        /**
         * The stored profiles; before there were any, the old single system prompt (if it was not blank) becomes the
         * profile "Default".
         */
        fun resolve(json: String?, legacyPrompt: String?): List<SystemPromptProfile> {
            val stored = decode(json)
            if (stored.isNotEmpty() || !json.isNullOrBlank()) return stored
            return if (legacyPrompt.isNullOrBlank()) emptyList()
            else listOf(SystemPromptProfile(LEGACY_ID, "Default", legacyPrompt))
        }

        /** The profile with [id], else the first one (the default is never "nothing" while profiles exist). */
        fun pick(list: List<SystemPromptProfile>, id: String?): SystemPromptProfile? =
            list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }
}

/** When web search is switched on: the model decides (tool call) or the app searches for every message. */
enum class WebSearchMode { AUTO, ALWAYS }

/** Tool calls that need approval (edits, deletes, Termux commands): ask every time, or run them without asking. */
enum class AgentApproval { ASK, ALLOW_ALL }
/** Presentation style for major app surfaces. Liquid glass uses translucent surfaces and borders, avoiding costly live blur. */
enum class AppVisualStyle { SOLID, GRADIENT, LIQUID_GLASS }

/** Cache budget sentinel values (same convention as the original app's CACHE_AUTO / 0 / N MiB). */
const val CACHE_AUTO_MB = -1

private const val EXPORT_FORMAT = "bigmoeonedge2-settings"
/** Not exported or imported: this device's file paths and secrets. */
// The external-tools list is left out too: its headers may hold API keys.
private val EXPORT_SKIP = setOf("last_model_path", "last_mmproj_path", "brave_api_key", "server_api_key", "external_tools_json")
const val CACHE_OFF_MB = 0

/**
 * User settings. Three groups:
 *  - LOAD-TIME settings: context, threads, batch shape, cache, I/O, routing and backend options. The engine
 *    fixes these when a model is opened; changing them requires reloading that model.
 *  - PER-REQUEST settings: sampling (temperature/top-p/top-k/seed), max tokens, thinking, system prompt and
 *    search/tool behavior. These are applied to the next generation where supported and do not require reload.
 *  - APP settings: theme, last model and UI preferences; these do not configure the inference session.
 *
 * [toLoadConfig] still carries default sampler values for initial session setup and compatibility, but live chat
 * generations override them per request through SamplingOverride.
 */
data class EngineSettings(
    // ---- engine (needs reload) ----
    val contextLength: Int = 4096,
    val threadCount: Int = 4,
    /** CPU cores the decode threads run on (bit i = cpu i); 0 = the default, see [com.bigmoe.onedge.core.CpuTopology]. */
    val cpuMask: Long = 0L,
    /** CPU cores the prompt (prefill) threads run on (bit i = cpu i); 0 = the default, see [com.bigmoe.onedge.core.CpuTopology]. */
    val cpuMaskPrefill: Long = 0L,
    /** Threads used by multi-token prompt batches; independent of single-token decode threads. */
    val batchThreadCount: Int = 4,
    /** Widest graph evaluated at once. Lower values conserve RAM; capped to the context at load. */
    val batchWidth: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val topK: Int = 40,
    /** -1 asks llama.cpp to choose a fresh random seed for each generation. */
    val seed: Int = -1,
    /** Drop tokens whose probability is below this fraction of the best one. 0 = off. */
    val minP: Float = 0f,
    /** > 1 discourages repeating recent tokens. 1 = off. Off while guess ahead is on (the engine ignores it then). */
    val repeatPenalty: Float = 1f,
    /** How many recent tokens the penalties look at. 0 = penalties off, -1 = the whole context. */
    val repeatLastN: Int = 64,
    /** Subtracted per earlier occurrence of a token. 0 = off. */
    val frequencyPenalty: Float = 0f,
    /** Subtracted once if the token appeared at all. 0 = off. */
    val presencePenalty: Float = 0f,
    /** -1 = auto, 0 = off, otherwise a fixed budget in MiB. */
    val cacheMb: Int = 2000,
    /** Auto: the expert cache grows above cacheMb (the minimum) while RAM is free; cacheFloorMb is the reserve. */
    val cacheGrow: Boolean = false,
    val cacheFloorMb: Int = 1536,
    /** Auto growth tuning, applied live (no reload): growth step, least time between steps, free RAM needed above the reserve, least a shrink takes back, quiet time after a shrink. */
    /** Auto cores: the cores above are the minimum; more are added while cool and removed when hot (tenths of a degree C). */
    val autoCores: Boolean = false,
    /** Auto cores: highest Android thermal status (1 light … 4 critical) accepted before cores go below the chosen ones. */
    val autoCoresMaxStatus: Int = 1,
    /** Auto cores: fewest decode cores throttling leaves (see [AUTO_CORES_MIN] for the range). */
    val autoCoresMin: Int = 2,
    val cacheGrowStepMb: Int = 100,
    val cacheGrowEverySec: Int = 4,
    val cacheGrowHeadroomMb: Int = 300,
    val cacheShrinkMinMb: Int = 250,
    val cacheQuietSec: Int = 15,
    val ioThreads: Int = 4,
    val oDirect: Boolean = true,
    /** Enabled by default: hide expert flash-read latency behind CPU FFN compute when the hook exists. */
    val overlap: Boolean = true,
    val ioTwoWave: Boolean = false,
    val denseWeights: DenseWeights = DenseWeights.ANONYMOUS,
    val rowStreamMb: Int = 64,
    val nExpertUsed: Int = 0,
    val dropColdPct: Int = 75,
    val dropRenorm: Boolean = true,
    val dropInPrefill: Boolean = false,
    val substitutePct: Int = 15,
    val prefetchLayers: Int = 0,
    val predictPrefetch: Boolean = false,
    val predictSpecMax: Int = 0,
    val predictionProbe: Boolean = false,
    val routeAhead: Int = 0,
    val cacheDiscardPct: Int = 25,
    val rowStream: Boolean = false,
    val loadAllExpertsForBenchmark: Boolean = false,
    val releaseMmap: Boolean = false,
    val spec: SpecSource = SpecSource.NGRAM,
    val draftMax: Int = 3,
    val mtpPMinPct: Int = 0,
    /** No longer read: with MTP on, a drafter attached to the model is always used, else the model's own head. */
    val separateMtpDraftEnabled: Boolean = false,
    // Optional diagnostics perform per-token formatting and memory snapshots; keep the
    // interactive decode path lean unless the user explicitly enables Metrics CSV.
    /** KV snapshots on disk: a chat switch, a reload or an app restart continues without a new prefill. */
    val kvSnapshots: Boolean = true,
    /** Fold the oldest messages into a summary when a chat nears the context size (see core/Compaction.kt). */
    val autoCompactEnabled: Boolean = true,
    /** Share of the context, in percent, at which that happens. */
    val autoCompactThresholdPct: Int = com.bigmoe.onedge.core.Compaction.DEFAULT_THRESHOLD_PCT,
    /** Enable optional Hexagon/NPU prefill; off by default so CPU-only APKs remain normal. */
    val npuPrefill: Boolean = false,
    val npuLoaders: Int = 8,
    val npuMinTokens: Int = 32,
    val npuRoutedPrefill: Boolean = true,
    val npuRoutedFullPct: Int = 85,
    val ngramMinMatch: Int = 3,
    val ngramMaxMatch: Int = 12,
    /** Prefix cache policy for the scored-choice API; Auto selects it per backend. */
    val decisionPrefixCache: DecisionPrefixCache = DecisionPrefixCache.AUTO,
    /** Preserve the app's existing ability to choose a cache below the engine's 1500 MiB floor. */
    val forceCache: Boolean = true,
    // ---- per-request ----
    /** Always -1: generation runs until the context is full (the setting was removed). */
    val maxTokens: Int = -1,
    val thinkingEnabled: Boolean = false,
    /** The open chat's thinking effort ("" = the template's default); from the chat's switches, not stored here. */
    val reasoningEffort: String = "",
    /** The open chat's decoding preset (a SamplingPreset name; "" = the model card's, else Settings → Decoding). */
    val chatSamplingPreset: String = "",
    /** What the chat in use sends: the text of the profile [systemPromptId]. Not stored; see [systemPrompts]. */
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val systemPromptId: String = "",
    /** Record llama.cpp's and the engine's log for the Log page (off: stderr is left alone). */
    val logCapture: Boolean = false,
    /** While [logCapture] is on, also append every line to a file in `<workspace>/.bigmoe/logs` (survives a crash). */
    val logToFile: Boolean = false,
    /** All named system prompts, and the one new chats start with. */
    val systemPrompts: List<SystemPromptProfile> = emptyList(),
    val defaultSystemPromptId: String = "",
    val isWebSearchEnabled: Boolean = false,
    val webSearchMode: WebSearchMode = WebSearchMode.ALWAYS,
    /** Results per web search given to the model (1, 3, 5 or 10). */
    val webSearchResults: Int = 3,
    /** Allow compact, structured native UI blocks when explicitly requested; off keeps ordinary replies lean. */
    val interactiveUiEnabled: Boolean = false,
    /** Permit image_search alongside web search. */
    val imageSearchEnabled: Boolean = true,
    /** Automatically search images after a web search and attach compact results to the conversation context. */
    val autoImageSearchAfterWebSearch: Boolean = false,
    /** ask_big_brother: with web search on, the model may ask the larger server models [bigBrotherServerIds]. */
    val bigBrotherEnabled: Boolean = false,
    /** Ids of RemoteServers (Models page) in the order they are asked; addresses and API keys stay there. */
    val bigBrotherServerIds: List<String> = emptyList(),
    /** Length asked of its answer, in characters. The local model has to read all of it, so it is short. */
    val bigBrotherAnswerChars: Int = 250,
    /** On which occasions the model is told to ask it. */
    val bigBrotherWhen: com.bigmoe.onedge.tools.BigBrotherWhen = com.bigmoe.onedge.tools.BigBrotherWhen.HARD,
    val toolsFilesEnabled: Boolean = false,
    val toolsCodeEnabled: Boolean = false,
    /** Offline helpers: date/time, calculator, unit converter, random numbers, device status. */
    val toolsUtilitiesEnabled: Boolean = false,
    /** The app_help tool: the model looks up how this app and its engine work in the bundled documentation. */
    val toolsHelpEnabled: Boolean = false,
    /** The wiki_search tool: the user's own .md/.txt files in BigMoe/wiki. */
    val toolsWikiEnabled: Boolean = false,
    /** The ask_user tool: the model asks the user a question with answer buttons and waits for the answer. */
    val toolsAskUserEnabled: Boolean = false,
    /** The model may call the HTTP tools and MCP servers listed in [externalToolsJson]. */
    val toolsExternalEnabled: Boolean = false,
    /** The external-tools list as JSON (see ExternalToolsJson). Headers may hold API keys, stored like the search key. */
    val externalToolsJson: String = "[]",
    /** Longest tool result handed back to the model, in characters. The model reads every one of them before it can go on. */
    val toolResultChars: Int = DEFAULT_TOOL_RESULT_CHARS,
    /** Reason again after a tool result. Off by default: reasoning tokens are generated at the model's (slow) decode speed. */
    val thinkAfterTools: Boolean = false,
    /** run_shell: commands in Termux (installed separately), working in the shared workspace folder. */
    val toolsTermuxEnabled: Boolean = false,
    /** Most tool rounds in one answer before the agent has to stop and report. */
    val agentMaxSteps: Int = DEFAULT_AGENT_MAX_STEPS,
    val agentApproval: AgentApproval = AgentApproval.ASK,
    /** Constrain tool calls with a grammar (parser/ToolGrammar) so they always come out as valid calls. */
    val toolCallGrammar: Boolean = true,
    /** Longest side of pictures sent to the model, in pixels (more = sharper, but many more tokens). */
    val imageMaxDim: Int = 512,
    /** Frames sampled evenly from an attached video. */
    val videoFrames: Int = 4,
    val braveApiKey: String = "",
    val searxngUrl: String = "",
    // ---- app ----
    val themeId: String = "paper",
    val visualStyle: AppVisualStyle = AppVisualStyle.SOLID,
    /** JSON array of user-made palettes, see ui/theme/PaletteStore. */
    val customPalettesJson: String = "[]",
    val lastModelPath: String = "",
    val lastMmprojPath: String = "",
    val autoLoadLastModel: Boolean = false,
    // ---- local API server (docs/API_SERVER.md) ----
    val serverEnabled: Boolean = false,
    val serverPort: Int = DEFAULT_SERVER_PORT,
    /** "" until the server is first started, which generates one. */
    val serverApiKey: String = "",
    /** Only honoured when the server listens on loopback; a server reachable from the network always needs the key. */
    val serverRequireKey: Boolean = true,
    /** false = 127.0.0.1 only (default); true = all interfaces. */
    val serverBindAll: Boolean = false,
    /** Override request sampling/thinking/max_tokens with the server's own values. */
    val serverForceSettings: Boolean = false,
    /** How long a request may wait in the queue before the server answers 529. */
    val serverQueueTimeoutSec: Int = DEFAULT_SERVER_QUEUE_SEC
) {

    val cacheMode: CacheMode
        get() = when {
            cacheMb <= CACHE_OFF_MB -> CacheMode.OFF
            cacheGrow -> CacheMode.AUTO
            else -> CacheMode.FIXED
        }

    /** The chat's sampling as sent with every turn (needs no reload). */
    fun samplingOverride(): com.bigmoe.onedge.core.SamplingOverride = com.bigmoe.onedge.core.SamplingOverride(
        temperature = temperature, topP = topP, topK = topK, seed = seed,
        minP = minP, repeatPenalty = repeatPenalty, repeatLastN = repeatLastN,
        frequencyPenalty = frequencyPenalty, presencePenalty = presencePenalty
    )

    fun toLoadConfig(): LoadConfig = LoadConfig(
        nCtx = contextLength,
        // The chosen CPU cores fix the thread counts: one compute thread per core, decode and prefill each.
        nThreads = java.lang.Long.bitCount(com.bigmoe.onedge.core.CpuTopology.effective(cpuMask)).coerceIn(1, 32),
        nThreadsBatch = java.lang.Long.bitCount(com.bigmoe.onedge.core.CpuTopology.effective(cpuMaskPrefill)).coerceIn(1, 32),
        batchWidth = batchWidth,
        seed = seed,
        // Guess ahead works with any temperature: the engine verifies drafts by drawing with the same sampler
        // (session.cpp, accept loop), so the output follows the chosen temperature exactly.
        temperature = temperature,
        topP = topP,
        topK = topK,
        minP = minP,
        repeatPenalty = repeatPenalty,
        repeatLastN = repeatLastN,
        frequencyPenalty = frequencyPenalty,
        presencePenalty = presencePenalty,
        // The streaming/ordinary-load choice is made per model when it is opened (EngineController.loadModel).
        mmapBaseline = false,
        cacheMode = cacheMode,
        cacheMb = cacheMb.coerceAtLeast(0),
        cacheFloorMb = cacheFloorMb,
        cacheCeilMb = 0, // the old Auto ceiling; the growing cache has none
        ioThreads = ioThreads,
        oDirect = oDirect,
        overlap = overlap,
        ioTwoWave = ioTwoWave,
        denseWeights = denseWeights,
        rowStreamMb = rowStreamMb,
        nExpertUsed = nExpertUsed,
        dropColdPct = dropColdPct,
        dropRenorm = dropRenorm,
        dropInPrefill = dropInPrefill,
        substitutePct = substitutePct,
        prefetchLayers = prefetchLayers,
        predictPrefetch = predictPrefetch,
        predictSpecMax = predictSpecMax,
        predictionProbe = predictionProbe,
        routeAhead = routeAhead,
        cacheDiscardPct = cacheDiscardPct,
        rowStream = rowStream,
        loadAllExpertsForBenchmark = loadAllExpertsForBenchmark,
        releaseMmap = releaseMmap,
        spec = spec,
        draftMax = draftMax,
        mtpPMinPct = mtpPMinPct,
        metricsCsv = false, // per-token CSV retired: the performance log covers it
        npuPrefill = npuPrefill,
        npuLoaders = npuLoaders,
        npuMinTokens = npuMinTokens,
        npuRoutedPrefill = npuRoutedPrefill,
        npuRoutedFullPct = npuRoutedFullPct,
        ngramMinMatch = ngramMinMatch,
        ngramMaxMatch = ngramMaxMatch,
        decisionPrefixCache = decisionPrefixCache,
        forceCache = forceCache
    )

    companion object {
        /** Choices for [autoCoresMin]. */
        val AUTO_CORES_MIN = 2..8
    }
}

const val DEFAULT_TOOL_RESULT_CHARS = 3500

/** Tool rounds per answer. The old fixed limit was 6; an agent that installs a package, writes and runs a script needs more. */
const val DEFAULT_AGENT_MAX_STEPS = 20
const val MAX_AGENT_MAX_STEPS = 100
const val DEFAULT_SERVER_PORT = 8080
const val DEFAULT_SERVER_QUEUE_SEC = 60

/** True when a model loaded with [loaded] would behave differently after a reload with [settings]. */
/** The streaming-or-ordinary mode is chosen automatically per model, so it never counts as a changed setting. */
fun loadConfigDiffers(loaded: LoadConfig, settings: EngineSettings, ignoreSpec: Boolean = false): Boolean {
    // The KV cache type is a per-model choice (Models page), not part of the settings; leave it out of the comparison.
    // So is guess ahead when the model has its own ([ignoreSpec]). Sampling is sent with every chat turn
    // (EngineSettings.samplingOverride), so a changed temperature, penalty etc. never asks for a reload either.
    val desired = settings.toLoadConfig().copy(mmapBaseline = false, spec = if (ignoreSpec) SpecSource.OFF else settings.spec)
    val current = loaded.copy(
        mmapBaseline = false, kvCacheType = KvCacheType.F16, spec = if (ignoreSpec) SpecSource.OFF else loaded.spec,
        temperature = desired.temperature, topP = desired.topP, topK = desired.topK, seed = desired.seed,
        minP = desired.minP, repeatPenalty = desired.repeatPenalty, repeatLastN = desired.repeatLastN,
        frequencyPenalty = desired.frequencyPenalty, presencePenalty = desired.presencePenalty
    )
    return current != desired
}

class EngineSettingsDataStore(private val context: Context) {
    /**
     * Dense weights when none was chosen: under 16 GB of RAM Mmap (Android drops them under pressure and they are
     * read from the model file again; as Anon they went to swap, which on phones such as the S25 with RAM Plus lies on
     * flash and made decode crawl after the app was in the background), Anon from 16 GB on. A 16 GB device reports
     * about 15 GB total, so the line is drawn at 14 GiB.
     */
    private val deviceDenseDefault: DenseWeights by lazy {
        val total = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem
        }.getOrDefault(0L)
        if (total in 1 until 14L * 1024 * 1024 * 1024) DenseWeights.MMAP else DenseWeights.ANONYMOUS
    }


    private object Keys {
        val CONTEXT_LENGTH = intPreferencesKey("context_length")
        val THREAD_COUNT = intPreferencesKey("thread_count")
        val CPU_MASK = longPreferencesKey("cpu_mask")
        val CPU_MASK_PREFILL = longPreferencesKey("cpu_mask_prefill")
        val BATCH_THREAD_COUNT = intPreferencesKey("batch_thread_count")
        val BATCH_WIDTH = intPreferencesKey("batch_width")
        val TEMPERATURE = floatPreferencesKey("temperature")
        val TOP_P = floatPreferencesKey("top_p")
        val TOP_K = intPreferencesKey("top_k")
        val MIN_P = floatPreferencesKey("min_p")
        val REPEAT_PENALTY = floatPreferencesKey("repeat_penalty")
        val REPEAT_LAST_N = intPreferencesKey("repeat_last_n")
        val FREQUENCY_PENALTY = floatPreferencesKey("frequency_penalty")
        val PRESENCE_PENALTY = floatPreferencesKey("presence_penalty")
        val SEED = intPreferencesKey("sampling_seed")
        val CACHE_MB = intPreferencesKey("cache_mb_v2")
        val CACHE_FLOOR_MB = intPreferencesKey("cache_floor_mb")
        val CACHE_GROW_STEP_MB = intPreferencesKey("cache_grow_step_mb")
        val AUTO_CORES = booleanPreferencesKey("auto_cores")
        val AUTO_CORES_MAX_STATUS = intPreferencesKey("auto_cores_max_status")
        val AUTO_CORES_MIN = intPreferencesKey("auto_cores_min")
        val CACHE_GROW_EVERY_SEC = intPreferencesKey("cache_grow_every_sec")
        val CACHE_GROW_HEADROOM_MB = intPreferencesKey("cache_grow_headroom_mb")
        val CACHE_SHRINK_MIN_MB = intPreferencesKey("cache_shrink_min_mb")
        val CACHE_QUIET_SEC = intPreferencesKey("cache_quiet_sec")
        val CACHE_GROW = booleanPreferencesKey("cache_grow")
        val IO_THREADS = intPreferencesKey("io_threads")
        val O_DIRECT = booleanPreferencesKey("o_direct")
        val OVERLAP = booleanPreferencesKey("overlap")
        val IO_TWO_WAVE = booleanPreferencesKey("io_two_wave")
        val DENSE_WEIGHTS = stringPreferencesKey("dense_weights")
        val ROW_STREAM_MB = intPreferencesKey("row_stream_mb")
        val N_EXPERT_USED = intPreferencesKey("n_expert_used")
        val DROP_COLD_PCT = intPreferencesKey("drop_cold_pct")
        val DROP_RENORM = booleanPreferencesKey("drop_renorm")
        val DROP_IN_PREFILL = booleanPreferencesKey("drop_in_prefill")
        val SUBSTITUTE_PCT = intPreferencesKey("substitute_pct")
        val PREFETCH_LAYERS = intPreferencesKey("prefetch_layers")
        val CACHE_DISCARD_PCT = intPreferencesKey("cache_discard_pct")
        val PREDICT_PREFETCH = booleanPreferencesKey("predict_prefetch")
        val PREDICT_SPEC_MAX = intPreferencesKey("predict_spec_max")
        val PREDICTION_PROBE = booleanPreferencesKey("prediction_probe")
        val ROUTE_AHEAD = intPreferencesKey("route_ahead")
        val ROW_STREAM = booleanPreferencesKey("row_stream")
        val LOAD_ALL_EXPERTS = booleanPreferencesKey("load_all_experts_benchmark")
        val RELEASE_MMAP = booleanPreferencesKey("release_mmap")
        val SPEC = stringPreferencesKey("spec")
        val DRAFT_MAX = intPreferencesKey("draft_max")
        val MTP_P_MIN_PCT = intPreferencesKey("mtp_p_min_pct")
        val SEPARATE_MTP_DRAFT_ENABLED = booleanPreferencesKey("separate_mtp_draft_enabled")
        val KV_SNAPSHOTS = booleanPreferencesKey("kv_snapshots")
        val AUTO_COMPACT = booleanPreferencesKey("auto_compact_enabled")
        val AUTO_COMPACT_PCT = intPreferencesKey("auto_compact_threshold_pct")
        val NPU_PREFILL = booleanPreferencesKey("npu_prefill")
        val NPU_LOADERS = intPreferencesKey("npu_loaders")
        val NPU_MIN_TOKENS = intPreferencesKey("npu_min_tokens")
        val NPU_ROUTED = booleanPreferencesKey("npu_routed_prefill")
        val NPU_ROUTED_FULL_PCT = intPreferencesKey("npu_routed_full_pct")
        val NGRAM_MIN_MATCH = intPreferencesKey("ngram_min_match")
        val NGRAM_MAX_MATCH = intPreferencesKey("ngram_max_match")
        val DECISION_PREFIX_CACHE = stringPreferencesKey("decision_prefix_cache")
        val FORCE_CACHE = booleanPreferencesKey("force_cache")
        val THINKING = booleanPreferencesKey("thinking_enabled_v2")
        /** Only read, to turn the single prompt of older versions into a profile. */
        val SYSTEM_PROMPT = stringPreferencesKey("system_prompt")
        val SYSTEM_PROMPTS_JSON = stringPreferencesKey("system_prompts_json")
        val DEFAULT_SYSTEM_PROMPT_ID = stringPreferencesKey("default_system_prompt_id")
        val LOG_CAPTURE = booleanPreferencesKey("log_capture")
        val LOG_TO_FILE = booleanPreferencesKey("log_to_file")
        val WEB_SEARCH = booleanPreferencesKey("is_web_search_enabled")
        val WEB_SEARCH_MODE = stringPreferencesKey("web_search_mode")
        val WEB_SEARCH_RESULTS = intPreferencesKey("web_search_results")
        val INTERACTIVE_UI = booleanPreferencesKey("interactive_ui_enabled")
        val IMAGE_SEARCH_ENABLED = booleanPreferencesKey("image_search_enabled")
        val AUTO_IMAGE_SEARCH = booleanPreferencesKey("auto_image_search_after_web_search")
        val BIG_BROTHER = booleanPreferencesKey("big_brother_enabled")
        val BIG_BROTHER_SERVER = stringPreferencesKey("big_brother_server_id")
        val BIG_BROTHER_CHARS = intPreferencesKey("big_brother_answer_chars")
        val BIG_BROTHER_WHEN = stringPreferencesKey("big_brother_when")
        val TOOLS_FILES = booleanPreferencesKey("tools_files")
        val TOOLS_CODE = booleanPreferencesKey("tools_code")
        val TOOLS_UTILITIES = booleanPreferencesKey("tools_utilities")
        val TOOLS_HELP = booleanPreferencesKey("tools_help")
        val TOOLS_WIKI = booleanPreferencesKey("tools_wiki")
        val TOOLS_ASK_USER = booleanPreferencesKey("tools_ask_user")
        val TOOLS_EXTERNAL = booleanPreferencesKey("tools_external")
        val EXTERNAL_TOOLS_JSON = stringPreferencesKey("external_tools_json")
        val TOOL_RESULT_CHARS = intPreferencesKey("tool_result_chars")
        val THINK_AFTER_TOOLS = booleanPreferencesKey("think_after_tools")
        val TOOLS_TERMUX = booleanPreferencesKey("tools_termux")
        val AGENT_MAX_STEPS = intPreferencesKey("agent_max_steps")
        val AGENT_APPROVAL = stringPreferencesKey("agent_approval")
        val TOOL_CALL_GRAMMAR = booleanPreferencesKey("tool_call_grammar")
        val IMAGE_MAX_DIM = intPreferencesKey("image_max_dim")
        val VIDEO_FRAMES = intPreferencesKey("video_frames")
        val LAST_MMPROJ = stringPreferencesKey("last_mmproj_path")
        val BRAVE_API_KEY = stringPreferencesKey("brave_api_key")
        val SEARXNG_URL = stringPreferencesKey("searxng_url")
        val THEME_ID = stringPreferencesKey("theme_id")
        val VISUAL_STYLE = stringPreferencesKey("visual_style")
        val CUSTOM_PALETTES = stringPreferencesKey("custom_palettes")
        val LAST_MODEL = stringPreferencesKey("last_model_path")
        val AUTO_LOAD = booleanPreferencesKey("auto_load_last_model")
        val SERVER_ENABLED = booleanPreferencesKey("server_enabled")
        val SERVER_PORT = intPreferencesKey("server_port")
        val SERVER_API_KEY = stringPreferencesKey("server_api_key")
        val SERVER_REQUIRE_KEY = booleanPreferencesKey("server_require_key")
        val SERVER_BIND_ALL = booleanPreferencesKey("server_bind_all")
        val SERVER_FORCE = booleanPreferencesKey("server_force_settings")
        val SERVER_QUEUE_SEC = intPreferencesKey("server_queue_timeout_sec")
    }

    val settingsFlow: Flow<EngineSettings> = context.dataStore.data.map { p ->
        val d = EngineSettings()
        val profiles = SystemPromptProfile.resolve(p[Keys.SYSTEM_PROMPTS_JSON], p[Keys.SYSTEM_PROMPT])
        EngineSettings(
            contextLength = p[Keys.CONTEXT_LENGTH] ?: d.contextLength,
            threadCount = p[Keys.THREAD_COUNT] ?: d.threadCount,
            cpuMask = p[Keys.CPU_MASK] ?: d.cpuMask,
            cpuMaskPrefill = p[Keys.CPU_MASK_PREFILL] ?: d.cpuMaskPrefill,
            batchThreadCount = p[Keys.BATCH_THREAD_COUNT] ?: d.batchThreadCount,
            batchWidth = p[Keys.BATCH_WIDTH] ?: d.batchWidth,
            temperature = p[Keys.TEMPERATURE] ?: d.temperature,
            topP = p[Keys.TOP_P] ?: d.topP,
            topK = p[Keys.TOP_K] ?: d.topK,
            minP = p[Keys.MIN_P] ?: d.minP,
            repeatPenalty = p[Keys.REPEAT_PENALTY] ?: d.repeatPenalty,
            repeatLastN = p[Keys.REPEAT_LAST_N] ?: d.repeatLastN,
            frequencyPenalty = p[Keys.FREQUENCY_PENALTY] ?: d.frequencyPenalty,
            presencePenalty = p[Keys.PRESENCE_PENALTY] ?: d.presencePenalty,
            seed = p[Keys.SEED] ?: d.seed,
            // The old Auto (sized once at load, stored as -1) became the growing cache, opening at 3000 MiB.
            cacheMb = (p[Keys.CACHE_MB] ?: d.cacheMb).let { if (it == CACHE_AUTO_MB) 3000 else it },
            cacheGrow = p[Keys.CACHE_GROW] ?: (p[Keys.CACHE_MB] == CACHE_AUTO_MB),
            cacheFloorMb = p[Keys.CACHE_FLOOR_MB] ?: d.cacheFloorMb,
            cacheGrowStepMb = p[Keys.CACHE_GROW_STEP_MB] ?: d.cacheGrowStepMb,
            autoCores = p[Keys.AUTO_CORES] ?: d.autoCores,
            autoCoresMaxStatus = (p[Keys.AUTO_CORES_MAX_STATUS] ?: d.autoCoresMaxStatus).coerceIn(1, 4),
            autoCoresMin = (p[Keys.AUTO_CORES_MIN] ?: d.autoCoresMin).coerceIn(EngineSettings.AUTO_CORES_MIN),
            cacheGrowEverySec = p[Keys.CACHE_GROW_EVERY_SEC] ?: d.cacheGrowEverySec,
            cacheGrowHeadroomMb = p[Keys.CACHE_GROW_HEADROOM_MB] ?: d.cacheGrowHeadroomMb,
            cacheShrinkMinMb = p[Keys.CACHE_SHRINK_MIN_MB] ?: d.cacheShrinkMinMb,
            cacheQuietSec = p[Keys.CACHE_QUIET_SEC] ?: d.cacheQuietSec,
            ioThreads = p[Keys.IO_THREADS] ?: d.ioThreads,
            oDirect = p[Keys.O_DIRECT] ?: d.oDirect,
            overlap = p[Keys.OVERLAP] ?: d.overlap,
            ioTwoWave = p[Keys.IO_TWO_WAVE] ?: d.ioTwoWave,
            denseWeights = enumOrDefault(p[Keys.DENSE_WEIGHTS], deviceDenseDefault),
            rowStreamMb = p[Keys.ROW_STREAM_MB] ?: d.rowStreamMb,
            nExpertUsed = p[Keys.N_EXPERT_USED] ?: d.nExpertUsed,
            dropColdPct = p[Keys.DROP_COLD_PCT] ?: d.dropColdPct,
            dropRenorm = p[Keys.DROP_RENORM] ?: d.dropRenorm,
            dropInPrefill = p[Keys.DROP_IN_PREFILL] ?: d.dropInPrefill,
            substitutePct = p[Keys.SUBSTITUTE_PCT] ?: d.substitutePct,
            prefetchLayers = p[Keys.PREFETCH_LAYERS] ?: d.prefetchLayers,
            predictPrefetch = p[Keys.PREDICT_PREFETCH] ?: d.predictPrefetch,
            predictSpecMax = p[Keys.PREDICT_SPEC_MAX] ?: d.predictSpecMax,
            predictionProbe = p[Keys.PREDICTION_PROBE] ?: d.predictionProbe,
            routeAhead = p[Keys.ROUTE_AHEAD] ?: d.routeAhead,
            cacheDiscardPct = p[Keys.CACHE_DISCARD_PCT] ?: d.cacheDiscardPct,
            rowStream = p[Keys.ROW_STREAM] ?: d.rowStream,
            loadAllExpertsForBenchmark = p[Keys.LOAD_ALL_EXPERTS] ?: d.loadAllExpertsForBenchmark,
            releaseMmap = p[Keys.RELEASE_MMAP] ?: d.releaseMmap,
            spec = enumOrDefault(p[Keys.SPEC], d.spec),
            draftMax = p[Keys.DRAFT_MAX] ?: d.draftMax,
            mtpPMinPct = p[Keys.MTP_P_MIN_PCT] ?: d.mtpPMinPct,
            separateMtpDraftEnabled = p[Keys.SEPARATE_MTP_DRAFT_ENABLED] ?: d.separateMtpDraftEnabled,
            kvSnapshots = p[Keys.KV_SNAPSHOTS] ?: d.kvSnapshots,
            autoCompactEnabled = p[Keys.AUTO_COMPACT] ?: d.autoCompactEnabled,
            autoCompactThresholdPct = (p[Keys.AUTO_COMPACT_PCT] ?: d.autoCompactThresholdPct).coerceIn(
                com.bigmoe.onedge.core.Compaction.MIN_THRESHOLD_PCT, com.bigmoe.onedge.core.Compaction.MAX_THRESHOLD_PCT
            ),
            npuPrefill = p[Keys.NPU_PREFILL] ?: d.npuPrefill,
            npuLoaders = p[Keys.NPU_LOADERS] ?: d.npuLoaders,
            npuMinTokens = p[Keys.NPU_MIN_TOKENS] ?: d.npuMinTokens,
            npuRoutedPrefill = p[Keys.NPU_ROUTED] ?: d.npuRoutedPrefill,
            npuRoutedFullPct = p[Keys.NPU_ROUTED_FULL_PCT] ?: d.npuRoutedFullPct,
            ngramMinMatch = p[Keys.NGRAM_MIN_MATCH] ?: d.ngramMinMatch,
            ngramMaxMatch = p[Keys.NGRAM_MAX_MATCH] ?: d.ngramMaxMatch,
            decisionPrefixCache = enumOrDefault(p[Keys.DECISION_PREFIX_CACHE], d.decisionPrefixCache),
            forceCache = p[Keys.FORCE_CACHE] ?: d.forceCache,
            maxTokens = -1,
            thinkingEnabled = p[Keys.THINKING] ?: d.thinkingEnabled,
            systemPrompt = SystemPromptProfile.pick(profiles, p[Keys.DEFAULT_SYSTEM_PROMPT_ID])?.prompt ?: d.systemPrompt,
            systemPromptId = SystemPromptProfile.pick(profiles, p[Keys.DEFAULT_SYSTEM_PROMPT_ID])?.id ?: "",
            systemPrompts = profiles,
            logCapture = p[Keys.LOG_CAPTURE] ?: d.logCapture,
            logToFile = p[Keys.LOG_TO_FILE] ?: d.logToFile,
            defaultSystemPromptId = p[Keys.DEFAULT_SYSTEM_PROMPT_ID] ?: "",
            isWebSearchEnabled = p[Keys.WEB_SEARCH] ?: d.isWebSearchEnabled,
            webSearchMode = enumOrDefault(p[Keys.WEB_SEARCH_MODE], d.webSearchMode),
            webSearchResults = p[Keys.WEB_SEARCH_RESULTS] ?: d.webSearchResults,
            interactiveUiEnabled = p[Keys.INTERACTIVE_UI] ?: d.interactiveUiEnabled,
            imageSearchEnabled = p[Keys.IMAGE_SEARCH_ENABLED] ?: d.imageSearchEnabled,
            autoImageSearchAfterWebSearch = p[Keys.AUTO_IMAGE_SEARCH] ?: d.autoImageSearchAfterWebSearch,
            bigBrotherEnabled = p[Keys.BIG_BROTHER] ?: d.bigBrotherEnabled,
            bigBrotherServerIds = p[Keys.BIG_BROTHER_SERVER]?.split(',')?.filter { it.isNotBlank() } ?: d.bigBrotherServerIds,
            bigBrotherAnswerChars = p[Keys.BIG_BROTHER_CHARS] ?: d.bigBrotherAnswerChars,
            bigBrotherWhen = enumOrDefault(p[Keys.BIG_BROTHER_WHEN], d.bigBrotherWhen),
            toolsFilesEnabled = p[Keys.TOOLS_FILES] ?: d.toolsFilesEnabled,
            toolsCodeEnabled = p[Keys.TOOLS_CODE] ?: d.toolsCodeEnabled,
            toolsUtilitiesEnabled = p[Keys.TOOLS_UTILITIES] ?: d.toolsUtilitiesEnabled,
            toolsHelpEnabled = p[Keys.TOOLS_HELP] ?: d.toolsHelpEnabled,
            toolsWikiEnabled = p[Keys.TOOLS_WIKI] ?: d.toolsWikiEnabled,
            toolsAskUserEnabled = p[Keys.TOOLS_ASK_USER] ?: d.toolsAskUserEnabled,
            toolsExternalEnabled = p[Keys.TOOLS_EXTERNAL] ?: d.toolsExternalEnabled,
            externalToolsJson = p[Keys.EXTERNAL_TOOLS_JSON] ?: d.externalToolsJson,
            toolResultChars = p[Keys.TOOL_RESULT_CHARS] ?: d.toolResultChars,
            thinkAfterTools = p[Keys.THINK_AFTER_TOOLS] ?: d.thinkAfterTools,
            toolsTermuxEnabled = p[Keys.TOOLS_TERMUX] ?: d.toolsTermuxEnabled,
            agentMaxSteps = (p[Keys.AGENT_MAX_STEPS] ?: d.agentMaxSteps).coerceIn(1, MAX_AGENT_MAX_STEPS),
            agentApproval = enumOrDefault(p[Keys.AGENT_APPROVAL], d.agentApproval),
            toolCallGrammar = p[Keys.TOOL_CALL_GRAMMAR] ?: d.toolCallGrammar,
            imageMaxDim = p[Keys.IMAGE_MAX_DIM] ?: d.imageMaxDim,
            videoFrames = p[Keys.VIDEO_FRAMES] ?: d.videoFrames,
            lastMmprojPath = p[Keys.LAST_MMPROJ] ?: d.lastMmprojPath,
            braveApiKey = p[Keys.BRAVE_API_KEY] ?: d.braveApiKey,
            searxngUrl = p[Keys.SEARXNG_URL] ?: d.searxngUrl,
            themeId = p[Keys.THEME_ID] ?: d.themeId,
            visualStyle = runCatching { AppVisualStyle.valueOf(p[Keys.VISUAL_STYLE] ?: d.visualStyle.name) }.getOrDefault(d.visualStyle),
            customPalettesJson = p[Keys.CUSTOM_PALETTES] ?: d.customPalettesJson,
            lastModelPath = p[Keys.LAST_MODEL] ?: d.lastModelPath,
            autoLoadLastModel = p[Keys.AUTO_LOAD] ?: d.autoLoadLastModel,
            serverEnabled = p[Keys.SERVER_ENABLED] ?: d.serverEnabled,
            serverPort = p[Keys.SERVER_PORT] ?: d.serverPort,
            serverApiKey = p[Keys.SERVER_API_KEY] ?: d.serverApiKey,
            serverRequireKey = p[Keys.SERVER_REQUIRE_KEY] ?: d.serverRequireKey,
            serverBindAll = p[Keys.SERVER_BIND_ALL] ?: d.serverBindAll,
            serverForceSettings = p[Keys.SERVER_FORCE] ?: d.serverForceSettings,
            serverQueueTimeoutSec = p[Keys.SERVER_QUEUE_SEC] ?: d.serverQueueTimeoutSec
        )
    }

    private suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        context.dataStore.edit { it[key] = value }
    }

    // ---- engine ----
    // ---- export / import ----
    /**
     * Every stored setting as JSON (name, type, value), for a backup or another device. Left out: the last model and
     * projector paths (they belong to this device's files) and the API keys (a file is easily shared).
     */
    suspend fun exportJson(): String {
        val values = JSONObject()
        for ((key, v) in context.dataStore.data.first().asMap()) {
            if (key.name in EXPORT_SKIP) continue
            val o = JSONObject()
            when (v) {
                is Boolean -> o.put("t", "b").put("v", v)
                is Int -> o.put("t", "i").put("v", v)
                is Long -> o.put("t", "l").put("v", v)
                is Float -> o.put("t", "f").put("v", v.toDouble())
                is Double -> o.put("t", "d").put("v", v)
                is String -> o.put("t", "s").put("v", v)
                is Set<*> -> o.put("t", "ss").put("v", JSONArray(v.map { it.toString() }))
                else -> continue
            }
            values.put(key.name, o)
        }
        return JSONObject().put("format", EXPORT_FORMAT).put("version", 1).put("settings", values).toString(2)
    }

    /** Writes the settings of an [exportJson] file; settings not in the file stay as they are. Returns how many. */
    suspend fun importJson(text: String): Int {
        val root = JSONObject(text)
        require(root.optString("format") == EXPORT_FORMAT) { "This is not a BigMoeOnEdge² settings file." }
        val values = root.getJSONObject("settings")
        var n = 0
        context.dataStore.edit { p ->
            for (name in values.keys()) {
                if (name in EXPORT_SKIP) continue
                val o = values.optJSONObject(name) ?: continue
                when (o.optString("t")) {
                    "b" -> p[booleanPreferencesKey(name)] = o.getBoolean("v")
                    "i" -> p[intPreferencesKey(name)] = o.getInt("v")
                    "l" -> p[longPreferencesKey(name)] = o.getLong("v")
                    "f" -> p[floatPreferencesKey(name)] = o.getDouble("v").toFloat()
                    "d" -> p[androidx.datastore.preferences.core.doublePreferencesKey(name)] = o.getDouble("v")
                    "s" -> p[stringPreferencesKey(name)] = o.getString("v")
                    "ss" -> {
                        val a = o.getJSONArray("v")
                        p[androidx.datastore.preferences.core.stringSetPreferencesKey(name)] = (0 until a.length()).map { a.getString(it) }.toSet()
                    }
                    else -> continue
                }
                n++
            }
        }
        return n
    }

    suspend fun updateContextLength(v: Int) = set(Keys.CONTEXT_LENGTH, v.coerceAtLeast(1))
    suspend fun updateThreadCount(v: Int) = set(Keys.THREAD_COUNT, v.coerceIn(1, 32))
    suspend fun updateCpuMask(v: Long) = set(Keys.CPU_MASK, v)
    suspend fun updateCpuMaskPrefill(v: Long) = set(Keys.CPU_MASK_PREFILL, v)
    suspend fun updateBatchThreadCount(v: Int) = set(Keys.BATCH_THREAD_COUNT, v.coerceIn(1, 32))
    suspend fun updateBatchWidth(v: Int) = set(Keys.BATCH_WIDTH, v.coerceIn(32, 8192))
    suspend fun updateTemperature(v: Float) = set(Keys.TEMPERATURE, v.coerceIn(0f, 2f))
    suspend fun updateTopP(v: Float) = set(Keys.TOP_P, v.coerceIn(0.01f, 1f))
    suspend fun updateTopK(v: Int) = set(Keys.TOP_K, v.coerceIn(0, 200))
    suspend fun updateMinP(v: Float) = set(Keys.MIN_P, v.coerceIn(0f, 1f))
    suspend fun updateRepeatPenalty(v: Float) = set(Keys.REPEAT_PENALTY, v.coerceIn(0.5f, 2f))
    suspend fun updateRepeatLastN(v: Int) = set(Keys.REPEAT_LAST_N, v.coerceIn(-1, 8192))
    suspend fun updateFrequencyPenalty(v: Float) = set(Keys.FREQUENCY_PENALTY, v.coerceIn(-2f, 2f))
    suspend fun updatePresencePenalty(v: Float) = set(Keys.PRESENCE_PENALTY, v.coerceIn(-2f, 2f))
    suspend fun updateSeed(v: Int) = set(Keys.SEED, v.coerceAtLeast(-1))
    /** Copies [preset] into the global decoding values in one write (the seed stays). */
    suspend fun applySamplingPreset(preset: com.bigmoe.onedge.core.SamplingPreset) {
        context.dataStore.edit { p ->
            p[Keys.TEMPERATURE] = preset.temperature
            p[Keys.TOP_P] = preset.topP
            p[Keys.TOP_K] = preset.topK
            p[Keys.MIN_P] = preset.minP
            p[Keys.REPEAT_PENALTY] = preset.repeatPenalty
            p[Keys.REPEAT_LAST_N] = preset.repeatLastN
            p[Keys.FREQUENCY_PENALTY] = preset.frequencyPenalty
            p[Keys.PRESENCE_PENALTY] = preset.presencePenalty
        }
    }
    suspend fun updateCacheMb(v: Int) = set(Keys.CACHE_MB, v.coerceAtLeast(0))
    suspend fun updateCacheGrow(v: Boolean) = set(Keys.CACHE_GROW, v)
    suspend fun updateCacheFloorMb(v: Int) = set(Keys.CACHE_FLOOR_MB, v.coerceAtLeast(0))
    suspend fun updateAutoCores(v: Boolean) = set(Keys.AUTO_CORES, v)
    suspend fun updateAutoCoresMaxStatus(v: Int) = set(Keys.AUTO_CORES_MAX_STATUS, v.coerceIn(1, 4))
    suspend fun updateAutoCoresMin(v: Int) = set(Keys.AUTO_CORES_MIN, v.coerceIn(EngineSettings.AUTO_CORES_MIN))
    suspend fun updateCacheGrowStepMb(v: Int) = set(Keys.CACHE_GROW_STEP_MB, v.coerceIn(16, 2000))
    suspend fun updateCacheGrowEverySec(v: Int) = set(Keys.CACHE_GROW_EVERY_SEC, v.coerceIn(2, 120))
    suspend fun updateCacheGrowHeadroomMb(v: Int) = set(Keys.CACHE_GROW_HEADROOM_MB, v.coerceIn(0, 4000))
    suspend fun updateCacheShrinkMinMb(v: Int) = set(Keys.CACHE_SHRINK_MIN_MB, v.coerceIn(16, 4000))
    suspend fun updateCacheQuietSec(v: Int) = set(Keys.CACHE_QUIET_SEC, v.coerceIn(0, 600))
    suspend fun updateIoThreads(v: Int) = set(Keys.IO_THREADS, v.coerceIn(1, 8))
    suspend fun updateODirect(v: Boolean) = set(Keys.O_DIRECT, v)
    suspend fun updateOverlap(v: Boolean) = set(Keys.OVERLAP, v)
    suspend fun updateIoTwoWave(v: Boolean) = set(Keys.IO_TWO_WAVE, v)
    suspend fun updateDenseWeights(v: DenseWeights) = set(Keys.DENSE_WEIGHTS, v.name)
    suspend fun updateRowStreamMb(v: Int) = set(Keys.ROW_STREAM_MB, v.coerceIn(16, 4096))
    suspend fun updateNExpertUsed(v: Int) = set(Keys.N_EXPERT_USED, v.coerceAtLeast(0))
    suspend fun updateDropColdPct(v: Int) = set(Keys.DROP_COLD_PCT, v.coerceIn(0, 100))
    suspend fun updateDropRenorm(v: Boolean) = set(Keys.DROP_RENORM, v)
    suspend fun updateDropInPrefill(v: Boolean) = set(Keys.DROP_IN_PREFILL, v)
    suspend fun updateSubstitutePct(v: Int) = set(Keys.SUBSTITUTE_PCT, v.coerceIn(0, 100))
    suspend fun updatePrefetchLayers(v: Int) = set(Keys.PREFETCH_LAYERS, v.coerceIn(0, 8))
    suspend fun updateCacheDiscardPct(v: Int) = set(Keys.CACHE_DISCARD_PCT, v.coerceIn(0, 100))
    suspend fun updatePredictPrefetch(v: Boolean) = set(Keys.PREDICT_PREFETCH, v)
    suspend fun updatePredictSpecMax(v: Int) = set(Keys.PREDICT_SPEC_MAX, v.coerceIn(0, 8))
    suspend fun updatePredictionProbe(v: Boolean) = set(Keys.PREDICTION_PROBE, v)
    suspend fun updateRouteAhead(v: Int) = set(Keys.ROUTE_AHEAD, v.coerceIn(0, 8))
    suspend fun updateRowStream(v: Boolean) = set(Keys.ROW_STREAM, v)
    suspend fun updateLoadAllExpertsForBenchmark(v: Boolean) = set(Keys.LOAD_ALL_EXPERTS, v)
    suspend fun updateReleaseMmap(v: Boolean) = set(Keys.RELEASE_MMAP, v)
    suspend fun updateSpec(v: SpecSource) = set(Keys.SPEC, v.name)
    suspend fun updateDraftMax(v: Int) = set(Keys.DRAFT_MAX, v.coerceIn(1, 8))
    suspend fun updateMtpPMinPct(v: Int) = set(Keys.MTP_P_MIN_PCT, v.coerceIn(0, 100))
    suspend fun updateSeparateMtpDraftEnabled(v: Boolean) = set(Keys.SEPARATE_MTP_DRAFT_ENABLED, v)
    suspend fun updateKvSnapshots(v: Boolean) = set(Keys.KV_SNAPSHOTS, v)
    suspend fun updateAutoCompactEnabled(v: Boolean) = set(Keys.AUTO_COMPACT, v)
    suspend fun updateAutoCompactThresholdPct(v: Int) = set(
        Keys.AUTO_COMPACT_PCT,
        v.coerceIn(com.bigmoe.onedge.core.Compaction.MIN_THRESHOLD_PCT, com.bigmoe.onedge.core.Compaction.MAX_THRESHOLD_PCT)
    )
    suspend fun updateNpuPrefill(v: Boolean) = set(Keys.NPU_PREFILL, v)
    suspend fun updateNpuLoaders(v: Int) = set(Keys.NPU_LOADERS, v.coerceIn(1, 16))
    suspend fun updateNpuMinTokens(v: Int) = set(Keys.NPU_MIN_TOKENS, v.coerceIn(2, 2048))
    suspend fun updateNpuRoutedPrefill(v: Boolean) = set(Keys.NPU_ROUTED, v)
    suspend fun updateNpuRoutedFullPct(v: Int) = set(Keys.NPU_ROUTED_FULL_PCT, v.coerceIn(1, 100))
    suspend fun updateNgramMinMatch(v: Int) = set(Keys.NGRAM_MIN_MATCH, v.coerceIn(1, 64))
    suspend fun updateNgramMaxMatch(v: Int) = set(Keys.NGRAM_MAX_MATCH, v.coerceIn(1, 64))
    suspend fun updateDecisionPrefixCache(v: DecisionPrefixCache) = set(Keys.DECISION_PREFIX_CACHE, v.name)
    suspend fun updateForceCache(v: Boolean) = set(Keys.FORCE_CACHE, v)

    // ---- per request ----
    suspend fun updateThinkingEnabled(v: Boolean) = set(Keys.THINKING, v)

    /**
     * Changes the list of system prompts in one transaction, so two edits (name and text are saved separately, a
     * moment apart) never overwrite each other. The first change also stores what the old single prompt became.
     */
    suspend fun editSystemPrompts(change: (List<SystemPromptProfile>) -> List<SystemPromptProfile>) {
        context.dataStore.edit { p ->
            val before = SystemPromptProfile.resolve(p[Keys.SYSTEM_PROMPTS_JSON], p[Keys.SYSTEM_PROMPT])
            val after = change(before)
            p[Keys.SYSTEM_PROMPTS_JSON] = SystemPromptProfile.encode(after)
            // Keep the default valid: the first profile ever made is the default, a deleted default falls back.
            val def = p[Keys.DEFAULT_SYSTEM_PROMPT_ID]
            if (after.none { it.id == def }) {
                val next = after.firstOrNull()?.id
                if (next != null) p[Keys.DEFAULT_SYSTEM_PROMPT_ID] = next else p.remove(Keys.DEFAULT_SYSTEM_PROMPT_ID)
            }
        }
    }

    suspend fun updateDefaultSystemPromptId(id: String) = set(Keys.DEFAULT_SYSTEM_PROMPT_ID, id)
    suspend fun updateLogCapture(v: Boolean) = set(Keys.LOG_CAPTURE, v)
    suspend fun updateLogToFile(v: Boolean) = set(Keys.LOG_TO_FILE, v)
    suspend fun updateWebSearchEnabled(v: Boolean) = set(Keys.WEB_SEARCH, v)
    suspend fun updateWebSearchMode(v: WebSearchMode) = set(Keys.WEB_SEARCH_MODE, v.name)
    suspend fun updateWebSearchResults(v: Int) = set(Keys.WEB_SEARCH_RESULTS, v)
    suspend fun updateInteractiveUiEnabled(v: Boolean) = set(Keys.INTERACTIVE_UI, v)
    suspend fun updateImageSearchEnabled(v: Boolean) = set(Keys.IMAGE_SEARCH_ENABLED, v)
    suspend fun updateAutoImageSearchAfterWebSearch(v: Boolean) = set(Keys.AUTO_IMAGE_SEARCH, v)
    suspend fun updateBigBrotherEnabled(v: Boolean) = set(Keys.BIG_BROTHER, v)
    suspend fun updateBigBrotherServerIds(v: List<String>) = set(Keys.BIG_BROTHER_SERVER, v.distinct().joinToString(","))
    suspend fun updateBigBrotherAnswerChars(v: Int) = set(Keys.BIG_BROTHER_CHARS, v)
    suspend fun updateBigBrotherWhen(v: com.bigmoe.onedge.tools.BigBrotherWhen) = set(Keys.BIG_BROTHER_WHEN, v.name)
    suspend fun updateToolsFilesEnabled(v: Boolean) = set(Keys.TOOLS_FILES, v)
    suspend fun updateToolsCodeEnabled(v: Boolean) = set(Keys.TOOLS_CODE, v)
    suspend fun updateToolsUtilitiesEnabled(v: Boolean) = set(Keys.TOOLS_UTILITIES, v)
    suspend fun updateToolsHelpEnabled(v: Boolean) = set(Keys.TOOLS_HELP, v)
    suspend fun updateToolsWikiEnabled(v: Boolean) = set(Keys.TOOLS_WIKI, v)
    suspend fun updateToolsAskUserEnabled(v: Boolean) = set(Keys.TOOLS_ASK_USER, v)
    suspend fun updateToolsExternalEnabled(v: Boolean) = set(Keys.TOOLS_EXTERNAL, v)
    suspend fun updateExternalToolsJson(v: String) = set(Keys.EXTERNAL_TOOLS_JSON, v)
    suspend fun updateToolResultChars(v: Int) = set(Keys.TOOL_RESULT_CHARS, v.coerceIn(500, 20_000))
    suspend fun updateThinkAfterTools(v: Boolean) = set(Keys.THINK_AFTER_TOOLS, v)
    suspend fun updateToolsTermuxEnabled(v: Boolean) = set(Keys.TOOLS_TERMUX, v)
    suspend fun updateAgentMaxSteps(v: Int) = set(Keys.AGENT_MAX_STEPS, v.coerceIn(1, MAX_AGENT_MAX_STEPS))
    suspend fun updateAgentApproval(v: AgentApproval) = set(Keys.AGENT_APPROVAL, v.name)
    suspend fun updateToolCallGrammar(v: Boolean) = set(Keys.TOOL_CALL_GRAMMAR, v)
    suspend fun updateImageMaxDim(v: Int) = set(Keys.IMAGE_MAX_DIM, v.coerceIn(224, 1344))
    suspend fun updateVideoFrames(v: Int) = set(Keys.VIDEO_FRAMES, v.coerceIn(1, 16))
    suspend fun updateLastMmprojPath(v: String) = set(Keys.LAST_MMPROJ, v)
    suspend fun updateBraveApiKey(v: String) = set(Keys.BRAVE_API_KEY, v)
    suspend fun updateSearxngUrl(v: String) = set(Keys.SEARXNG_URL, v)

    // ---- app ----
    suspend fun updateThemeId(v: String) = set(Keys.THEME_ID, v)
    suspend fun updateVisualStyle(v: AppVisualStyle) = set(Keys.VISUAL_STYLE, v.name)
    suspend fun updateCustomPalettesJson(v: String) = set(Keys.CUSTOM_PALETTES, v)
    suspend fun updateLastModelPath(v: String) = set(Keys.LAST_MODEL, v)
    suspend fun updateAutoLoadLastModel(v: Boolean) = set(Keys.AUTO_LOAD, v)

    // ---- local API server ----
    suspend fun updateServerEnabled(v: Boolean) = set(Keys.SERVER_ENABLED, v)
    suspend fun updateServerPort(v: Int) = set(Keys.SERVER_PORT, v.coerceIn(1024, 65535))
    suspend fun updateServerApiKey(v: String) = set(Keys.SERVER_API_KEY, v.trim())
    suspend fun updateServerRequireKey(v: Boolean) = set(Keys.SERVER_REQUIRE_KEY, v)
    suspend fun updateServerBindAll(v: Boolean) = set(Keys.SERVER_BIND_ALL, v)
    suspend fun updateServerForceSettings(v: Boolean) = set(Keys.SERVER_FORCE, v)
    suspend fun updateServerQueueTimeoutSec(v: Int) = set(Keys.SERVER_QUEUE_SEC, v.coerceIn(1, 600))
}

private inline fun <reified E : Enum<E>> enumOrDefault(name: String?, default: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: default
