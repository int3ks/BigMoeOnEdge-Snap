package com.bigmoe.onedge.core

import com.bigmoe.onedge.data.local.datastore.AgentApproval
import com.bigmoe.onedge.data.local.datastore.EngineSettings
import com.bigmoe.onedge.data.local.datastore.WebSearchMode
import com.bigmoe.onedge.data.local.entity.MessageRole
import com.bigmoe.onedge.parser.ArtifactModel
import com.bigmoe.onedge.parser.ParsedChunk
import com.bigmoe.onedge.parser.StreamOutputParser
import com.bigmoe.onedge.parser.ToolCallParseResult
import com.bigmoe.onedge.parser.ToolCallWatcher
import com.bigmoe.onedge.parser.ToolProtocol
import com.bigmoe.onedge.tools.CODE_TOOL_NAMES
import com.bigmoe.onedge.tools.FILE_TOOL_NAMES
import com.bigmoe.onedge.tools.HELP_TOOL_NAMES
import com.bigmoe.onedge.tools.WIKI_TOOL_NAMES
import com.bigmoe.onedge.tools.ASK_USER_TOOL_NAMES
import com.bigmoe.onedge.tools.TERMUX_TOOL_NAMES
import com.bigmoe.onedge.tools.ToolContext
import com.bigmoe.onedge.tools.ToolGroups
import com.bigmoe.onedge.tools.ToolManager
import com.bigmoe.onedge.tools.UTILITY_TOOL_NAMES
import com.bigmoe.onedge.tools.BIG_BROTHER_TOOL_NAME
import com.bigmoe.onedge.tools.BigBrotherTool
import com.bigmoe.onedge.tools.WEB_PAGE_TOOL_NAMES
import com.bigmoe.onedge.tools.WebSearchTool
import com.bigmoe.onedge.tools.ImageSearchTool
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** A committed message as the agent needs it (decoupled from Room). */
data class HistoryMessage(val id: String, val role: MessageRole, val content: String)

data class AgentRequest(
    val sessionId: String,
    /**
     * Messages BEFORE [prompt], oldest first, exactly as stored: the agent applies the newest compaction summary
     * itself (see [Compaction.resolve]). The prompt's own user message must not be in here.
     */
    val history: List<HistoryMessage>,
    val prompt: String,
    val settings: EngineSettings,
    /** Hidden text appended to the prompt: the attached files' contents (already saved as a CONTEXT message). */
    val contextText: String = "",
    /** Pictures (or video frames) for the first engine round of this turn. */
    val images: List<ImageData> = emptyList(),
    /**
     * Tokens the chat's context held at the end of its last turn (0 = unknown). Only used to decide whether to compact
     * before the first round; it is a measured figure, where the text-length estimate overshoots by about a third.
     */
    val contextUsedHint: Int = 0
)

/** A message the agent wants persisted. */
data class NewMessage(
    val role: MessageRole,
    val content: String,
    val reasoning: String? = null,
    val stats: GenerationStats? = null,
    /** Shown under the bubble: "Stopped", an engine error, ... */
    val note: String? = null,
    /** Tokens the prompt processing had to read for this turn. */
    val prefillTokens: Int? = null,
    /** How long the model spent in its reasoning span. */
    val thinkingMs: Long? = null,
    /** Wall-clock time the tools of this round took (tool-result messages). */
    val toolMs: Long? = null,
    /** Assistant messages: model and settings of the turn as JSON (see RunInfo). */
    val runInfo: String? = null
)

/** Persists a message and returns its id. */
fun interface MessageSink {
    suspend fun save(message: NewMessage): String
}

sealed interface AgentEvent {
    data class Text(val delta: String) : AgentEvent
    data class Reasoning(val delta: String) : AgentEvent
    data object GenerationStarted : AgentEvent
    data class GenerationProgress(val generatedTokens: Int, val contextUsed: Int? = null) : AgentEvent
    data class Artifact(val artifact: ArtifactModel) : AgentEvent
    data class ToolStarted(val name: String, val arguments: String) : AgentEvent
    /** Live status of the running tool, e.g. elapsed time and the last line a Termux command printed. */
    data class ToolProgress(val text: String) : AgentEvent
    /** The running command's output so far (its end), shown folded under the status line. */
    data class ToolOutput(val text: String) : AgentEvent
    /** All tools of this round have finished (or were cancelled); the cancel button can go. [ms] is the wall-clock
     *  time of the round (parallel calls overlap). */
    data class ToolsFinished(val names: List<String> = emptyList(), val ms: Long = 0L) : AgentEvent
    /** The model is writing a tool call right now (the call itself is hidden from the chat), e.g. "Writing create_file: a.py". */
    data class ToolWriting(val label: String) : AgentEvent
    /**
     * One generation round ended: how many prompt tokens it had to read and how long that took, the decode speed,
     * and how long the model reasoned (null when it did not).
     */
    data class RoundStats(val prefillTokens: Int, val prefillMs: Long, val tokensPerSecond: Double, val thinkingMs: Long?) : AgentEvent
    /** A visible, non-fatal problem (malformed call, limit reached, engine error). */
    data class Notice(val text: String) : AgentEvent
    /** The live buffers of the message that was just persisted can be cleared. */
    data class MessageSaved(val id: String, val role: MessageRole) : AgentEvent
    /** Automatic compaction started: the model summarizes the oldest messages (hidden generation). */
    data object Compacting : AgentEvent
    /** Compaction ended. [messages] turns were folded into a summary of about [summaryTokens] tokens; 0 = nothing was done. */
    data class Compacted(val messages: Int, val summaryTokens: Int) : AgentEvent
    data object Done : AgentEvent
}

/**
 * One user turn = 1..(1+EngineSettings.agentMaxSteps) engine generations, and a model that repeats one identical call
 * round after round is stopped early. Talks to the engine ONLY through
 * [EngineController.generate]; never builds a prompt string. See docs/prompt-and-kv-design.md and
 * docs/tool-calling.md.
 */
private const val PROGRESS_TOKEN_INTERVAL = 8

class AgentController(
    private val engineController: EngineController,
    private val toolManager: ToolManager
) {
    @Volatile
    private var stopRequested = false

    /**
     * Chat in which the user chose "Yes, always in this chat" (ask_user on): no further permission question there until
     * the user leaves the chat ([resetWebPermission]). A plain yes, a no or an own answer count only for their message.
     */
    @Volatile private var webAllowedSessionId: String? = null

    /** The same for asking the big brother: a yes to the web does not cover sending text to another model. */
    @Volatile private var brotherAllowedSessionId: String? = null

    /** The user left the chat (other chat, new chat, another screen): the next web access asks again. */
    fun resetWebPermission() { webAllowedSessionId = null; brotherAllowedSessionId = null }

    /**
     * Stop button. Interrupts a running generation (the engine then rolls the turn back and the loop
     * ends with a cancelled result) and also ends the tool loop when pressed while a tool is running,
     * where the engine has nothing to cancel.
     */
    fun requestStop() {
        stopRequested = true
        engineController.stopGeneration()
        toolManager.cancelRunningTools()
    }

    /**
     * The cancel button next to a running tool: ends only the tool(s). The model gets "cancelled by the user" as their
     * result and decides how to go on. Stop ([requestStop]) ends the whole run.
     */
    fun cancelRunningTools(): Boolean = toolManager.cancelRunningTools()

    fun runAgentLoop(request: AgentRequest, sink: MessageSink): Flow<AgentEvent> = flow {
        stopRequested = false
        val settings = request.settings
        // The loaded model's own decoding preset (its card) replaces the global decoding values for the whole answer.
        // The chat's own preset (brain menu) first, then the loaded model's card preset, then Settings → Decoding.
        val sampling = (SamplingPreset.entries.firstOrNull { it.name == settings.chatSamplingPreset }
            ?: engineController.loadedModel()?.path?.let { engineController.samplingPresetFor(it) })
            ?.applyTo(settings.samplingOverride()) ?: settings.samplingOverride()
        // Web search has two modes (docs/tool-calling.md):
        //  AUTO   - the model is told about the tool and decides to emit <tool_call> itself;
        //  ALWAYS - the app searches for every message and hands the results to the model, so it works even
        //           with small models that never call tools.
        val searchOn = settings.isWebSearchEnabled && toolManager.getTool("web_search") != null
        val alwaysSearch = searchOn && settings.webSearchMode == WebSearchMode.ALWAYS
        toolManager.syncExternalTools(settings.externalToolsJson)
        // The big brother is only offered when one of its server models exists and is not the one that is answering.
        val brother = toolManager.getTool(BIG_BROTHER_TOOL_NAME) as? BigBrotherTool
        brother?.serverIds = settings.bigBrotherServerIds
        brother?.answeringPath = engineController.loadedModel()?.path
        brother?.maxAnswerChars = settings.bigBrotherAnswerChars
        brother?.whenToAsk = settings.bigBrotherWhen
        val brotherServers = brother?.servers().orEmpty()
        val registered = toolManager.toolNames().let { if (brotherServers.isNotEmpty()) it else it - BIG_BROTHER_TOOL_NAME }
        val switchedOn = enabledToolNames(settings, registered, toolManager.externalToolNames())
        // Tools on request (see ToolGroups): request_tools is offered while any group is not switched on. The system
        // prompt names only the switched-on tools and request_tools, so it stays the same when a group is granted;
        // granted groups (earlier in this chat, or during this answer) can be called on top.
        val requestable = "request_tools" in registered && ToolGroups.GROUPS.values.any { (_, names) ->
            val have = names.intersect(registered)
            have.isNotEmpty() && !switchedOn.containsAll(have)
        }
        // ask_user is always there: asking back costs nothing and avoids wrong work (its switch now only decides
        // whether the web needs a yes first, see askBeforeWeb).
        val promptNames = (if (requestable) switchedOn + "request_tools" else switchedOn) +
            (if ("ask_user" in registered) setOf("ask_user") else emptySet())
        val enabledNames = HashSet(promptNames)
        // Tools granted through request_tools during this answer: they run without the per-call question.
        val grantedNow = HashSet<String>()
        val toolsEnabled = enabledNames.isNotEmpty()
        (toolManager.getTool("web_search") as? WebSearchTool)?.let {
            it.braveApiKey = settings.braveApiKey
            it.searxngInstanceUrl = settings.searxngUrl
            it.maxResults = settings.webSearchResults
        }
        // Image search shares the configured search credentials/instance and otherwise uses its keyless backend.
        (toolManager.getTool("image_search") as? ImageSearchTool)?.let {
            it.braveApiKey = settings.braveApiKey
            it.searxngInstanceUrl = settings.searxngUrl
        }
        toolManager.maxResultChars = settings.toolResultChars
        toolManager.autoApprove = settings.agentApproval == AgentApproval.ALLOW_ALL
        val maxToolRounds = settings.agentMaxSteps.coerceAtLeast(1)
        // Lazy tool-call grammar over the tools the model may call this turn (the engine decides per round whether
        // it applies: not when the model is expected to reason first).
        fun grammarFor(names: Set<String>) = if (settings.toolCallGrammar && toolsEnabled) {
            com.bigmoe.onedge.parser.ToolGrammar.build(
                names, MAX_CALLS_PER_ROUND,
                mapOf(BIG_BROTHER_TOOL_NAME to ("question" to BigBrotherTool.MAX_QUESTION_CHARS))
            )
        } else ""
        var toolGrammar = grammarFor(enabledNames)
        val toolPrompt = toolManager.getToolsDescriptionPrompt(promptNames)
        // Automatic compaction: an earlier summary replaces the messages it covers (they stay in the database).
        val resolved = Compaction.resolve(request.history)
        var summary = resolved.summary
        var system = buildSystemPrompt(settings, toolsEnabled, toolPrompt, alwaysSearch, summary)

        // With ask_user on, the user is always asked at least once before the web is used for this message: if the
        // model has not asked anything yet, the app asks whether it may (the user can also write an own answer).
        val askBeforeWeb = settings.toolsAskUserEnabled && "ask_user" in enabledNames
        var askedThisTurn = false
        var webDenied = false
        /** null = the web may be used; [WEB_NO] = the user said no (or dismissed); else the user's own answer. */
        suspend fun askForWeb(name: String, args: String): String? {
            if (!askBeforeWeb) return null
            if (webDenied) return WEB_NO
            if (webAllowedSessionId == request.sessionId) return null
            if (askedThisTurn) return null
            val handler = toolManager.questionHandler ?: return null
            askedThisTurn = true
            val o = runCatching { org.json.JSONObject(args) }.getOrNull()
            val target = (o?.optString("query")?.ifBlank { null } ?: o?.optString("url").orEmpty()).take(200)
            // The exact query / page is shown, so the user can answer it directly instead of the web.
            val question = if (name == "web_search" || name == "image_search") t("May I search the web for \"{0}\"?", target)
            else t("May I open this web page? {0}", target)
            val yes = t("Yes, use the web")
            val always = t("Yes, always in this chat")
            val no = t("No, answer without the web")
            return when (val answer = handler.ask(com.bigmoe.onedge.tools.UserQuestion(question, listOf(yes, always, no)))) {
                yes -> null
                always -> { webAllowedSessionId = request.sessionId; null }
                null, no -> { webDenied = true; WEB_NO }
                else -> answer
            }
        }

        // The big brother has its own question, once per message, and it shows the text that would be sent.
        var brotherAsked = false
        var brotherDenied = false
        /** Same results as [askForWeb]. A no to the web in this message counts here, too. */
        suspend fun askForBrother(args: List<String>): String? {
            if (!askBeforeWeb) return null
            if (webDenied || brotherDenied) return WEB_NO
            if (brotherAllowedSessionId == request.sessionId || brotherAsked) return null
            val handler = toolManager.questionHandler ?: return null
            brotherAsked = true
            val sent = args.mapNotNull { a -> runCatching { BigBrotherTool.messageOf(org.json.JSONObject(a)) }.getOrNull() }
                .joinToString("\n\n").let { if (it.length > BROTHER_PREVIEW_CHARS) it.take(BROTHER_PREVIEW_CHARS) + "…" else it }
            val question = (if (brotherServers.size > 1) t("May I ask {0}, one after the other until one answers? This is sent:", brotherServers.joinToString(", ") { it.name })
                else t("May I ask {0}? This is sent:", brotherServers.firstOrNull()?.name.orEmpty())) + "\n\n" + sent
            val yes = t("Yes, ask")
            val always = t("Yes, always in this chat")
            val no = t("No, answer without it")
            return when (val answer = handler.ask(com.bigmoe.onedge.tools.UserQuestion(question, listOf(yes, always, no)))) {
                yes -> null
                always -> { brotherAllowedSessionId = request.sessionId; null }
                null, no -> { brotherDenied = true; WEB_NO }
                else -> answer
            }
        }

        val effective = resolved.history
        val turns = historyToTurns(effective).toMutableList()
        // Stored role and id of each turn that came from history, in step with the first turns of [turns]: what a
        // compaction may fold, and the message its summary has to name. Turns added while this one runs have none.
        val historyTurnMessages = effective.filter { it.role != MessageRole.SYSTEM }
        val historyRoles = historyTurnMessages.mapTo(ArrayList<MessageRole>()) { it.role }
        val historyIds = historyTurnMessages.mapTo(ArrayList<String>()) { it.id }
        // The state key names the last stored message (a SUMMARY one included): the engine holds what was replayed
        // or generated up to it. A summary saved in the last turn changes the system prompt, so a replay follows anyway.
        var lastEngineMsgId: String? = request.history.lastOrNull()?.id
        var prompt = request.prompt
        if (request.contextText.isNotBlank()) prompt += "\n\n" + request.contextText
        var toolRounds = 0
        var lastCallSignature: String? = null
        var identicalRounds = 0
        // Web budget of this user message: a small context fills fast with page text, and a model that re-reads the
        // same page never learns anything new. Repeats are answered with a short note instead of the page again.
        val webSeen = HashSet<String>()
        var webSearches = 0
        var pageReads = 0
        var brotherCalls = 0
        var engineRound = 0
        var generatedTotal = 0
        // Tokens the engine held after the previous round (0 = unknown); the chat's last figure until a round finishes.
        var knownPast = request.contextUsedHint
        var compactionFailed = false

        /**
         * Folds the oldest stored messages into a summary when the next round would pass the configured share of the
         * context. One hidden generation by the loaded model; the summary is saved as a SUMMARY message. A failure
         * (no usable answer) is not an error: this turn goes on and the old behaviour applies. True = compacted.
         */
        suspend fun compactIfNeeded(): Boolean {
            if (!settings.autoCompactEnabled || compactionFailed || stopRequested) return false
            val nCtx = engineController.loadedModel()?.nCtx ?: return false
            val used = if (knownPast > 0) knownPast + ContextPlanner.estimateTokens(prompt) + 16
            else Compaction.promptTokens(system, turns, prompt)
            if (!Compaction.needed(used, nCtx, settings.autoCompactThresholdPct)) return false
            val cut = Compaction.splitIndex(turns, historyRoles, nCtx)
            if (!Compaction.worthFolding(turns, cut)) return false
            emit(AgentEvent.Compacting)
            val text = summarize(
                turns = turns.toList(), cut = cut, previous = summary, system = system,
                stateKey = ContextPlanner.stateKey(request.sessionId, lastEngineMsgId, system),
                nCtx = nCtx, sessionId = request.sessionId, sampling = sampling
            )
            if (text == null) {
                compactionFailed = true
                emit(AgentEvent.Compacted(0, 0))
                return false
            }
            val id = sink.save(NewMessage(MessageRole.SUMMARY, Compaction.encode(historyIds[cut - 1], text)))
            emit(AgentEvent.MessageSaved(id, MessageRole.SUMMARY))
            turns.subList(0, cut).clear()
            historyRoles.subList(0, cut).clear()
            historyIds.subList(0, cut).clear()
            summary = text
            system = buildSystemPrompt(settings, toolsEnabled, toolPrompt, alwaysSearch, summary)
            knownPast = 0 // the engine will read the shortened conversation again; its old figure no longer applies
            emit(AgentEvent.Compacted(cut, ContextPlanner.estimateTokens(text)))
            return true
        }

        if (alwaysSearch) {
            // Ask the loaded model to formulate a search query instead of sending the user's raw message
            // directly to the search provider. This is a separate, hidden short generation; the main answer
            // generation replays the real conversation and the search results as usual.
            // The query is written first (from the last exchange only, so it is quick), then the user sees it in the
            // permission question and can answer it directly instead of the web. Stop in either step ends the run.
            emit(AgentEvent.ToolWriting(t("Writing the search query…")))
            val generatedQuery = generateSearchQuery(request, turns)
            val query = searchQueryFrom(generatedQuery).ifBlank { searchQueryFrom(request.prompt) }
            val args = org.json.JSONObject().put("query", query).toString()
            val webAnswer = if (stopRequested) WEB_NO else askForWeb("web_search", args)
            if (stopRequested) {
                // Stop pressed while asking or while writing the query: no search, no answer.
            } else if (webAnswer != null) {
                // Not allowed: no search; the model learns why and what the user said instead.
                val note = if (webAnswer == WEB_NO) "The user was asked and does not want a web search for this message: " +
                    "answer from your own knowledge, without web results."
                else "Web search for \"$query\": not run. The user answered this question directly instead of the web: " +
                    "\"$webAnswer\". Use this as the result of the search; it is first-hand information from the user and " +
                    "takes precedence. Do not search for it again."
                val wrapped = ToolProtocol.wrapResult("ask_user", note)
                val id = sink.save(NewMessage(MessageRole.TOOL, wrapped))
                emit(AgentEvent.MessageSaved(id, MessageRole.TOOL))
                prompt = prompt + "\n\n" + wrapped
            }
            if (webAnswer == null && !stopRequested) {
                val searchStarted = System.currentTimeMillis()
                emit(AgentEvent.ToolStarted("web_search", args))
                val result = toolManager.executeToolCall("web_search", args)
                val searchMs = System.currentTimeMillis() - searchStarted
                emit(AgentEvent.ToolsFinished(listOf("web_search"), searchMs))
                val wrapped = ToolProtocol.wrapResult("web_search", "Query: $query\n$result")
                // Stored as a TOOL message right after the user's message; replay merges the two user-side turns
                // with the same "\n\n" join used below, so a replayed chat looks exactly like the live one.
                val id = sink.save(NewMessage(MessageRole.TOOL, wrapped, toolMs = searchMs))
                emit(AgentEvent.MessageSaved(id, MessageRole.TOOL))
                prompt = prompt + "\n\n" + wrapped
                if (settings.imageSearchEnabled && settings.autoImageSearchAfterWebSearch && !stopRequested) {
                    val imageArgs = org.json.JSONObject().put("query", query).toString()
                    val imageStarted = System.currentTimeMillis()
                    emit(AgentEvent.ToolStarted("image_search", imageArgs))
                    val imageResult = toolManager.executeToolCall("image_search", imageArgs)
                    val imageMs = System.currentTimeMillis() - imageStarted
                    emit(AgentEvent.ToolsFinished(listOf("image_search"), imageMs))
                    val imageWrapped = ToolProtocol.wrapResult("image_search", "Query: $query\n$imageResult")
                    val imageId = sink.save(NewMessage(MessageRole.TOOL, imageWrapped, toolMs = imageMs))
                    emit(AgentEvent.MessageSaved(imageId, MessageRole.TOOL))
                    prompt = prompt + "\n\n" + imageWrapped
                }
            }
            if (stopRequested) { // Stop pressed while searching: nothing is running in the engine to cancel
                emit(AgentEvent.Notice(NOTE_STOPPED))
                emit(AgentEvent.Done)
                return@flow
            }
        }

        while (true) {
            // Every round, the first included (a search or tool result may just have grown the prompt).
            val compacted = compactIfNeeded()
            if (stopRequested) {
                emit(AgentEvent.Notice(NOTE_STOPPED))
                emit(AgentEvent.Done)
                return@flow
            }
            // A long agent chain fills the context. Without a compaction, stop with a clear message before the engine
            // would fail on this round (the tool result is saved, so "continue" after raising Context size works).
            if (!compacted && engineRound > 0) {
                contextFullNotice(knownPast, prompt, engineController.loadedModel()?.nCtx ?: 0)?.let { text ->
                    emit(AgentEvent.Notice(text))
                    emit(AgentEvent.Done)
                    return@flow
                }
            }
            val expectedKey = ContextPlanner.stateKey(request.sessionId, lastEngineMsgId, system)
            val parser = StreamOutputParser()
            val callWatch = ToolCallWatcher()
            val rawAnswer = StringBuilder()
            val reasoning = StringBuilder()
            var finished: EngineEvent.Finished? = null
            // Set when the model started to write a tool result itself (`<tool_response>`): only the app writes
            // those. Everything from there on is dropped and the generation is stopped, so an invented result
            // (e.g. "/usr/bin/python3: can't open /root/x.pdf") never reaches the chat or the next round.
            var cutFakeResponse = false
            // How long the model reasoned: from its first reasoning token to its first answer token (or the end).
            var thinkStartedAt = 0L
            var thinkingMs: Long? = null

            suspend fun show(chunks: List<ParsedChunk>) {
                for (c in chunks) when (c) {
                    is ParsedChunk.Text -> emit(AgentEvent.Text(c.content))
                    is ParsedChunk.ArtifactDetected -> emit(AgentEvent.Artifact(c.artifact))
                    else -> Unit // tool calls are decided from the final saved text, see below
                }
            }

            emit(AgentEvent.GenerationStarted)
            engineController.generate(
                GenerationRequest(
                    system = system,
                    history = turns.toList(),
                    prompt = prompt,
                    expectedKey = expectedKey,
                    maxTokens = settings.maxTokens,
                    // After a tool result the model usually just has to use it: reasoning again costs minutes at
                    // decode speed, so it only happens when the user asked for it.
                    think = settings.thinkingEnabled && (engineRound == 0 || settings.thinkAfterTools),
                    effort = settings.reasoningEffort,
                    images = if (engineRound == 0) request.images else emptyList(),
                    toolGrammar = toolGrammar,
                    // Also without the grammar: from this word on the engine writes the call greedily (temperature 0),
                    // whatever the chat's temperature is, so a call's name and JSON are the model's most likely tokens.
                    toolGrammarTrigger = if (toolsEnabled) com.bigmoe.onedge.parser.ToolGrammar.TRIGGER else "",
                    sampling = sampling
                )
            ).collect { ev ->
                when (ev) {
                    is EngineEvent.Progress -> {
                        // Progress is informational, unlike answer deltas. Emitting it for every token adds
                        // cross-coroutine/channel work and UI bookkeeping to a CPU-bound decode. Text still streams
                        // token-by-token; refresh the counter every 8 tokens and always send the final exact total.
                        val total = generatedTotal + ev.generatedTokens
                        if (total % PROGRESS_TOKEN_INTERVAL == 0) {
                            emit(AgentEvent.GenerationProgress(total, ev.contextUsed.takeIf { it > 0 }))
                        }
                    }
                    is EngineEvent.Answer -> {
                        if (cutFakeResponse) return@collect
                        val before = rawAnswer.length
                        if (thinkStartedAt != 0L && thinkingMs == null) thinkingMs = System.currentTimeMillis() - thinkStartedAt
                        rawAnswer.append(ev.delta)
                        val fake = rawAnswer.indexOf(ToolProtocol.RESPONSE_OPEN, maxOf(0, before - ToolProtocol.RESPONSE_OPEN.length))
                        if (fake >= 0) {
                            cutFakeResponse = true
                            rawAnswer.setLength(fake)
                            engineController.stopGeneration()
                            if (fake > before) show(parser.processToken(ev.delta.substring(0, fake - before)))
                            return@collect
                        }
                        show(parser.processToken(ev.delta))
                        // The call itself is hidden from the chat; say what is being written instead of "Reading…".
                        if (toolsEnabled) callWatch.update(rawAnswer)?.let { emit(AgentEvent.ToolWriting(it)) }
                    }
                    is EngineEvent.Reasoning -> {
                        if (thinkStartedAt == 0L) thinkStartedAt = System.currentTimeMillis()
                        reasoning.append(ev.delta)
                        emit(AgentEvent.Reasoning(ev.delta))
                    }
                    is EngineEvent.Finished -> finished = ev
                    is EngineEvent.Status -> emit(AgentEvent.ToolProgress(ev.text))
                }
            }
            show(parser.flush())
            if (thinkStartedAt != 0L && thinkingMs == null) thinkingMs = System.currentTimeMillis() - thinkStartedAt

            val fin = finished
            if (fin != null) {
                emit(
                    AgentEvent.RoundStats(
                        prefillTokens = fin.stats.nPrompt,
                        prefillMs = (fin.stats.prefillSeconds * 1000.0).toLong(),
                        tokensPerSecond = fin.stats.tokensPerSecond,
                        thinkingMs = thinkingMs
                    )
                )
                generatedTotal += fin.stats.nGenerated
                if (fin.stats.nPast > 0) knownPast = fin.stats.nPast
                emit(AgentEvent.GenerationProgress(generatedTotal, fin.stats.nPast.takeIf { it > 0 })) // 0 = unknown: never overwrite a good value
            }
            if (fin == null || !fin.ok) {
                val message = fin?.error?.ifBlank { null } ?: "Generation ended unexpectedly"
                emit(AgentEvent.Notice(message))
                saveIfAny(sink, rawAnswer, reasoning, null, note = message)?.let {
                    emit(AgentEvent.MessageSaved(it, MessageRole.ASSISTANT))
                }
                emit(AgentEvent.Done)
                return@flow
            }
            if (fin.cancelled && (!cutFakeResponse || stopRequested)) {
                // The engine rolled the whole turn back, so it does NOT hold this partial answer.
                // The saved partial message makes the next request's expected key differ -> replay.
                saveIfAny(sink, rawAnswer, reasoning, fin.stats, note = NOTE_STOPPED)?.let {
                    emit(AgentEvent.MessageSaved(it, MessageRole.ASSISTANT))
                }
                emit(AgentEvent.Done)
                return@flow
            }

            val content = if (cutFakeResponse) rawAnswer.toString().trimEnd() else fin.answer.ifBlank { rawAnswer.toString() }
            val reasoningText = (if (cutFakeResponse) reasoning.toString() else fin.reasoning.ifBlank { reasoning.toString() }).ifBlank { null }
            val assistantId = sink.save(
                NewMessage(
                    MessageRole.ASSISTANT, content, reasoningText, fin.stats,
                    prefillTokens = fin.stats.nPrompt.takeIf { it > 0 },
                    thinkingMs = thinkingMs.takeIf { reasoningText != null }
                )
            )
            emit(AgentEvent.MessageSaved(assistantId, MessageRole.ASSISTANT))
            // The engine now holds exactly: ... + this prompt + this answer. After a turn with pictures it does
            // not (its KV holds image positions), so the next turn must re-send the history as text.
            // After a cut the engine holds something else than the saved message (it rolled the turn back, or kept
            // the dropped part), so the next round re-sends the history.
            if (cutFakeResponse || (engineRound == 0 && request.images.isNotEmpty())) {
                engineController.invalidateState()
            } else {
                engineController.commitState(ContextPlanner.stateKey(request.sessionId, assistantId, system))
            }
            engineRound++
            lastEngineMsgId = assistantId
            turns.add(ChatTurn(ChatTurn.USER, prompt))
            turns.add(ChatTurn(ChatTurn.ASSISTANT, content))

            val payloads = ToolProtocol.extractPayloads(content)
            // No tools in this chat: a <tool_call> the model writes anyway (imitating earlier calls in the history,
            // or out of habit) is not run; the answer ends there instead of a round of "tool not enabled".
            if (payloads.isEmpty() || !toolsEnabled) {
                emit(AgentEvent.Done)
                return@flow
            }

            if (toolRounds >= maxToolRounds) {
                val text = "Tool call limit reached ($maxToolRounds rounds, Settings → Tools → Agent steps). " +
                    "No further tools were run; say \"continue\" to let the agent go on."
                emit(AgentEvent.Notice(text))
                val id = sink.save(NewMessage(MessageRole.TOOL, text))
                emit(AgentEvent.MessageSaved(id, MessageRole.TOOL))
                emit(AgentEvent.Done)
                return@flow
            }
            toolRounds++

            val results = ArrayList<Pair<String, String>>()
            var malformedReason: String? = null
            val calls = ArrayList<Pair<String, String>>() // (name, arguments JSON) of the calls that parsed
            for ((payload, _) in payloads.take(MAX_CALLS_PER_ROUND)) {
                when (val parsed = ToolProtocol.parseCall(payload)) {
                    is ToolCallParseResult.Malformed -> malformedReason = malformedReason ?: parsed.reason
                    is ToolCallParseResult.Ok -> calls.add(parsed.call.name to parsed.call.arguments)
                }
            }
            // The steps limit above caps a long chain; this stops a model that is stuck sooner: the exact same call
            // (same tool, same arguments) round after round never gets anywhere new.
            val signature = calls.joinToString("\n") { it.first + "\u0000" + it.second }
            if (signature.isNotEmpty() && signature == lastCallSignature) identicalRounds++ else identicalRounds = 0
            lastCallSignature = signature.ifEmpty { null }
            if (identicalRounds >= MAX_IDENTICAL_ROUNDS) {
                val text = "The model made the same tool call ${identicalRounds + 1} times in a row, so it was stopped. " +
                    "Send a message (for example \"continue\") to let it try again."
                emit(AgentEvent.Notice(text))
                val id = sink.save(NewMessage(MessageRole.TOOL, text))
                emit(AgentEvent.MessageSaved(id, MessageRole.TOOL))
                emit(AgentEvent.Done)
                return@flow
            }

            val toolsStartedAt = System.currentTimeMillis()
            // Status events from the tools (which call starts, live progress) arrive on this channel and are emitted by
            // the loop below while the tools run, so the chat shows what is happening instead of a frozen line.
            val live = Channel<AgentEvent>(Channel.UNLIMITED)
            val toolCtx = ToolContext(
                request.sessionId, assistantId,
                onOutput = { text -> live.trySend(AgentEvent.ToolOutput(text)) },
                onProgress = { text -> live.trySend(AgentEvent.ToolProgress(text)) }
            )
            // ask_user on and nothing asked yet: the first web call of the message waits for the user's permission,
            // unless the model asks its own question in this round before it.
            val firstWeb = calls.indexOfFirst { it.first in WEB_ACCESS_TOOL_NAMES && it.first in enabledNames }
            val firstAsk = calls.indexOfFirst { it.first == "ask_user" }
            val webBlock: String? = if (firstWeb < 0 || (firstAsk in 0 until firstWeb)) null else {
                when (val answer = askForWeb(calls[firstWeb].first, calls[firstWeb].second)) {
                    null -> null
                    WEB_NO -> "Not run: the user does not want the web used for this message. Answer without it, " +
                        "from your own knowledge, and do not call web tools again."
                    else -> "Not run. The user answered this directly instead of the web: \"$answer\". Use this as the " +
                        "result; it is first-hand information from the user and takes precedence. Do not call web tools " +
                        "for it again."
                }
            }
            val brotherArgs = calls.filter { it.first == BIG_BROTHER_TOOL_NAME && it.first in enabledNames }.map { it.second }
            val brotherBlock: String? = if (brotherArgs.isEmpty() || brotherCalls >= MAX_BROTHER_CALLS_PER_MESSAGE) null else {
                when (val answer = askForBrother(brotherArgs)) {
                    null -> null
                    WEB_NO -> "Not run: the user does not want the larger model asked for this message. Answer from your " +
                        "own knowledge and do not call $BIG_BROTHER_TOOL_NAME again."
                    else -> "Not run. The user answered this directly instead of the larger model: \"$answer\". Use this as " +
                        "the result; it is first-hand information from the user and takes precedence. Do not ask the larger " +
                        "model for it again."
                }
            }
            // Decided in call order before anything runs (the reads below may run side by side): repeats and calls
            // over the web budget get a short note; page reads are capped to a share of the free context.
            val freeTokens = (engineController.loadedModel()?.nCtx ?: 0) - fin.stats.nPast
            val preset = arrayOfNulls<String>(calls.size)
            for (i in calls.indices) {
                val (name, args) = calls[i]
                if (name !in enabledNames || (webBlock != null && name in WEB_ACCESS_TOOL_NAMES)) continue
                if (brotherBlock != null && name == BIG_BROTHER_TOOL_NAME) continue
                val o = runCatching { org.json.JSONObject(args) }.getOrNull() ?: continue
                when (name) {
                    "web_search" -> {
                        val key = "s:" + o.optString("query").trim().lowercase()
                        preset[i] = when {
                            key in webSeen -> NOTE_WEB_REPEAT
                            webSearches >= MAX_WEB_SEARCHES_PER_MESSAGE -> NOTE_WEB_BUDGET
                            else -> { webSeen.add(key); webSearches++; null }
                        }
                    }
                    BIG_BROTHER_TOOL_NAME -> {
                        val key = "b:" + BigBrotherTool.messageOf(o).lowercase()
                        preset[i] = when {
                            key in webSeen -> NOTE_WEB_REPEAT
                            brotherCalls >= MAX_BROTHER_CALLS_PER_MESSAGE -> NOTE_BROTHER_BUDGET
                            else -> { webSeen.add(key); brotherCalls++; null }
                        }
                    }
                    in WEB_PAGE_TOOL_NAMES -> {
                        val url = normalizeUrl(o.optString("url"))
                        val key = if (name == "extract_webpage") "e:$url\u0000${o.optString("query").trim().lowercase()}" else "r:$url"
                        preset[i] = when {
                            key in webSeen || (name == "read_webpage" && "r:$url" in webSeen) -> NOTE_WEB_REPEAT
                            pageReads >= MAX_PAGE_READS_PER_MESSAGE -> NOTE_WEB_BUDGET
                            else -> {
                                webSeen.add(key); pageReads++
                                if (name == "read_webpage" && freeTokens > 0) {
                                    // ~3 characters per token; at most a fifth of the free context per page.
                                    val cap = (freeTokens * 3 / 5).coerceIn(500, 6000)
                                    val asked = o.optInt("max_chars", 2500)
                                    if (asked > cap) calls[i] = name to o.put("max_chars", cap).toString()
                                }
                                null
                            }
                        }
                    }
                }
            }
            suspend fun runOne(name: String, args: String): String {
                if (webBlock != null && name in WEB_ACCESS_TOOL_NAMES) return webBlock
                if (brotherBlock != null && name == BIG_BROTHER_TOOL_NAME) return brotherBlock
                if (name == "ask_user") askedThisTurn = true
                live.trySend(AgentEvent.ToolStarted(name, args))
                return when {
                    name == "request_tools" && name in enabledNames -> {
                        val out = toolManager.executeToolCall(name, args, toolCtx)
                        // Granted: its tools can be called from the next round on (the grammar learns their names).
                        ToolGroups.grantedIn(listOf("[request_tools]\n" + out.substringAfter("[request_tools]").trimStart()))
                            .forEach { g ->
                                val names = ToolGroups.GROUPS[g]?.second.orEmpty().intersect(registered)
                                enabledNames.addAll(names)
                                grantedNow.addAll(names)
                            }
                        toolGrammar = grammarFor(enabledNames)
                        out
                    }
                    name in enabledNames -> toolManager.executeToolCall(name, args, toolCtx, preApproved = name in grantedNow)
                    !toolsEnabled -> "Error: tools are disabled. Answer without them."
                    // A tool of a group that is off (perhaps granted for an earlier task): ask for it again.
                    "request_tools" in enabledNames && ToolGroups.GROUPS.any { name in it.value.second } -> {
                        val g = ToolGroups.GROUPS.entries.first { name in it.value.second }.key
                        "Error: '$name' needs the $g tools: call request_tools with group \"$g\" first."
                    }
                    else -> "Error: tool '$name' is not enabled. Enabled tools: ${enabledNames.sorted().joinToString(", ")}."
                }
            }
            // Calls that only read from the network do not depend on each other: run them side by side, so a round
            // with three page reads costs the slowest one, not the sum. Anything else keeps its order.
            val outputs: List<String> = coroutineScope {
                val work = async {
                    if (calls.size > 1 && calls.all { it.first in enabledNames && toolManager.isParallelSafe(it.first) }) {
                        coroutineScope { calls.mapIndexed { i, c -> async { preset[i] ?: runOne(c.first, c.second) } }.awaitAll() }
                    } else {
                        calls.mapIndexed { i, c -> preset[i] ?: runOne(c.first, c.second) }
                    }
                }
                while (true) {
                    val done = select<Boolean> {
                        live.onReceive { emit(it); false }
                        work.onAwait { true }
                    }
                    if (done) break
                }
                while (true) emit(live.tryReceive().getOrNull() ?: break)
                work.await()
            }
            live.close()
            if (calls.isNotEmpty()) emit(AgentEvent.ToolsFinished(calls.map { it.first }, System.currentTimeMillis() - toolsStartedAt))
            for (i in calls.indices) results.add(calls[i].first to outputs[i])

            // In AUTO mode, follow a successful/attempted web search with image results only when explicitly enabled.
            // Reuse the model's web query rather than spending another generation just to formulate an image query.
            if (settings.isWebSearchEnabled && settings.imageSearchEnabled && settings.autoImageSearchAfterWebSearch &&
                webBlock == null && calls.any { it.first == "web_search" } && calls.none { it.first == "image_search" } &&
                "image_search" in enabledNames && !stopRequested
            ) {
                val webCall = calls.first { it.first == "web_search" }
                val query = runCatching { org.json.JSONObject(webCall.second).optString("query") }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: searchQueryFrom(request.prompt)
                val imageArgs = org.json.JSONObject().put("query", query).toString()
                emit(AgentEvent.ToolStarted("image_search", imageArgs))
                results.add("image_search" to toolManager.executeToolCall("image_search", imageArgs, toolCtx))
            }

            val toolMs = System.currentTimeMillis() - toolsStartedAt

            prompt = when {
                results.isEmpty() -> {
                    val reason = malformedReason ?: "unknown error"
                    emit(AgentEvent.Notice("The model produced an invalid tool call ($reason); asking it to retry."))
                    ToolProtocol.malformedFeedback(reason)
                }
                malformedReason != null -> {
                    ToolProtocol.wrapResults(results + ("tool_call" to "Error: another call could not be parsed ($malformedReason)."))
                }
                else -> ToolProtocol.wrapResults(results)
            }
            val toolId = sink.save(NewMessage(MessageRole.TOOL, prompt, toolMs = toolMs))
            emit(AgentEvent.MessageSaved(toolId, MessageRole.TOOL))
            if (stopRequested) {
                emit(AgentEvent.Notice(NOTE_STOPPED))
                emit(AgentEvent.Done)
                return@flow
            }
            // Loop (compaction and the context-full check run at its top):`prompt` (the tool response) is sent as the next user turn. lastEngineMsgId stays the
            // assistant message, which is what the engine holds.
        }
    }

    /**
     * Asks the loaded model for a summary of the oldest turns (`turns[0 until cut]`), folding in [previous], the
     * summary of even older messages. Null when it produced nothing usable, was stopped, or failed.
     *
     * When the engine still holds this chat ([stateKey], same system prompt), the request is appended to it: the
     * engine reuses its KV cache and only reads the short request, so the cost is the summary's own tokens. Otherwise
     * (another chat or a helper call ran in between, pictures in the context, a server model) the old turns are sent
     * as their own short conversation with [Compaction.SUMMARIZER_SYSTEM], which is a full prefill of that part.
     */
    private suspend fun summarize(
        turns: List<ChatTurn>,
        cut: Int,
        previous: String,
        system: String,
        stateKey: String,
        nCtx: Int,
        sessionId: String,
        sampling: SamplingOverride?
    ): String? {
        val maxTokens = Compaction.summaryTokens(nCtx)
        val maxWords = maxTokens * 3 / 5
        val request = if (engineController.holdsState(stateKey)) {
            GenerationRequest(
                system = system,
                history = turns,
                prompt = Compaction.inContextPrompt(previous, maxWords, turns.getOrNull(cut)?.content),
                expectedKey = stateKey,
                maxTokens = maxTokens,
                think = false,
                sampling = sampling
            )
        } else {
            GenerationRequest(
                system = Compaction.SUMMARIZER_SYSTEM,
                history = turns.subList(0, cut).map { it.copy(content = Compaction.clip(it.content)) },
                prompt = Compaction.summaryPrompt(previous, maxWords),
                expectedKey = "$sessionId:compact:${System.nanoTime()}",
                maxTokens = maxTokens,
                think = false,
                sampling = sampling
            )
        }
        var finished: EngineEvent.Finished? = null
        return try {
            engineController.generate(request).collect { event -> if (event is EngineEvent.Finished) finished = event }
            val result = finished
            if (result != null && result.ok && !result.cancelled) Compaction.cleanSummary(result.answer, nCtx) else null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Uses the current model to turn the user's intent into a concise web-search query.
     * The result is not shown as an assistant message and is never saved to chat history.
     * On generation failure/empty output, the caller safely falls back to the user's text.
     */
    private suspend fun generateSearchQuery(request: AgentRequest, turns: List<ChatTurn>): String {
        val prompt = """Create the best concise web search query for the user's latest request.
Use the conversation context only to resolve what the user means. Do not answer the request.
Return ONLY the search query, with no quotes, explanation, prefix, or markdown.
Prefer specific names, current/recent intent, and useful keywords. Keep it under 20 words.

Latest user request:
${request.prompt}""".trim()
        var finished: EngineEvent.Finished? = null
        return try {
            engineController.generate(
                GenerationRequest(
                    system = "You are a search-query writer. Output only one useful search query.",
                    // Only the last exchange: the whole chat would be a full prefill (other system prompt, no cache
                    // hit) before every answer; it is only needed to resolve what the user means.
                    history = turns.takeLast(SEARCH_QUERY_HISTORY_TURNS).map { it.copy(content = it.content.take(1500)) },
                    prompt = prompt,
                    expectedKey = "${request.sessionId}:search-query:${System.nanoTime()}",
                    maxTokens = 48,
                    think = false,
                    images = emptyList()
                )
            ).collect { event -> if (event is EngineEvent.Finished) finished = event }
            val result = finished
            if (result != null && result.ok && !result.cancelled) result.answer else ""
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun saveIfAny(
        sink: MessageSink,
        answer: CharSequence,
        reasoning: CharSequence,
        stats: GenerationStats?,
        note: String
    ): String? {
        if (answer.isBlank() && reasoning.isBlank()) return null
        return sink.save(
            NewMessage(
                MessageRole.ASSISTANT,
                answer.toString(),
                reasoning.toString().ifBlank { null },
                stats,
                note
            )
        )
    }

    companion object {
        /** Identical consecutive tool rounds after which the model is considered stuck. */
        const val MAX_IDENTICAL_ROUNDS = 8
        /** Turns of the chat the hidden search-query generation sees (the last user/assistant exchange). */
        const val SEARCH_QUERY_HISTORY_TURNS = 2
        const val MAX_WEB_SEARCHES_PER_MESSAGE = 2
        const val MAX_PAGE_READS_PER_MESSAGE = 3
        /** Questions to the big brother per user message: one, and one to follow up. */
        const val MAX_BROTHER_CALLS_PER_MESSAGE = 2
        /** How much of the text for the big brother the permission question shows. */
        private const val BROTHER_PREVIEW_CHARS = 1500
        const val NOTE_BROTHER_BUDGET = "Not run: the larger model was already asked often enough for this message. Answer now with what you have."
        const val NOTE_WEB_REPEAT = "Not run: already done above in this message, the result is unchanged. Use it; do not repeat this call."
        const val NOTE_WEB_BUDGET = "Not run: the web budget of this message is used up. Answer now with what you have."

        /** Same page however the model spells it: no fragment, no trailing slash, lower-case scheme and host. */
        fun normalizeUrl(url: String): String {
            val u = url.trim().substringBefore('#').trimEnd('/')
            val i = u.indexOf("://")
            if (i < 0) return u.lowercase()
            val hostEnd = u.indexOf('/', i + 3).let { if (it < 0) u.length else it }
            return u.substring(0, hostEnd).lowercase() + u.substring(hostEnd)
        }
        const val MAX_CALLS_PER_ROUND = 16
        const val NOTE_STOPPED = "Stopped"

        /** Tools that use the web: with ask_user on, the user is asked before the first of them runs in a message. */
        val WEB_ACCESS_TOOL_NAMES = setOf("web_search", "image_search") + WEB_PAGE_TOOL_NAMES

        /** askForWeb's answer when the user said no to the web (or dismissed the question). */
        private const val WEB_NO = "\u0000no"

        /**
         * Non-null when the next round would not fit: [nPast] tokens already in the context, plus the tool result
         * (estimated at 3 characters per token, on the safe side) and room for an answer, against [nCtx].
         */
        fun contextFullNotice(nPast: Int, nextPrompt: String, nCtx: Int): String? {
            if (nPast <= 0 || nCtx <= 0) return null
            val needed = nPast + nextPrompt.length / 3 + CONTEXT_ANSWER_RESERVE
            if (needed < nCtx) return null
            return "The context is almost full ($nPast of $nCtx tokens used), so the agent stopped before the next step. " +
                "Raise Context size in Settings and reload the model, or start a new chat with a short summary of the task."
        }

        /** Tokens kept free for the model's next answer when checking [contextFullNotice]. */
        const val CONTEXT_ANSWER_RESERVE = 512

        fun buildSystemPrompt(
            settings: EngineSettings,
            toolsEnabled: Boolean,
            toolPrompt: String = "",
            alwaysSearch: Boolean = false,
            /** Summary of the oldest messages after an automatic compaction; empty = none. Goes last. */
            summary: String = ""
        ): String {
            val base = settings.systemPrompt.trim()
            val extras = buildList {
                when {
                    toolsEnabled && toolPrompt.isNotBlank() -> add(toolPrompt)
                    alwaysSearch -> add(ALWAYS_SEARCH_HINT)
                }
                if (settings.interactiveUiEnabled) add(INTERACTIVE_UI_HINT)
                if (summary.isNotBlank()) add(Compaction.systemBlock(summary))
            }
            return (listOf(base).filter { it.isNotBlank() } + extras).joinToString("\n\n").trim()
        }

        const val ALWAYS_SEARCH_HINT =
            "Web search results for the user's latest message are attached after it inside <tool_response> tags. " +
                "Use them when they are relevant and mention the source URLs you rely on. " +
                "If they are empty, irrelevant or an error, say so and answer from your own knowledge."

        /**
         * System-prompt text for Native UI. It is part of the cached prompt prefix, so it is short and never
         * changes per message: the model has to decide on its own, from the request, when a visual card fits.
         */
        const val INTERACTIVE_UI_HINT =
            "Native UI cards are ON. Use one WITHOUT being asked whenever the answer is a comparison (X vs Y, \"compare\", \"difference between\"), pros and cons, a table, a ranking, a timeline, steps or a plan, key numbers, a summary card, or slides: " +
                "write one short sentence, then ONE fenced ```bmoe-ui block. For normal chat, explanations, code and maths answer in plain text with no block. " +
                "The block is rendered with native Jetpack Compose; never use HTML, CSS or JavaScript, and never say you cannot make visuals.\n" +
                "Block = one compact, valid JSON object with short text. title is required, other fields optional: " +
                "{\"type\":\"rich\",\"title\":\"..\",\"description\":\"..\"," +
                "\"badges\":[{\"label\":\"..\",\"tone\":\"success|warning|danger|info|neutral\"}]," +
                "\"metrics\":[{\"label\":\"..\",\"value\":\"..\",\"detail\":\"..\"}]," +
                "\"comparison\":{\"leftTitle\":\"A\",\"rightTitle\":\"B\",\"rows\":[{\"label\":\"..\",\"left\":\"..\",\"right\":\"..\",\"highlight\":false}]}," +
                "\"slides\":[{\"title\":\"..\",\"subtitle\":\"..\",\"body\":\"..\"}]," +
                "\"lists\":[{\"title\":\"..\",\"style\":\"bullet|ordered\",\"items\":[{\"title\":\"..\",\"detail\":\"..\"}]}]," +
                "\"cards\":[{\"title\":\"..\",\"subtitle\":\"..\",\"body\":\"..\"}]," +
                "\"bars\":[{\"label\":\"..\",\"value\":70,\"valueLabel\":\"..\"}]," +
                "\"timeline\":[{\"time\":\"..\",\"title\":\"..\",\"detail\":\"..\",\"status\":\"done|current|upcoming\"}]," +
                "\"sections\":[{\"title\":\"..\",\"body\":\"..\"}]," +
                "\"actions\":[{\"label\":\"..\",\"prompt\":\"..\"}]}.\n" +
                "Example, \"compare cats and dogs\":\n```bmoe-ui\n" +
                "{\"type\":\"rich\",\"title\":\"Cats vs Dogs\",\"comparison\":{\"leftTitle\":\"Cats\",\"rightTitle\":\"Dogs\",\"rows\":[{\"label\":\"Care\",\"left\":\"Low\",\"right\":\"High\"},{\"label\":\"Exercise\",\"left\":\"Little\",\"right\":\"Daily walks\"}]}}\n```\n" +
                "Limits: 8 metrics/cards/slides, 12 rows/items/badges, 10 bars (0-100), 5 lists, 8 sections, 6 actions. Never invent measurements; label estimates. Actions send their prompt as a new user message."

        /** The user's message as a search query: first 200 characters, one line. */
        fun searchQueryFrom(message: String): String {
            var query = message.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
            query = query.replace(Regex("^(search query|query|web search|search for)\\s*[:：-]\\s*", RegexOption.IGNORE_CASE), "")
                .trim().trim('"', '\'', '`')
            return query.take(200)
        }

        /**
         * Tools the model may use this turn: file, code and utility tools by their switches, the web-page tools
         * whenever web search is on (plus web_search itself in AUTO mode, in ALWAYS mode the app searches).
         * Only tools that are registered count.
         */
        fun enabledToolNames(settings: EngineSettings, registered: Set<String>, external: Set<String> = emptySet()): Set<String> {
            val names = HashSet<String>()
            if (settings.toolsExternalEnabled) names.addAll(external)
            if (settings.toolsFilesEnabled) names.addAll(FILE_TOOL_NAMES)
            if (settings.toolsCodeEnabled) names.addAll(CODE_TOOL_NAMES)
            if (settings.toolsUtilitiesEnabled) names.addAll(UTILITY_TOOL_NAMES)
            if (settings.toolsTermuxEnabled) names.addAll(TERMUX_TOOL_NAMES)
            if (settings.toolsHelpEnabled) names.addAll(HELP_TOOL_NAMES)
            if (settings.toolsWikiEnabled) names.addAll(WIKI_TOOL_NAMES)
            if (settings.toolsAskUserEnabled) names.addAll(ASK_USER_TOOL_NAMES)
            if (settings.isWebSearchEnabled) {
                names.addAll(WEB_PAGE_TOOL_NAMES)
                // Image search is independently switchable so it can be removed from the model's tool list.
                if (settings.imageSearchEnabled) names.add("image_search")
                if (settings.webSearchMode == WebSearchMode.AUTO) names.add("web_search")
                if (settings.bigBrotherEnabled) names.add(BIG_BROTHER_TOOL_NAME)
            }
            return names.intersect(registered)
        }

        /** DB messages -> engine turns. Tool results are user turns; SYSTEM messages are not replayed. */
        fun historyToTurns(history: List<HistoryMessage>): List<ChatTurn> = history.mapNotNull {
            when (it.role) {
                MessageRole.USER, MessageRole.TOOL, MessageRole.CONTEXT -> ChatTurn(ChatTurn.USER, it.content)
                MessageRole.ASSISTANT -> ChatTurn(ChatTurn.ASSISTANT, it.content)
                MessageRole.SYSTEM, MessageRole.SUMMARY -> null
            }
        }
    }
}

/** Where messages are persisted (implemented by ChatRepository; faked in tests). */
interface MessageStore {
    suspend fun addMessage(sessionId: String, message: NewMessage): String
}
