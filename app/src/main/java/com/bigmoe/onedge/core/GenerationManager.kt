package com.bigmoe.onedge.core

import android.content.Context
import com.bigmoe.onedge.data.repository.ChatRepository
import com.bigmoe.onedge.data.repository.ChatSessionDomainModel
import com.bigmoe.onedge.tools.ConfirmationHandler
import com.bigmoe.onedge.tools.ConfirmationRequest
import com.bigmoe.onedge.tools.ToolManager
import com.bigmoe.onedge.tools.UserQuestion
import com.bigmoe.onedge.tools.UserQuestionHandler
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** What the running turn is doing right now (drives the live status line). */
enum class GenerationPhase { PROMPT, THINKING, ANSWERING, TOOL, COMPACTING }

/** Application-owned owner of the single active agent generation. */
class GenerationManager(
    private val context: Context,
    private val repository: ChatRepository,
    private val agentController: AgentController,
    private val engineController: EngineController,
    private val toolManager: ToolManager
) {
    data class State(
        val sessionId: String? = null,
        val chatTitle: String = "",
        val active: Boolean = false,
        val startedAt: Long? = null,
        val elapsedMs: Long = 0L,
        val generatedTokens: Int = 0,
        val contextUsed: Int = 0,
        val contextTotal: Int = 0,
        val liveText: String = "",
        val liveReasoning: String = "",
        val liveStatus: String? = null,
        val notice: String? = null,
        val pendingConfirmation: ConfirmationRequest? = null,
        /** ask_user waits for the user: the chat shows the question card. */
        val pendingQuestion: UserQuestion? = null,
        /** When the first generated token was seen and the count then: the live rate starts there, after the prefill. */
        val decodeStartAt: Long? = null,
        val decodeStartTokens: Int = 0,
        /** Live decode rate while generating, null until a second token has arrived. */
        val liveTokensPerSecond: Double? = null,
        /** A tool is running: the chat shows a cancel button and [toolElapsedMs]. */
        val toolRunning: Boolean = false,
        val toolStartedAt: Long? = null,
        val toolElapsedMs: Long = 0L,
        /** Second status line from the running tool, e.g. the last line a Termux command printed. */
        val liveDetail: String? = null,
        /** The running command's whole output so far (its end); the chat shows it folded. */
        val liveOutput: String? = null,
        /** The running tool's time limit, shown next to the elapsed time; null = none. */
        val toolLimitMs: Long? = null,
        /** When the running tool last printed something (or started); gives "no output for ...". */
        val lastOutputAt: Long? = null,
        val toolQuietMs: Long = 0L,
        /** Cancel was pressed; the chat shows "Stopping…" until the tool has ended. */
        val toolCancelling: Boolean = false,
        /** "Termux: pip install …" of the running call, shown again once a pending approval is given. */
        val toolLabel: String? = null,
        // ---- live timing from BigMoeOnEdge+ (see AgentEvent.RoundStats / ToolsFinished) ----
        val phase: GenerationPhase = GenerationPhase.PROMPT,
        /** Wall clock (ms) when [phase] began; the UI ticks the elapsed time from it. */
        val phaseStartedAt: Long = 0L,
        /** Names of the tools running while [phase] is TOOL. */
        val toolNames: List<String> = emptyList(),
        /** Prompt tokens read and time taken by the last finished round (0 = none finished yet). */
        val prefillTokens: Int = 0,
        val prefillMs: Long = 0L,
        /** How long the model reasoned in this turn (null = it did not, or not finished yet). */
        val thinkingMs: Long? = null,
        /** How long the last tool round took. */
        val toolMs: Long? = null
    ) {
        /** The new token count, with the live rate measured from the first generated token. */
        fun withTokens(tokens: Int, now: Long = System.currentTimeMillis()): State {
            val n = maxOf(generatedTokens, tokens)
            if (n <= 0) return this
            val startAt = decodeStartAt ?: now
            val startTokens = if (decodeStartAt == null) n else decodeStartTokens
            val ms = now - startAt
            val rate = if (n > startTokens && ms > 0) (n - startTokens) * 1000.0 / ms else liveTokensPerSecond
            return copy(generatedTokens = n, decodeStartAt = startAt, decodeStartTokens = startTokens, liveTokensPerSecond = rate)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var generationJob: Job? = null
    private var clockJob: Job? = null
    private var persistenceJob: Job? = null
    private var terminalState: String = "FINISHED"
    private var lastAssistantMessageId: String? = null

    private var confirmation: CompletableDeferred<Boolean>? = null
    private var question: CompletableDeferred<String?>? = null

    init {
        toolManager.confirmationHandler = ConfirmationHandler { request ->
            val answer = CompletableDeferred<Boolean>()
            confirmation = answer
            // The status row says that it waits for the user (with Accept / Reject right there), instead of looking
            // like a running command; the tool's clock starts once it is approved.
            update { copy(pendingConfirmation = request, liveStatus = t("Waiting for your approval…"), liveDetail = null) }
            var approved = false
            try { answer.await().also { approved = it } } finally {
                confirmation = null
                update {
                    copy(
                        pendingConfirmation = null,
                        liveStatus = if (approved && !toolCancelling) toolLabel ?: liveStatus else liveStatus,
                        toolStartedAt = if (approved) System.currentTimeMillis() else toolStartedAt,
                        toolElapsedMs = if (approved) 0L else toolElapsedMs,
                        lastOutputAt = if (approved) System.currentTimeMillis() else lastOutputAt
                    )
                }
            }
        }
        toolManager.questionHandler = UserQuestionHandler { q ->
            val answer = CompletableDeferred<String?>()
            question = answer
            update { copy(pendingQuestion = q, liveStatus = t("Waiting for your answer…"), liveDetail = null) }
            try { answer.await() } finally {
                question = null
                update { copy(pendingQuestion = null) }
            }
        }
        scope.launch(Dispatchers.IO) { repository.clearTransientGenerationStates() }
    }

    fun start(session: ChatSessionDomainModel, request: AgentRequest, sink: MessageSink): Boolean {
        if (generationJob?.isActive == true) return false
        val started = System.currentTimeMillis()
        val total = (engineController.state.value as? EngineState.Ready)?.info?.nCtx ?: 0
        terminalState = "FINISHED"
        lastAssistantMessageId = null
        _state.value = State(session.id, session.title, true, null, contextTotal = total, phaseStartedAt = started)
        generationJob = scope.launch {
            GenerationForegroundService.start(context, session.id)
            // Batch streaming UI snapshots to roughly 30 Hz. Text was previously concatenated and
            // published once per token, forcing repeated copies of the whole response and extra redraws.
            val pendingText = StringBuilder()
            val pendingReasoning = StringBuilder()
            var pendingProgress: AgentEvent.GenerationProgress? = null
            var lastUiFlushNanos = System.nanoTime()
            fun flushPending() {
                val textChunk = pendingText.toString()
                val reasoningChunk = pendingReasoning.toString()
                val progress = pendingProgress
                pendingText.setLength(0)
                pendingReasoning.setLength(0)
                pendingProgress = null
                if (textChunk.isNotEmpty() || reasoningChunk.isNotEmpty() || progress != null) {
                    update {
                        copy(
                            liveText = liveText + textChunk,
                            liveReasoning = liveReasoning + reasoningChunk,
                            // Text or reasoning arriving ends a waiting line ("Reading the result…", "Waking …").
                            liveStatus = if (textChunk.isNotEmpty() || (reasoningChunk.isNotEmpty() && pendingConfirmation == null && pendingQuestion == null)) null else liveStatus,
                            contextUsed = progress?.contextUsed ?: contextUsed
                        ).let { s -> progress?.let { s.withTokens(it.generatedTokens) } ?: s }
                    }
                }
                lastUiFlushNanos = System.nanoTime()
            }
            fun flushIfDue() {
                if (System.nanoTime() - lastUiFlushNanos >= 33_000_000L) flushPending()
            }
            try {
                try {
                    agentController.runAgentLoop(request, sink).collect { event ->
                        when (event) {
                            is AgentEvent.Text -> {
                                if (_state.value.phase != GenerationPhase.ANSWERING) { flushPending(); enterPhase(GenerationPhase.ANSWERING) }
                                pendingText.append(event.delta)
                                flushIfDue()
                            }
                            is AgentEvent.Reasoning -> {
                                if (_state.value.phase != GenerationPhase.THINKING) { flushPending(); enterPhase(GenerationPhase.THINKING) }
                                pendingReasoning.append(event.delta)
                                flushIfDue()
                            }
                            is AgentEvent.GenerationProgress -> {
                                pendingProgress = event
                                flushIfDue()
                            }
                            else -> {
                                // Keep status, tool and persistence boundaries ordered after all pending text.
                                flushPending()
                                when (event) {
                                    AgentEvent.GenerationStarted -> update {
                                        val now = System.currentTimeMillis()
                                        // A new round: reading the prompt again.
                                        copy(startedAt = startedAt ?: now, phase = GenerationPhase.PROMPT, phaseStartedAt = now, toolNames = emptyList())
                                    }
                                    is AgentEvent.ToolStarted -> update {
                                        val now = System.currentTimeMillis()
                                        val label = toolManager.describeCall(event.name, event.arguments) + "…"
                                        copy(
                                            // The approval request may already be up (it races this event): keep its line.
                                            liveStatus = if (pendingConfirmation != null || pendingQuestion != null) liveStatus else label,
                                            toolLabel = label,
                                            liveDetail = null, liveOutput = null, toolRunning = true,
                                            toolStartedAt = now, toolElapsedMs = 0L, lastOutputAt = now, toolQuietMs = 0L,
                                            toolLimitMs = toolManager.limitSecondsOf(event.name, event.arguments)?.let { it * 1000L },
                                            toolCancelling = false,
                                            phase = GenerationPhase.TOOL,
                                            phaseStartedAt = if (phase == GenerationPhase.TOOL) phaseStartedAt else now,
                                            toolNames = if (phase == GenerationPhase.TOOL) (toolNames + event.name).distinct() else listOf(event.name)
                                        )
                                    }
                                    is AgentEvent.ToolOutput -> update {
                                        copy(liveOutput = event.text, lastOutputAt = System.currentTimeMillis(), toolQuietMs = 0L)
                                    }
                                    is AgentEvent.ToolProgress -> update {
                                        val lines = event.text.split('\n', limit = 2)
                                        // While stopping, the "Stopping…" line stays.
                                        if (toolCancelling) copy(liveDetail = lines.getOrNull(1))
                                        else copy(liveStatus = lines[0], liveDetail = lines.getOrNull(1))
                                    }
                                    is AgentEvent.ToolsFinished -> update {
                                        copy(
                                            toolMs = event.ms, phase = GenerationPhase.PROMPT,
                                            phaseStartedAt = System.currentTimeMillis(), toolNames = emptyList(),
                                            liveStatus = com.bigmoe.onedge.ui.chat.StatusWords.READING_RESULT,
                                            liveDetail = null, liveOutput = null, toolRunning = false, toolStartedAt = null,
                                            toolLimitMs = null, lastOutputAt = null, toolQuietMs = 0L, toolCancelling = false
                                        )
                                    }
                                    is AgentEvent.ToolWriting -> update { copy(liveStatus = event.label, liveDetail = null) }
                                    is AgentEvent.RoundStats -> update {
                                        copy(prefillTokens = event.prefillTokens, prefillMs = event.prefillMs, thinkingMs = event.thinkingMs ?: thinkingMs)
                                    }
                                    is AgentEvent.Notice -> {
                                        terminalState = when {
                                            event.text == AgentController.NOTE_STOPPED -> "CANCELLED"
                                            Regex("(?i)\\b(error|failed|crashed|unexpected|could not)\\b").containsMatchIn(event.text) -> "ERROR"
                                            else -> "FINISHED"
                                        }
                                        update { copy(notice = event.text) }
                                    }
                                    is AgentEvent.MessageSaved -> {
                                        if (event.role == com.bigmoe.onedge.data.local.entity.MessageRole.ASSISTANT) {
                                            lastAssistantMessageId = event.id
                                        }
                                        update { copy(liveText = "", liveReasoning = "") }
                                    }
                                    AgentEvent.Compacting -> update {
                                        copy(
                                            phase = GenerationPhase.COMPACTING, phaseStartedAt = System.currentTimeMillis(),
                                            toolNames = emptyList(), liveStatus = t("Summarizing earlier messages…"), liveDetail = null
                                        )
                                    }
                                    is AgentEvent.Compacted -> update {
                                        copy(phase = GenerationPhase.PROMPT, phaseStartedAt = System.currentTimeMillis(), liveStatus = null)
                                    }
                                    is AgentEvent.Artifact, AgentEvent.Done -> Unit
                                    is AgentEvent.Text, is AgentEvent.Reasoning, is AgentEvent.GenerationProgress -> Unit
                                }
                            }
                        }
                    }
                } finally {
                    // Never lose the last partial chunk, including when cancellation interrupts collection.
                    flushPending()
                }
            } catch (t: Throwable) {
                if (t !is CancellationException) {
                    terminalState = "ERROR"
                    update { copy(notice = t.message ?: t.javaClass.simpleName) }
                }
            } finally {
                withContext(NonCancellable) {
                    val final = _state.value
                    val elapsed = final.startedAt?.let { System.currentTimeMillis() - it } ?: final.elapsedMs
                    // The answer itself is saved by now. A failing write here (database, chat file) must not end the app:
                    // nothing above this coroutine catches it.
                    runCatching {
                        lastAssistantMessageId?.let { messageId ->
                            repository.updateGenerationTelemetry(
                                messageId = messageId,
                                elapsedMs = elapsed,
                                contextUsed = final.contextUsed,
                                contextTotal = final.contextTotal,
                                generatedTokens = final.generatedTokens
                            )
                        }
                        repository.finishGeneration(session.id, elapsed, final.generatedTokens, final.contextUsed, final.contextTotal, final.notice, terminalState)
                    }.onFailure {
                        LogFiles.note("could not store the end of the answer: " + LogFiles.shortTrace(it.stackTraceToString()))
                    }
                    update {
                        copy(
                            active = false, elapsedMs = elapsed, toolRunning = false, toolStartedAt = null, liveDetail = null,
                            liveOutput = null, toolLimitMs = null, lastOutputAt = null, toolQuietMs = 0L, toolCancelling = false,
                            pendingConfirmation = null, pendingQuestion = null
                        )
                    }
                    // Tools release what they held for the run (Termux's wake lock); not awaited, it may take a moment.
                    scope.launch { toolManager.finishRun() }
                    clockJob?.cancel()
                    persistenceJob?.cancel()
                }
            }
        }
        clockJob?.cancel()
        clockJob = scope.launch {
            while (isActive) {
                delay(250)
                val s = _state.value
                val st = s.startedAt
                val now = System.currentTimeMillis()
                if (s.active && st != null) update {
                    copy(
                        elapsedMs = now - st, toolElapsedMs = toolStartedAt?.let { now - it } ?: 0L,
                        toolQuietMs = lastOutputAt?.let { now - it } ?: 0L
                    )
                }
            }
        }
        persistenceJob?.cancel()
        persistenceJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1000)
                val s = _state.value
                if (s.active && s.sessionId == session.id) repository.updateGenerationProgress(session.id, s.startedAt ?: started, s.elapsedMs, s.generatedTokens, s.contextUsed, s.contextTotal)
            }
        }
        return true
    }

    /** Moves to [next], remembering how long the reasoning phase lasted when it ends. */
    private fun enterPhase(next: GenerationPhase) = update {
        val now = System.currentTimeMillis()
        copy(
            thinkingMs = if (phase == GenerationPhase.THINKING && next != GenerationPhase.THINKING) now - phaseStartedAt else thinkingMs,
            phase = next,
            phaseStartedAt = now
        )
    }

    fun updateTokenProgress(generatedTokens: Int, contextUsed: Int? = null) = update {
        withTokens(generatedTokens).copy(contextUsed = contextUsed ?: this.contextUsed)
    }

    /** The user left the chat: the next web access there asks for permission again (ask_user on). */
    fun resetWebPermission() = agentController.resetWebPermission()

    fun resolveConfirmation(approved: Boolean) { confirmation?.complete(approved) }
    /** Answer of the ask_user card: the chosen option or the user's own text; null = dismissed. */
    fun resolveQuestion(answer: String?) { question?.complete(answer) }
    fun stop() { if (generationJob?.isActive == true) agentController.requestStop(); confirmation?.complete(false); question?.complete(null) }

    /**
     * The cancel button next to a running tool: ends only that tool; the model gets an error and decides how to go on
     * (Stop ends the whole run). Shows "Stopping…" at once, since ending a Termux command can take a few seconds.
     */
    fun cancelTool() {
        if (generationJob?.isActive != true) return
        // A pending ask_user question: cancel = dismiss it, the model gets "dismissed" and goes on.
        question?.let { it.complete(null); return }
        update { copy(toolCancelling = true, liveStatus = t("Stopping…")) }
        confirmation?.complete(false) // still waiting for approval: this call is declined, the model decides
        agentController.cancelRunningTools()
    }
    /**
     * Atomic (compare-and-set, retried on a race): agent events, the approval handler and the clock change the state
     * from different threads. A plain read-modify-write here lost updates — an approval request overwritten by the
     * "tool started" event that arrives at the same moment never showed its dialog, and the call waited forever.
     */
    private inline fun update(crossinline transform: State.() -> State) { _state.update { it.transform() } }
}
