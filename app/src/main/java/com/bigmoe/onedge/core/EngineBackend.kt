package com.bigmoe.onedge.core

/**
 * The engine as the app sees it. The production implementation is [NativeEngineBackend]; tests use a fake,
 * so the controller/agent logic runs on the JVM without libonedge-engine.so.
 */
interface EngineBackend {
    /** Thinking effort for the next turns ("" = the template's default); templates that read reasoning_effort use it. */
    fun setReasoningEffort(effort: String) {}

    /** Blocking. Returns null on success, otherwise the error message. */
    fun load(
        modelPath: String, config: LoadConfig, csvPath: String?, mmprojPath: String?, draftPath: String? = null,
        lora: LoraChoice? = null
    ): String?

    /** Capabilities verified by the native runtime, not only build flags. */
    fun capabilities(): EngineCaps

    /** CPU cores for the engine's decode and prefill threads (bit i = cpu i), 0 = Android decides. Fakes ignore it. */
    fun setCpuMasks(decode: Long, prefill: Long) {}

    /** CPU cores Android lets the app use (bit i = cpu i), 0 = unknown. */
    fun allowedCpus(): Long = 0L

    /** The engine figures of the last generation as JSON; null when unknown. */
    fun lastRunJson(): String? = null

    /** The engine's version, null when unknown. */
    fun engineVersion(): String? = null

    /** Live, between generations: compute threads of the loaded session (decode, prompt graphs). */
    fun setThreads(decode: Int, prefill: Int) {}

    /** Live, between generations: expert-cache budget of the loaded session in MiB. */
    fun setCacheBudget(mib: Int) {}

    /** Any time: a budget (MiB) the engine sets between two tokens, or at the next generation's start. */
    fun requestCacheBudget(mib: Int) {}

    /** Any time: thread counts and cores the engine takes between two tokens, or at the next generation's start. */
    fun requestCores(decode: Int, prefill: Int, decodeMask: Long, prefillMask: Long) {}

    /** [tokens emitted, decode ns, core requests taken] of the loaded session; null when unknown. */
    fun liveDecode(): LongArray? = null

    /** [budget, resident] of the expert cache in MiB, null when nothing is loaded. */
    fun cacheMib(): IntArray? = null

    /** Asks a running [load] to give up (it then returns [EngineController.LOAD_CANCELLED]); false clears the request. */
    fun cancelLoad(requested: Boolean) {}

    /** KV snapshot on disk under [prefix]; tokens saved, 0 = nothing saved. Only between generations. */
    fun saveKv(prefix: String): Int = 0

    /** Loads a KV snapshot; tokens loaded, 0 = not loaded. The next turn must replay the chat. */
    fun loadKv(prefix: String): Int = 0

    /** Tokens of the running chat the context holds (0 = nothing to snapshot). */
    fun kvTokens(): Int = 0

    /** Drops the context the engine holds (the next turn replays); false while generating. */
    fun forgetKv(): Boolean = false

    /** How far a running [load] has got (step * 1000 + permille, see [LoadStep]); 0 = nothing reported. */
    fun loadProgress(): Int = 0

    /** Why HTP prefill is or is not currently available. Fakes remain source-compatible. */
    fun npuPrefillStatus(): String = if (capabilities().npuPrefill) {
        "Available: native HTP session probe succeeded. Actual prompt execution must be confirmed after a run."
    } else {
        "Unavailable: this engine backend does not report a usable Hexagon HTP runtime."
    }

    /** Parsed "key=value" lines from the loaded model (arch, n_ctx, ...). */
    fun modelInfo(): Map<String, String>

    /** Blocking; see [NativeGenerationCallback]. */
    fun generate(
        system: String,
        historyFlat: List<ChatTurn>,
        prompt: String,
        maxTokens: Int,
        clearKv: Boolean,
        think: Boolean,
        images: List<ImageData>,
        callback: NativeGenerationCallback,
        /** See GenerationRequest.toolGrammar; "" = no grammar. */
        toolGrammar: String = "",
        toolGrammarTrigger: String = "",
        /** See GenerationRequest.sampling; null = the sampler fixed at load. */
        sampling: SamplingOverride? = null
    )

    /**
     * Blocking, stateless chat generation for the local API server; see [NativeChatCallback]. The default reports
     * "unsupported" so existing backends (and test fakes) need no change.
     */
    fun generateChat(request: ChatGenRequest, callback: NativeChatCallback) {
        callback.onFinished(
            ok = false, cancelled = false, error = encodeUtf8("This backend has no chat API support."),
            answer = ByteArray(0), reasoning = ByteArray(0), toolCalls = emptyArray(), stopReason = ByteArray(0),
            stopSequence = ByteArray(0), nGenerated = 0, nPromptTotal = 0, nReused = 0, nPast = 0,
            tokensPerSecond = 0.0, prefillSeconds = 0.0, cacheHitPct = -1.0
        )
    }

    /** Thread-safe; makes a running generate() return promptly. */
    /** Blocking multiple-choice decision; returns a probability distribution over [choices]. */
    fun decide(request: DecisionRequest): DecisionResult

    fun stop()

    /** Cancels, waits, releases. */
    fun free()
}

class NativeEngineBackend(private val bridge: EngineNativeBridge) : EngineBackend {
    override fun setReasoningEffort(effort: String) = bridge.nativeSetReasoningEffort(effort.toByteArray(Charsets.UTF_8))


    override fun capabilities(): EngineCaps = EngineCaps.fromBits(bridge.nativeCapabilities())

    override fun loadProgress(): Int = try { bridge.nativeLoadProgress() } catch (_: Throwable) { 0 }

    override fun npuPrefillStatus(): String = decodeUtf8(bridge.nativeNpuStatus())

    override fun load(
        modelPath: String, config: LoadConfig, csvPath: String?, mmprojPath: String?, draftPath: String?, lora: LoraChoice?
    ): String? {
        val err = bridge.nativeLoadModel(
            modelPath = encodeUtf8(modelPath),
            ints = config.toIntArray(),
            floats = config.toFloatArray(),
            csvPath = encodeUtf8(csvPath.orEmpty()),
            mmprojPath = encodeUtf8(mmprojPath.orEmpty()),
            draftPath = encodeUtf8(draftPath.orEmpty()),
            loraPath = encodeUtf8(lora?.path.orEmpty()),
            loraScale = lora?.scale ?: 1f
        )
        return if (err.isEmpty()) null else decodeUtf8(err)
    }

    override fun setCpuMasks(decode: Long, prefill: Long) = bridge.nativeSetCpuMasks(decode, prefill)

    override fun allowedCpus(): Long = bridge.nativeAllowedCpus()

    override fun lastRunJson(): String? = bridge.nativeLastRunJson().ifBlank { null }

    override fun engineVersion(): String? = bridge.nativeEngineVersion().ifBlank { null }

    override fun setThreads(decode: Int, prefill: Int) = bridge.nativeSetThreads(decode, prefill)

    override fun setCacheBudget(mib: Int) = bridge.nativeSetCacheBudget(mib)

    override fun requestCacheBudget(mib: Int) = bridge.nativeRequestCacheBudget(mib)

    override fun requestCores(decode: Int, prefill: Int, decodeMask: Long, prefillMask: Long) =
        bridge.nativeRequestCores(decode, prefill, decodeMask, prefillMask)

    override fun liveDecode(): LongArray? = bridge.nativeLiveDecode()

    override fun cacheMib(): IntArray? = bridge.nativeCacheMib()

    override fun cancelLoad(requested: Boolean) = try { bridge.nativeCancelLoad(requested) } catch (_: Throwable) {}

    override fun saveKv(prefix: String): Int = try { bridge.nativeSaveKv(encodeUtf8(prefix)) } catch (_: Throwable) { 0 }

    override fun loadKv(prefix: String): Int = try { bridge.nativeLoadKv(encodeUtf8(prefix)) } catch (_: Throwable) { 0 }

    override fun kvTokens(): Int = try { bridge.nativeKvTokens() } catch (_: Throwable) { 0 }

    override fun forgetKv(): Boolean = try { bridge.nativeForgetKv() } catch (_: Throwable) { false }

    override fun modelInfo(): Map<String, String> =
        decodeUtf8(bridge.nativeModelInfo()).lineSequence()
            .mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
            }.toMap()

    override fun generate(
        system: String,
        historyFlat: List<ChatTurn>,
        prompt: String,
        maxTokens: Int,
        clearKv: Boolean,
        think: Boolean,
        images: List<ImageData>,
        callback: NativeGenerationCallback,
        toolGrammar: String,
        toolGrammarTrigger: String,
        sampling: SamplingOverride?
    ) {
        val s = sampling
        val flat = ArrayList<ByteArray>(historyFlat.size * 2)
        for (t in historyFlat) {
            flat.add(encodeUtf8(t.role))
            flat.add(encodeUtf8(t.content))
        }
        bridge.nativeGenerate(
            system = encodeUtf8(system),
            historyFlat = flat.toTypedArray(),
            prompt = encodeUtf8(prompt),
            maxTokens = maxTokens,
            clearKv = clearKv,
            think = think,
            imageDims = IntArray(images.size * 2) { i -> if (i % 2 == 0) images[i / 2].width else images[i / 2].height },
            imageData = Array(images.size) { images[it].rgb },
            toolGrammar = encodeUtf8(toolGrammar),
            toolGrammarTrigger = encodeUtf8(toolGrammarTrigger),
            overrideSampling = s != null,
            temperature = s?.temperature ?: 0f,
            topP = s?.topP ?: 1f,
            topK = s?.topK ?: 0,
            seed = s?.seed ?: -1,
            minP = s?.minP ?: 0f,
            repeatPenalty = s?.repeatPenalty ?: 1f,
            repeatLastN = s?.repeatLastN ?: 0,
            frequencyPenalty = s?.frequencyPenalty ?: 0f,
            presencePenalty = s?.presencePenalty ?: 0f,
            callback = callback
        )
    }

    override fun generateChat(request: ChatGenRequest, callback: NativeChatCallback) {
        val s = request.sampling
        bridge.nativeGenerateChat(
            messagesJson = encodeUtf8(request.messagesJson),
            toolsJson = encodeUtf8(request.toolsJson),
            toolChoice = encodeUtf8(request.toolChoice),
            stop = Array(request.stop.size) { encodeUtf8(request.stop[it]) },
            maxTokens = request.maxTokens,
            think = request.think,
            overrideSampling = s != null,
            temperature = s?.temperature ?: 0f,
            topP = s?.topP ?: 1f,
            topK = s?.topK ?: 0,
            seed = s?.seed ?: -1,
            minP = s?.minP ?: 0f,
            repeatPenalty = s?.repeatPenalty ?: 1f,
            repeatLastN = s?.repeatLastN ?: 0,
            frequencyPenalty = s?.frequencyPenalty ?: 0f,
            presencePenalty = s?.presencePenalty ?: 0f,
            callback = callback
        )
    }

    override fun decide(request: DecisionRequest): DecisionResult {
        if (request.choices.size < 2) return DecisionResult(ok = false, error = "Give at least two options.")
        val json = decodeUtf8(
            bridge.nativeDecide(
                encodeUtf8(request.prefix),
                encodeUtf8(request.suffix),
                request.choices.map(::encodeUtf8).toTypedArray(),
                request.reusePrefix
            )
        )
        return parseDecision(json, request.choices)
    }

    override fun stop() = bridge.nativeStopGeneration()


    override fun free() = bridge.nativeFreeModel()
}


private fun parseDecision(json: String, choices: List<String>): DecisionResult {
    return runCatching {
        val o = org.json.JSONObject(json)
        val ok = o.optBoolean("ok")
        val error = o.optString("error")
        val cancelled = o.optBoolean("cancelled")
        val logs = o.optJSONArray("choice_logp")
        val scores = choices.indices.map { i ->
            val lp = logs?.optDouble(i, Double.NEGATIVE_INFINITY) ?: Double.NEGATIVE_INFINITY
            val p = if (lp.isFinite()) kotlin.math.exp(lp) else 0.0
            ChoiceScore(
                label = ('A'.code + i).toChar().toString(),
                text = choices[i],
                probability = p
            )
        }
        val metrics = buildString {
            append(String.format(java.util.Locale.US, "prefill %.1fs", o.optDouble("prefill_s", 0.0)))
            append(" (${o.optInt("n_prefilled", 0)} tok")
            val reused = o.optInt("n_reused", 0)
            if (reused > 0) append(", $reused reused")
            append(")")
            val mib = o.optDouble("prefix_state_mib", 0.0)
            if (mib > 0) append(String.format(java.util.Locale.US, " · context kept %.0f MiB", mib))
        }
        DecisionResult(ok = ok, error = error, cancelled = cancelled, scores = scores, best = o.optInt("best", -1), metrics = metrics)
    }.getOrElse { DecisionResult(ok = false, error = "Malformed decide response: ${it.message}") }
}
