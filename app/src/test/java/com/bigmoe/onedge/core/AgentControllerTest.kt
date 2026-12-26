package com.bigmoe.onedge.core

import com.bigmoe.onedge.data.local.datastore.EngineSettings
import com.bigmoe.onedge.data.local.datastore.WebSearchMode
import com.bigmoe.onedge.data.local.entity.MessageRole
import com.bigmoe.onedge.tools.Tool
import com.bigmoe.onedge.tools.ToolManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AgentControllerTest {

    private val cfg = testLoadConfig()

    private class RecordingSink : MessageSink {
        val saved = ArrayList<NewMessage>()
        override suspend fun save(message: NewMessage): String {
            saved.add(message)
            return "id${saved.size}"
        }
    }

    private class FakeSearchTool(private val reply: String = "RESULT-TEXT") : Tool {
        val calls = ArrayList<JSONObject>()
        override val name = "web_search"
        override val description = "search"
        override val parametersSchema = JSONObject("""{"type":"object"}""")
        override suspend fun execute(arguments: JSONObject): String {
            calls.add(arguments)
            return reply
        }
    }

    private class Env(scope: TestScope, reply: String = "RESULT-TEXT") {
        val fake = FakeEngineBackend()
        val engine = EngineController({ fake }, UnconfinedTestDispatcher(scope.testScheduler))
        val tool = FakeSearchTool(reply)
        val tools = ToolManager().apply { registerTool(tool) }
        val agent = AgentController(engine, tools)
        val sink = RecordingSink()
    }

    private suspend fun env(scope: TestScope, reply: String = "RESULT-TEXT"): Env {
        val e = Env(scope, reply)
        e.engine.loadModel(File.createTempFile("model", ".gguf").apply { deleteOnExit() }.path, cfg)
        return e
    }

    private val call = """<tool_call>{"name":"web_search","arguments":{"query":"cats"}}</tool_call>"""
    private val withSearch = EngineSettings(isWebSearchEnabled = true, webSearchMode = WebSearchMode.AUTO)

    private fun req(history: List<HistoryMessage> = emptyList(), prompt: String = "hi", s: EngineSettings = withSearch, session: String = "s1") =
        AgentRequest(session, history, prompt, s)

    @Test
    fun plainAnswerIsStreamedSavedWithRealStatsAndCommitted() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("Hel", "lo")))
        val events = e.agent.runAgentLoop(req(), e.sink).toList()

        assertEquals("Hello", events.filterIsInstance<AgentEvent.Text>().joinToString("") { it.delta })
        val saved = e.sink.saved.single()
        assertEquals(MessageRole.ASSISTANT, saved.role)
        assertEquals("Hello", saved.content)
        assertEquals(2.5, saved.stats!!.tokensPerSecond, 0.0)
        assertEquals(40.0, saved.stats!!.cacheHitPct, 0.0)
        assertTrue(events.last() is AgentEvent.Done)

        // second turn in the same chat continues the engine's KV
        e.fake.script.add(ScriptedTurn(tokens = listOf("again")))
        val hist = listOf(HistoryMessage("u1", MessageRole.USER, "hi"), HistoryMessage("id1", MessageRole.ASSISTANT, "Hello"))
        e.agent.runAgentLoop(req(hist, "more"), e.sink).toList()
        assertTrue(e.fake.calls[0].clearKv)
        assertFalse(e.fake.calls[1].clearKv)
        assertEquals("more", e.fake.calls[1].prompt)
    }

    @Test
    fun editedMessageIsRegeneratedFromTheHistoryBeforeItAndReplaysTheEngine() = runTest {
        val e = env(this)
        // original two-turn conversation; the engine holds all of it
        e.fake.script.add(ScriptedTurn(tokens = listOf("first answer")))
        e.agent.runAgentLoop(req(prompt = "first question"), e.sink).toList()
        val hist = listOf(HistoryMessage("u1", MessageRole.USER, "first question"), HistoryMessage("id1", MessageRole.ASSISTANT, "first answer"))
        e.fake.script.add(ScriptedTurn(tokens = listOf("second answer")))
        e.agent.runAgentLoop(req(hist, "second question"), e.sink).toList()

        // the person edits the SECOND question: history is what came before it, the engine state is invalidated
        e.engine.invalidateState()
        e.fake.script.add(ScriptedTurn(tokens = listOf("new ", "answer")))
        val before = e.sink.saved.size
        val events = e.agent.runAgentLoop(req(hist, "second question, edited"), e.sink).toList()

        val call = e.fake.calls.last()
        assertTrue("engine state must be rebuilt, not continued", call.clearKv)
        assertEquals("second question, edited", call.prompt)
        assertEquals(listOf(ChatTurn("user", "first question"), ChatTurn("assistant", "first answer")), call.history)
        assertEquals("new answer", events.filterIsInstance<AgentEvent.Text>().joinToString("") { it.delta })
        val saved = e.sink.saved.drop(before).single()
        assertEquals(MessageRole.ASSISTANT, saved.role)
        assertEquals("new answer", saved.content)
        assertNotNull("telemetry is stored with the regenerated answer", saved.stats)
    }

    @Test
    fun editingTheFirstMessageSendsNoHistory() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("old")))
        e.agent.runAgentLoop(req(prompt = "old question"), e.sink).toList()
        e.engine.invalidateState()
        e.fake.script.add(ScriptedTurn(tokens = listOf("fresh")))
        e.agent.runAgentLoop(req(emptyList(), "edited question"), e.sink).toList()
        val call = e.fake.calls.last()
        assertTrue(call.clearKv)
        assertTrue(call.history.isEmpty())
        assertEquals("edited question", call.prompt)
    }

    @Test
    fun switchingChatsResetsAndReplaysSavedTurns() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("a")))
        e.agent.runAgentLoop(req(session = "chatA"), e.sink).toList()

        e.fake.script.add(ScriptedTurn(tokens = listOf("b")))
        val hist = listOf(
            HistoryMessage("x1", MessageRole.USER, "old question"),
            HistoryMessage("x2", MessageRole.ASSISTANT, "old answer")
        )
        e.agent.runAgentLoop(req(hist, "new question", session = "chatB"), e.sink).toList()
        val c = e.fake.calls[1]
        assertTrue(c.clearKv)
        assertEquals(listOf(ChatTurn("user", "old question"), ChatTurn("assistant", "old answer")), c.history)
        assertEquals("new question", c.prompt)
    }

    @Test
    fun systemPromptChangeForcesReplay() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("a")))
        e.agent.runAgentLoop(req(s = EngineSettings(systemPrompt = "v1")), e.sink).toList()
        e.fake.script.add(ScriptedTurn(tokens = listOf("b")))
        val hist = listOf(HistoryMessage("u", MessageRole.USER, "hi"), HistoryMessage("id1", MessageRole.ASSISTANT, "a"))
        e.agent.runAgentLoop(req(hist, "x", EngineSettings(systemPrompt = "v2")), e.sink).toList()
        assertTrue(e.fake.calls[1].clearKv)
        assertEquals("v2", e.fake.calls[1].system)
    }

    @Test
    fun toolCallRunsToolAndFeedsResultBackAsFollowUpTurn() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("Let me check. ", call)))
        e.fake.script.add(ScriptedTurn(tokens = listOf("Cats are great.")))
        val events = e.agent.runAgentLoop(req(prompt = "tell me about cats"), e.sink).toList()

        assertEquals("cats", e.tool.calls.single().getString("query"))
        assertTrue(events.any { it is AgentEvent.ToolStarted })
        // tool call is never shown as text
        assertFalse(events.filterIsInstance<AgentEvent.Text>().joinToString("") { it.delta }.contains("tool_call"))

        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.ASSISTANT), e.sink.saved.map { it.role })
        assertTrue(e.sink.saved[0].content.contains("<tool_call>"))
        assertTrue(e.sink.saved[1].content.contains("RESULT-TEXT"))

        val second = e.fake.calls[1]
        assertFalse("tool follow-up continues the KV instead of replaying", second.clearKv)
        assertTrue(second.prompt.startsWith("<tool_response>"))
        assertTrue(second.prompt.contains("RESULT-TEXT"))
        assertTrue("tools described in the system prompt", e.fake.calls[0].system.contains("<tool_call>"))
    }

    @Test
    fun cancelledToolGoesBackToTheModelWhichDecides() = runTest {
        // A tool whose result says the user cancelled it (what ToolManager returns after the Cancel button).
        val e = env(this, reply = "Error: " + ToolManager.CANCELLED_BY_USER + " after 3s; the command was stopped.")
        e.fake.script.add(ScriptedTurn(tokens = listOf(call)))
        e.fake.script.add(ScriptedTurn(tokens = listOf("It was cancelled, so I will try another way.")))
        val events = e.agent.runAgentLoop(req(), e.sink).toList()

        assertEquals("the model gets the result and answers", 2, e.fake.calls.size)
        assertTrue(e.fake.calls[1].prompt.contains(ToolManager.CANCELLED_BY_USER))
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.ASSISTANT), e.sink.saved.map { it.role })
        assertFalse(events.any { it is AgentEvent.Notice && it.text == AgentController.NOTE_STOPPED })
    }

    @Test
    fun inventedToolResponseIsCutAndTheRealToolRuns() = runTest {
        val e = env(this)
        // The model writes its call and then, instead of stopping, invents the result itself.
        e.fake.script.add(ScriptedTurn(tokens = listOf("Running it. ", call, "\n<tool_", "response>\n/usr/bin/python3: can't open file '/root/x.pdf'", "</tool_response> Wait, ...")))
        e.fake.script.add(ScriptedTurn(tokens = listOf("Done.")))
        val events = e.agent.runAgentLoop(req(), e.sink).toList()

        assertEquals("the real tool ran", 1, e.tool.calls.size)
        val first = e.sink.saved[0].content
        assertTrue(first.contains("<tool_call>"))
        assertFalse(first, first.contains("tool_response") || first.contains("/root/") || first.contains("Wait"))
        assertFalse(events.filterIsInstance<AgentEvent.Text>().joinToString("") { it.delta }.contains("/root/"))
        assertTrue("the next round gets the real result", e.fake.calls[1].prompt.contains("RESULT-TEXT"))
        assertTrue("history is re-sent after the cut", e.fake.calls[1].clearKv)
        assertEquals("Done.", e.sink.saved.last().content)
    }

    @Test
    fun afterToolRoundNextUserTurnStillContinues() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf(call)))
        e.fake.script.add(ScriptedTurn(tokens = listOf("final")))
        e.agent.runAgentLoop(req(), e.sink).toList()   // saves id1 (assistant), id2 (tool), id3 (assistant)

        e.fake.script.add(ScriptedTurn(tokens = listOf("more")))
        val hist = listOf(
            HistoryMessage("u1", MessageRole.USER, "hi"),
            HistoryMessage("id1", MessageRole.ASSISTANT, call),
            HistoryMessage("id2", MessageRole.TOOL, e.sink.saved[1].content),
            HistoryMessage("id3", MessageRole.ASSISTANT, "final")
        )
        e.agent.runAgentLoop(req(hist, "thanks"), e.sink).toList()
        assertFalse(e.fake.calls[2].clearKv)
    }

    @Test
    fun replayedHistoryMapsToolMessagesToUserTurns() {
        val turns = AgentController.historyToTurns(
            listOf(
                HistoryMessage("1", MessageRole.USER, "q"),
                HistoryMessage("2", MessageRole.ASSISTANT, "call"),
                HistoryMessage("3", MessageRole.TOOL, "<tool_response>r</tool_response>"),
                HistoryMessage("4", MessageRole.SYSTEM, "ignored")
            )
        )
        assertEquals(listOf("user", "assistant", "user"), turns.map { it.role })
    }

    @Test
    fun malformedToolCallGetsCorrectiveFeedbackAndRecovers() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("<tool_call>{nope</tool_call>")))
        e.fake.script.add(ScriptedTurn(tokens = listOf("Sorry, answering directly.")))
        val events = e.agent.runAgentLoop(req(), e.sink).toList()
        assertTrue(e.tool.calls.isEmpty())
        assertTrue(events.any { it is AgentEvent.Notice })
        assertTrue(e.fake.calls[1].prompt.contains("could not be parsed"))
        assertEquals(MessageRole.ASSISTANT, e.sink.saved.last().role)
        assertEquals("Sorry, answering directly.", e.sink.saved.last().content)
    }

    @Test
    fun toolLoopStopsAfterMaxRounds() = runTest {
        val e = env(this)
        val maxSteps = 3
        repeat(maxSteps + 1) { e.fake.script.add(ScriptedTurn(tokens = listOf(call))) }
        val events = e.agent.runAgentLoop(req(s = withSearch.copy(agentMaxSteps = maxSteps)), e.sink).toList()
        assertEquals(maxSteps, e.tool.calls.size)
        assertEquals(maxSteps + 1, e.fake.calls.size)
        assertTrue(events.filterIsInstance<AgentEvent.Notice>().any { it.text.contains("limit") })
    }

    @Test
    fun aModelRepeatingTheSameCallForeverIsStopped() = runTest {
        val e = env(this)
        repeat(AgentController.MAX_IDENTICAL_ROUNDS + 3) { e.fake.script.add(ScriptedTurn(tokens = listOf(call))) }
        val events = e.agent.runAgentLoop(req(), e.sink).toList()
        // the first call plus MAX_IDENTICAL_ROUNDS identical repeats are answered; the next identical one stops the turn
        assertEquals(AgentController.MAX_IDENTICAL_ROUNDS, e.tool.calls.size)
        assertTrue(events.filterIsInstance<AgentEvent.Notice>().any { it.text.contains("same tool call") })
        assertTrue(events.last() is AgentEvent.Done)
    }

    @Test
    fun toolsDisabledDoesNotRunTheTool() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf(call)))
        e.fake.script.add(ScriptedTurn(tokens = listOf("ok")))
        e.agent.runAgentLoop(req(s = EngineSettings(isWebSearchEnabled = false, webSearchMode = WebSearchMode.AUTO)), e.sink).toList()
        // No tools in the chat: a call the model writes anyway is not run, and the answer ends there (no second round).
        assertTrue(e.tool.calls.isEmpty())
        assertEquals(1, e.fake.calls.size)
        assertFalse(e.fake.calls[0].system.contains("<tool_call>"))
    }

    @Test
    fun cancelledTurnSavesPartialWithNoteAndSkipsTools() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("part", "ial ", call), cancelled = true))
        val events = e.agent.runAgentLoop(req(), e.sink).toList()
        val saved = e.sink.saved.single()
        assertEquals(AgentController.NOTE_STOPPED, saved.note)
        assertTrue(e.tool.calls.isEmpty())
        assertTrue(events.last() is AgentEvent.Done)
    }

    @Test
    fun engineErrorIsShownAndNothingEmptyIsSaved() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(ok = false, error = "decode failed"))
        val events = e.agent.runAgentLoop(req(), e.sink).toList()
        assertEquals("decode failed", events.filterIsInstance<AgentEvent.Notice>().single().text)
        assertTrue(e.sink.saved.isEmpty())
        assertTrue(events.last() is AgentEvent.Done)
    }

    @Test
    fun afterAnErrorTheNextTurnReplays() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("a")))
        e.agent.runAgentLoop(req(), e.sink).toList()
        e.fake.script.add(ScriptedTurn(ok = false, error = "decode failed"))
        val hist = listOf(HistoryMessage("u", MessageRole.USER, "hi"), HistoryMessage("id1", MessageRole.ASSISTANT, "a"))
        e.agent.runAgentLoop(req(hist, "q2"), e.sink).toList()
        e.fake.script.add(ScriptedTurn(tokens = listOf("c")))
        e.agent.runAgentLoop(req(hist + HistoryMessage("u2", MessageRole.USER, "q2"), "q2 again"), e.sink).toList()
        assertTrue(e.fake.calls[2].clearKv)
        // the unanswered "q2" is folded into the new prompt so roles keep alternating
        assertEquals("q2\n\nq2 again", e.fake.calls[2].prompt)
    }

    @Test
    fun enabledToolNamesFollowFileCodeAndWebModes() {
        val registered = setOf("read_file", "run_javascript", "web_search", "image_search", "read_webpage", "extract_webpage", "calculate", "get_datetime")
        val base = EngineSettings(toolsFilesEnabled = false, toolsCodeEnabled = false, toolsUtilitiesEnabled = false, isWebSearchEnabled = false)
        assertTrue(AgentController.enabledToolNames(base, registered).isEmpty())
        assertEquals(setOf("calculate", "get_datetime"), AgentController.enabledToolNames(base.copy(toolsUtilitiesEnabled = true), registered))
        assertTrue(AgentController.enabledToolNames(base.copy(toolsFilesEnabled = true), registered).contains("read_file"))
        assertTrue(AgentController.enabledToolNames(base.copy(toolsCodeEnabled = true), registered).contains("run_javascript"))
        val auto = base.copy(isWebSearchEnabled = true, webSearchMode = WebSearchMode.AUTO)
        assertTrue(AgentController.enabledToolNames(auto, registered).contains("web_search"))
        assertTrue(AgentController.enabledToolNames(auto, registered).contains("image_search"))
        val always = auto.copy(webSearchMode = WebSearchMode.ALWAYS)
        assertFalse(AgentController.enabledToolNames(always, registered).contains("web_search"))
        assertTrue(AgentController.enabledToolNames(always, registered).contains("image_search"))
        assertFalse(AgentController.enabledToolNames(always.copy(imageSearchEnabled = false), registered).contains("image_search"))
        assertTrue(AgentController.enabledToolNames(always, registered).contains("read_webpage"))
    }

    private val brotherCall = """<tool_call>{"name":"ask_big_brother","arguments":{"question":"Why?"}}</tool_call>"""

    /** The model asks the big brother once, then answers. Returns the question the user saw and the engine's calls. */
    private suspend fun askBrother(scope: TestScope, s: EngineSettings, answer: String?): Pair<List<String>, Env> {
        val e = env(scope)
        // An address nothing listens on: a call that is allowed fails with "not reachable".
        e.tools.registerTool(com.bigmoe.onedge.tools.BigBrotherTool { id ->
            RemoteServer(id = id, name = "Big", baseUrl = "http://127.0.0.1:1").takeIf { id == "b" }
        })
        val asked = ArrayList<String>()
        e.tools.registerTool(com.bigmoe.onedge.tools.AskUserTool { e.tools.questionHandler })
        e.tools.questionHandler = com.bigmoe.onedge.tools.UserQuestionHandler { q -> asked.add(q.question); answer }
        e.fake.script.add(ScriptedTurn(tokens = listOf(brotherCall)))
        e.fake.script.add(ScriptedTurn(tokens = listOf("done")))
        e.agent.runAgentLoop(req(s = s), e.sink).toList()
        return asked to e
    }

    @Test
    fun bigBrotherAsksFirstShowsTheTextAndRespectsANo() = runTest {
        val s = withSearch.copy(bigBrotherEnabled = true, bigBrotherServerIds = listOf("b"), toolsAskUserEnabled = true)
        val (asked, e) = askBrother(this, s, null)
        assertTrue(asked.single(), asked.single().contains("Big") && asked.single().endsWith("Why?"))
        assertTrue(e.fake.calls[1].prompt.contains("does not want the larger model"))

        val (_, allowed) = askBrother(this, s, "Yes, ask")
        assertTrue(allowed.fake.calls[1].prompt, allowed.fake.calls[1].prompt.contains("not reachable"))
    }

    @Test
    fun bigBrotherIsOnlyOfferedWithAServerAndItsSwitch() = runTest {
        val s = withSearch.copy(bigBrotherEnabled = true, bigBrotherServerIds = listOf("b"))
        fun offered(e: Env) = e.fake.calls[0].system.contains("ask_big_brother")
        assertTrue(offered(askBrother(this, s, null).second))
        assertFalse(offered(askBrother(this, s.copy(bigBrotherServerIds = listOf("gone")), null).second))
        assertFalse(offered(askBrother(this, s.copy(bigBrotherEnabled = false), null).second))
        assertFalse(offered(askBrother(this, s.copy(isWebSearchEnabled = false), null).second))
    }

    @Test
    fun systemPromptBuilderAppendsToolsOnlyWhenEnabled() {
        val s = EngineSettings(systemPrompt = "Base")
        assertEquals("Base", AgentController.buildSystemPrompt(s, false, "TOOLS"))
        assertEquals("Base\n\nTOOLS", AgentController.buildSystemPrompt(s, true, "TOOLS"))
        assertEquals("Base", AgentController.buildSystemPrompt(s, true, ""))
        val interactive = AgentController.buildSystemPrompt(s.copy(interactiveUiEnabled = true), false)
        assertTrue(interactive.contains("bmoe-ui"))
        assertTrue(interactive.contains("native Jetpack Compose"))
        assertTrue(interactive.contains("never use HTML"))
        assertEquals("Base", AgentController.buildSystemPrompt(s.copy(interactiveUiEnabled = false), false))
    }

    @Test
    fun alwaysModeSearchesFirstAndHandsResultsToTheModelInOneTurn() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("latest Among Us roles 2026")))
        e.fake.script.add(ScriptedTurn(tokens = listOf("According to the results, yes.")))
        val always = EngineSettings(isWebSearchEnabled = true, webSearchMode = WebSearchMode.ALWAYS)
        val events = e.agent.runAgentLoop(req(prompt = "is the sky blue?", s = always), e.sink).toList()

        assertEquals("latest Among Us roles 2026", e.tool.calls.single().getString("query"))
        assertTrue(events.any { it is AgentEvent.ToolStarted })
        // saved: TOOL (search results) then the answer
        assertEquals(listOf(MessageRole.TOOL, MessageRole.ASSISTANT), e.sink.saved.map { it.role })
        assertEquals(2, e.fake.calls.size) // hidden query-generation pass + normal answer pass
        assertTrue(e.fake.calls[0].prompt.contains("Latest user request:"))
        val call = e.fake.calls[1]
        assertTrue(call.prompt.startsWith("is the sky blue?"))
        assertTrue(call.prompt.contains("<tool_response>"))
        assertTrue(call.prompt.contains("RESULT-TEXT"))
        assertTrue("always-mode system prompt explains the attached results", call.system.contains("Web search results"))
        assertFalse("no tool protocol in always mode", call.system.contains("<tool_call>"))
    }

    @Test
    fun alwaysModeReplayMatchesTheLiveTurn() {
        // live prompt = message + "\n\n" + tool result; replay merges USER + TOOL turns with the same join
        val hist = listOf(
            HistoryMessage("u1", MessageRole.USER, "q"),
            HistoryMessage("t1", MessageRole.TOOL, "<tool_response>r</tool_response>"),
            HistoryMessage("a1", MessageRole.ASSISTANT, "ans")
        )
        val turns = ContextPlanner.normalize(AgentController.historyToTurns(hist))
        assertEquals(listOf(ChatTurn("user", "q\n\n<tool_response>r</tool_response>"), ChatTurn("assistant", "ans")), turns)
    }

    @Test
    fun searchQueryIsOneLineAndCapped() {
        assertEquals("a b c", AgentController.searchQueryFrom("a\n  b \n\nc"))
        assertEquals(200, AgentController.searchQueryFrom("x".repeat(500)).length)
    }

    @Test
    fun contextFullNoticeOnlyWhenTheNextRoundWouldNotFit() {
        assertEquals(null, AgentController.contextFullNotice(0, "x".repeat(9000), 4096)) // unknown context use
        assertEquals(null, AgentController.contextFullNotice(1000, "x".repeat(3000), 4096))
        val full = AgentController.contextFullNotice(3000, "x".repeat(3000), 4096)
        assertTrue(full!!.contains("3000 of 4096"))
    }

    @Test
    fun termuxSwitchEnablesRunShell() {
        val base = EngineSettings(toolsFilesEnabled = false, toolsCodeEnabled = false, toolsUtilitiesEnabled = false, isWebSearchEnabled = false)
        val registered = setOf("run_shell", "read_file")
        assertTrue(AgentController.enabledToolNames(base, registered).isEmpty())
        assertEquals(setOf("run_shell"), AgentController.enabledToolNames(base.copy(toolsTermuxEnabled = true), registered))
    }

    @Test
    fun toolGrammarIsSentWithTheEnabledToolsAndCanBeSwitchedOff() = runTest {
        val e = env(this)
        e.fake.script.add(ScriptedTurn(tokens = listOf("plain answer")))
        e.agent.runAgentLoop(req(), e.sink).toList()
        val grammar = e.fake.calls.single().toolGrammar
        assertTrue(grammar.startsWith("root ::= call"))
        assertTrue(grammar.contains("\"\\\"web_search\\\"\""))

        val off = env(this)
        off.fake.script.add(ScriptedTurn(tokens = listOf("plain answer")))
        off.agent.runAgentLoop(req(s = withSearch.copy(toolCallGrammar = false)), off.sink).toList()
        assertEquals("", off.fake.calls.single().toolGrammar)

        val noTools = env(this)
        noTools.fake.script.add(ScriptedTurn(tokens = listOf("plain answer")))
        noTools.agent.runAgentLoop(req(s = EngineSettings(isWebSearchEnabled = false)), noTools.sink).toList()
        assertEquals("", noTools.fake.calls.single().toolGrammar)
    }

    @Test
    fun roundsReportPrefillSpeedInputsAndToolRoundsAreTimed() = runTest {
        val e = env(this)
        val stats = GenerationStats(nGenerated = 5, nPrompt = 420, tokensPerSecond = 2.5, prefillSeconds = 0.5)
        e.fake.script.add(ScriptedTurn(tokens = listOf("Let me check. ", call), stats = stats))
        e.fake.script.add(ScriptedTurn(tokens = listOf("Cats are great."), stats = stats))
        val events = e.agent.runAgentLoop(req(prompt = "tell me about cats"), e.sink).toList()

        val rounds = events.filterIsInstance<AgentEvent.RoundStats>()
        assertEquals(2, rounds.size)
        assertEquals(420, rounds[0].prefillTokens)
        assertEquals(500L, rounds[0].prefillMs)
        assertEquals(2.5, rounds[0].tokensPerSecond, 0.0)
        assertNull(rounds[0].thinkingMs) // this turn had no reasoning

        val finished = events.filterIsInstance<AgentEvent.ToolsFinished>().single()
        assertEquals(listOf("web_search"), finished.names)
        assertTrue(finished.ms >= 0L)

        val tool = e.sink.saved.single { it.role == MessageRole.TOOL }
        assertNotNull(tool.toolMs)
        assertEquals(420, e.sink.saved.first { it.role == MessageRole.ASSISTANT }.prefillTokens)
    }
}
