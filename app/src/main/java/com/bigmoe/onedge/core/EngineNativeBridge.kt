package com.bigmoe.onedge.core

/**
 * Receives events from native-bridge.cpp's nativeGenerate(). Both methods are invoked from the native
 * thread that called nativeGenerate() (i.e. the IO thread running the generation), never concurrently.
 *
 * All text arrives as raw UTF-8 bytes: native code never builds a jstring, because JNI's *modified*
 * UTF-8 cannot represent emoji and would mangle any multi-byte character split across tokens.
 * Decode with [decodeUtf8].
 */
interface NativeGenerationCallback {
    /**
     * Called once for every confirmed generated token. The visible answer/reasoning deltas may both be
     * empty for a hidden/special token; progress accounting must still count that callback. Deltas always
     * end on a complete UTF-8 character. [contextUsed] is the context the turn occupies after this token
     * (prompt + tokens generated so far), so the UI can show it filling up live.
     * @return true to continue, false to cancel the generation.
     */
    fun onToken(answerDelta: ByteArray, reasoningDelta: ByteArray, contextUsed: Int): Boolean

    /**
     * Always called exactly once, last. [answer]/[reasoning] are the authoritative complete texts
     * (chat-template aware). [cacheHitPct] is -1 when the expert cache is off.
     */
    fun onFinished(
        ok: Boolean,
        cancelled: Boolean,
        error: ByteArray,
        answer: ByteArray,
        reasoning: ByteArray,
        nGenerated: Int,
        nPrompt: Int,
        nPast: Int,
        tokensPerSecond: Double,
        prefillSeconds: Double,
        cacheHitPct: Double
    )
}

/**
 * Receives events from native-bridge.cpp's nativeGenerateChat() (the local API server's path). Same threading and
 * UTF-8 rules as [NativeGenerationCallback]. The parameter order of [onFinished] is the JNI signature
 * "(ZZ[B[B[B[[B[B[BIIIIDDD)V" in native-bridge.cpp; do not reorder.
 */
interface NativeChatCallback {
    /** Once per confirmed token. Deltas may both be empty. Return false to cancel. */
    fun onToken(answerDelta: ByteArray, reasoningDelta: ByteArray): Boolean

    /**
     * Always called exactly once, last. [toolCalls] is flat: id0, name0, arguments0, id1, ... ([id] may be empty).
     * [stopReason] is "end_turn" | "max_tokens" | "stop_sequence" | "tool_use" (empty on failure).
     * [nPromptTotal] is the rendered prompt length, [nReused] how much of it was already in the KV.
     */
    fun onFinished(
        ok: Boolean,
        cancelled: Boolean,
        error: ByteArray,
        answer: ByteArray,
        reasoning: ByteArray,
        toolCalls: Array<ByteArray>,
        stopReason: ByteArray,
        stopSequence: ByteArray,
        nGenerated: Int,
        nPromptTotal: Int,
        nReused: Int,
        nPast: Int,
        tokensPerSecond: Double,
        prefillSeconds: Double,
        cacheHitPct: Double
    )
}

/**
 * Loads the engine build that fits this CPU. The NPU APK carries it twice: `onedge-engine` for every arm64 phone
 * since about 2018, and `onedge-engine-i8mm`, whose int8 matrix kernels (Snapdragon 8 Gen 1 and later) read prompts
 * faster on the CPU. The i8mm one would crash on an older CPU, so it is loaded only where every core reports the
 * feature; an APK without it (the CPU-only build) falls back to the plain engine.
 */
private fun loadEngineLibrary() {
    if (cpuHasI8mm()) {
        try {
            System.loadLibrary("onedge-engine-i8mm")
            engineBuild = "i8mm"
            return
        } catch (_: UnsatisfiedLinkError) {
            // not in this APK
        }
    }
    System.loadLibrary("onedge-engine")
    engineBuild = "base"
}

/** Which of the two engine builds was loaded ("i8mm" or "base"), null before the first use; for the performance log. */
@Volatile internal var engineBuild: String? = null
    private set

/** True when every core's "Features" line in /proc/cpuinfo lists i8mm. */
internal fun cpuHasI8mm(cpuInfo: String = runCatching { java.io.File("/proc/cpuinfo").readText() }.getOrDefault("")): Boolean {
    val features = cpuInfo.lineSequence().filter { it.startsWith("Features") }.toList()
    return features.isNotEmpty() && features.all { line -> line.substringAfter(':').split(' ', '\t').contains("i8mm") }
}

/** The JNI surface. Function names are bound to native-bridge.cpp by name; do not rename. */
class EngineNativeBridge {

    init {
        loadEngineLibrary()
    }

    /**
     * Blocking (tens of seconds for big models). Returns an EMPTY array on success, else the error text.
     * [ints]/[floats] are LoadConfig.toIntArray()/toFloatArray(); [csvPath] is empty for "no metrics CSV".
     */
    external fun nativeLoadModel(
        modelPath: ByteArray,
        ints: IntArray,
        floats: FloatArray,
        csvPath: ByteArray,
        mmprojPath: ByteArray,
        draftPath: ByteArray,
        loraPath: ByteArray,
        loraScale: Float
    ): ByteArray

    /**
     * The CPU cores (bit i = cpu i) the engine's compute threads run on: [decode] for single-token graphs, [prefill]
     * for batched (prompt) graphs; 0 = Android decides. Applies from the next graph computed.
     */
    /** The engine's version (the CMake project version), e.g. "0.28.2". */
    external fun nativeEngineVersion(): String

    /** The engine figures of the last generation as JSON ("" before the first one), for the performance log. */
    external fun nativeLastRunJson(): String

    external fun nativeSetCpuMasks(decode: Long, prefill: Long)

    /** Compute threads of the loaded session (decode, prompt), from the next graph on. Only between generations. */
    external fun nativeSetThreads(decode: Int, prefill: Int)

    /** Expert-cache budget of the loaded session in MiB (evicts down to it now). Only between generations. */
    external fun nativeSetCacheBudget(mib: Int)
    external fun nativeRequestCacheBudget(mib: Int)
    /** Any time: thread counts and cores the engine takes between two tokens, or at the next generation's start. */
    external fun nativeRequestCores(decode: Int, prefill: Int, decodeMask: Long, prefillMask: Long)
    /** [tokens emitted, decode ns, core requests taken] summed over all answers of the loaded session; null without. */
    external fun nativeLiveDecode(): LongArray?
    external fun nativeCacheMib(): IntArray?

    /** Asks a running [nativeLoadModel] to give up (true), or clears the request before a load (false). Never blocks. */
    external fun nativeCancelLoad(requested: Boolean)

    /**
     * KV snapshot on disk: writes the running chat's context state to files under [prefix] (UTF-8 path without
     * extension). Returns the tokens it stands for, 0 when nothing was saved. Only between generations.
     */
    external fun nativeSaveKv(prefix: ByteArray): Int

    /** Loads a snapshot written by [nativeSaveKv]; the caller then replays the chat. 0 = not loaded (context kept or empty). */
    external fun nativeLoadKv(prefix: ByteArray): Int

    /** Tokens of the running chat the context holds; 0 while generating or when there is nothing to snapshot. */
    external fun nativeKvTokens(): Int

    /** Drops the context the engine holds; the next turn replays with a full prefill. False while generating. */
    external fun nativeForgetKv(): Boolean

    /** The CPU cores Android lets this app use (bit i = cpu i); 0 when it cannot be read. */
    external fun nativeAllowedCpus(): Long

    /**
     * How far the running [nativeLoadModel] has got: step * 1000 + permille within the step (steps in
     * [LoadStep]); 0 before a load reported anything. Lock-free, safe to poll from any thread during a load.
     */
    external fun nativeLoadProgress(): Int

    /** Bit 0: expert-ready hook; bit 1: multimodal; bit 2: HTP backend runtime probe succeeded. */
    external fun nativeCapabilities(): Int

    /**
     * Copies stderr (llama.cpp's log, the engine's "bmoe:" lines) into an in-memory ring for the Log page. Idempotent.
     * [path], when not null, is a log file every line is appended to as soon as it arrives (see [LogFiles]).
     */
    external fun nativeLogStart(path: String?)

    /** Puts the original stderr back; the lines already kept stay. */
    external fun nativeLogStop()

    /**
     * UTF-8 text: first line = number of the newest log line, then every line after [after] (0 = all that are kept),
     * one per line.
     */
    external fun nativeLogRead(after: Long): ByteArray

    external fun nativeLogClear()

    /** Adds one line of the app's own to the log (ring and, when open, the file), stamped like the others. */
    external fun nativeLogNote(line: String)

    /** Detailed runtime diagnosis; Available does not by itself prove model operations ran on HTP. */
    external fun nativeNpuStatus(): ByteArray

    /** "key=value\n" lines: arch, n_ctx, n_expert_used, load_seconds, think_control, overlap, streaming, vision. */
    external fun nativeModelInfo(): ByteArray

    /**
     * Blocking generation. [system] and [historyFlat] ([role0, content0, role1, content1, ...]) are only
     * used when [clearKv] is true. [maxTokens] <= 0 means "fill the remaining context".
     */
    /** Thinking effort ("low", "high", "xhigh" …; "" = the template's default) for the next generate calls. */
    external fun nativeSetReasoningEffort(effort: ByteArray)

    external fun nativeGenerate(
        system: ByteArray,
        historyFlat: Array<ByteArray>,
        prompt: ByteArray,
        maxTokens: Int,
        clearKv: Boolean,
        think: Boolean,
        imageDims: IntArray,
        imageData: Array<ByteArray>,
        /** UTF-8 GBNF, empty = no tool-call grammar. */
        toolGrammar: ByteArray,
        /** UTF-8 literal word that switches the lazy grammar on (e.g. "<tool_call>"). */
        toolGrammarTrigger: ByteArray,
        /** false = the sampler fixed at load; true = the values below for this turn. */
        overrideSampling: Boolean,
        temperature: Float,
        topP: Float,
        topK: Int,
        seed: Int,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        frequencyPenalty: Float,
        presencePenalty: Float,
        callback: NativeGenerationCallback
    ): Boolean

    /**
     * Blocking, stateless chat generation (patch 0004). [messagesJson] is an OpenAI-format messages array,
     * [toolsJson] an OpenAI `tools` array or empty, [toolChoice] "", "auto", "required" or "none". The engine reuses
     * whatever KV prefix the previous request left behind. [maxTokens] <= 0 = as much as the context allows.
     * When [overrideSampling] is false, [temperature]/[topP]/[topK]/[seed] are ignored (the session's own sampler is used).
     */
    external fun nativeGenerateChat(
        messagesJson: ByteArray,
        toolsJson: ByteArray,
        toolChoice: ByteArray,
        stop: Array<ByteArray>,
        maxTokens: Int,
        think: Boolean,
        overrideSampling: Boolean,
        temperature: Float,
        topP: Float,
        topK: Int,
        seed: Int,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        frequencyPenalty: Float,
        presencePenalty: Float,
        callback: NativeChatCallback
    ): Boolean

    external fun nativeDecide(
        prefix: ByteArray,
        suffix: ByteArray,
        choices: Array<ByteArray>,
        reusePrefix: Boolean
    ): ByteArray

    external fun nativeStopGeneration()

    /** Cancels any generation, waits for it to unwind, then releases the model. */
    external fun nativeFreeModel()
}

fun decodeUtf8(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)
fun encodeUtf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)
