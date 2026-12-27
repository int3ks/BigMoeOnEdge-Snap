package com.bigmoe.onedge.tools

import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.testutil.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

/** Talks to a real local HTTP server, like WebSearchToolTest. */
class BigBrotherToolTest {

    private lateinit var server: HttpServer
    private var path = ""
    private var auth: String? = null
    private var sent = ""
    private var status = 200
    private var delayMs = 0L
    private var body = """{"choices":[{"message":{"role":"assistant","content":"<think>hm</think>\n42"}}]}"""

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            path = ex.requestURI.path
            auth = ex.requestHeaders.getFirst("Authorization")
            sent = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            Thread.sleep(delayMs)
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    private fun tool() = BigBrotherTool { id ->
        RemoteServer(id = id, name = "Big", baseUrl = "http://127.0.0.1:${server.address.port}/v1beta/openai/", apiKey = "KEY", model = "big-1")
    }.apply { serverIds = listOf("b") }

    private fun args(question: String) = JSONObject().put("question", question)

    private fun errorOf(block: suspend () -> Unit): String = runBlocking {
        try { block(); "" } catch (e: ToolInputException) { e.message.orEmpty() }
    }

    @Test
    fun sendsOnlyWhatTheModelWroteAndReturnsTheAnswer() = runBlocking {
        val r = tool().execute(args("How much is 6 * 7?"))
        assertTrue(r, r.startsWith("Larger model (Big): 42\n"))
        assertEquals("/v1beta/openai/chat/completions", path)
        assertEquals("Bearer KEY", auth)
        val o = JSONObject(sent)
        // Cloud APIs refuse fields they do not know.
        assertEquals(setOf("model", "messages", "stream"), o.keys().asSequence().toSet())
        assertEquals(2, o.getJSONArray("messages").length())
        assertEquals("How much is 6 * 7?", o.getJSONArray("messages").getJSONObject(1).getString("content"))
    }

    @Test
    fun errorsSayWhatHappenedAndToGoOnAlone() {
        status = 429
        body = """[{"error":{"code":429,"message":"Quota exceeded"}}]"""
        val quota = errorOf { tool().execute(args("q")) }
        assertTrue(quota, quota.contains("429") && quota.contains("Quota exceeded") && quota.contains("own knowledge"))
        status = 200
        body = """{"choices":[{"message":{"content":null}}]}"""
        assertTrue(errorOf { tool().execute(args("q")) }.contains("empty answer"))
        assertTrue(errorOf { tool().execute(args(" ")) }.contains("empty"))
        assertTrue(errorOf { BigBrotherTool { null }.apply { serverIds = listOf("gone") }.execute(args("q")) }.contains("no larger model"))
    }

    @Test
    fun aUsedUpLimitMovesOnToTheNextServerAndIsRemembered() = runBlocking {
        val hits = ArrayList<String>()
        server.createContext("/full/") { ex ->
            hits.add("full"); ex.requestBody.readBytes()
            ex.responseHeaders.add("Retry-After", "60")
            ex.sendResponseHeaders(429, 0); ex.responseBody.close()
        }
        val base = "http://127.0.0.1:${server.address.port}"
        val all = mapOf(
            "a" to RemoteServer(id = "a", name = "Full", baseUrl = "$base/full"),
            "b" to RemoteServer(id = "b", name = "Next", baseUrl = base)
        )
        val tool = BigBrotherTool { all[it] }.apply { serverIds = listOf("a", "gone", "b") }
        assertTrue(tool.execute(args("q")).startsWith("Larger model (Next): 42"))
        assertEquals(listOf("full"), hits)
        assertEquals(listOf("Next", "Full"), tool.askOrder().map { it.name })
        tool.execute(args("q"))
        assertEquals("the paused one is not asked again", listOf("full"), hits)
        assertEquals("after the time it named", listOf("Full", "Next"), tool.askOrder(System.currentTimeMillis() + 61_000).map { it.name })

        // Nobody answers: every reason is named once.
        status = 401
        val none = errorOf { tool.execute(args("q")) }
        assertTrue(none, none.contains("Full: limit") && none.contains("Next: API key refused") && none.contains("own knowledge"))
        // Only a model on the device gets help, no server model.
        tool.answeringPath = "/storage/emulated/0/Models/x.gguf"
        assertEquals(listOf("Full", "Next"), tool.servers().map { it.name })
        tool.answeringPath = RemoteServer(name = "Other", baseUrl = base).path
        assertTrue(tool.servers().isEmpty())
    }

    @Test
    fun pauseTakesTheTimeTheServerNames() {
        assertEquals(60_000L, BigBrotherClient.pauseFor(429, "60", ""))
        assertEquals(34_000L, BigBrotherClient.pauseFor(429, null, """{"retryDelay": "34s"}"""))
        assertEquals(600_000L, BigBrotherClient.pauseFor(503, null, ""))
        assertEquals("a wrong key is a mistake, not a limit", 0L, BigBrotherClient.pauseFor(401, null, ""))
    }

    @Test
    fun aStreamedAnswerShowsWhatHappensAndEndsAtItsLimit() = runBlocking {
        fun delta(json: String) = "data: {\"choices\":[{\"delta\":$json}]}\n\n"
        body = ": hi\n\n" + delta("""{"role":"assistant","content":null,"reasoning":"hm"}""") + delta("""{"content":"Forty"}""") +
            delta("""{"content":"-two."}""") + "data: [DONE]\n\n"
        val lines = ArrayList<String>()
        val r = tool().execute(args("q"), ToolContext("s", "m") { lines.add(it) })
        assertTrue(r, r.startsWith("Larger model (Big): Forty-two.\n"))
        assertTrue(lines.toString(), lines.any { "connecting" in it } && lines.any { "waiting at most 30" in it } && lines.any { "thinking" in it } && lines.any { "Forty" in it })
        body = delta("""{"content":"${"word ".repeat(400)}"}""")
        assertTrue(BigBrotherClient.ask(tool().servers().single(), "q", 100).length < 130)
        body = "data: {\"error\":{\"code\":503,\"message\":\"busy\"}}\n\n"
        assertTrue(errorOf { tool().execute(args("q")) }.contains("overloaded"))
    }

    @Test
    fun aSilentServerIsGivenUpAndAWrongKeyIsNamed() = runBlocking {
        delayMs = 1_500
        val silent = try { BigBrotherClient.ask(tool().servers().single(), "q", 100, silenceMs = 300); "" } catch (e: ServerFailure) { e.message.orEmpty() }
        assertTrue(silent, silent.startsWith("no answer within"))
        assertTrue(BigBrotherClient.httpError(400, """[{"error":{"code":400,"message":"Please pass a valid API key"}}]""").startsWith("API key refused"))
        // Only Google is asked for less thinking.
        fun effort(url: String, model: String) = BigBrotherClient.requestBody(RemoteServer(name = "s", baseUrl = url, model = model), "q", 100).has("reasoning_effort")
        assertTrue(effort("https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.8-flash"))
        assertFalse(effort("http://pc:8080", "x"))
    }

    @Test
    fun cancellingClosesTheConnectionAtOnce() = runBlocking {
        delayMs = 4_000
        val started = System.currentTimeMillis()
        val call = async { tool().execute(args("q")) }
        delay(500)
        call.cancelAndJoin()
        assertTrue("took ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 2_500)
    }

    @Test
    fun noServerWithoutAChoice() {
        assertTrue(BigBrotherTool { error("not asked") }.servers().isEmpty())
        assertNull(BigBrotherClient.answerOf("""{"error":{"message":"x"}}"""))
    }

    @Test
    fun aLongAnswerIsCutAtASentenceOrAWord() {
        assertEquals("Short.", BigBrotherClient.clip("Short.", 100))
        val sentences = "This is a sentence of forty characters. ".repeat(10)
        val cut = BigBrotherClient.clip(sentences, 100)
        assertTrue(cut, cut.length <= 125 && cut.endsWith("characters."))
        val words = BigBrotherClient.clip("word ".repeat(100), 100)
        assertTrue(words, words.length <= 127 && words.endsWith("word …"))
        assertFalse(BigBrotherClient.clip("x".repeat(500), 100).length > 127)
    }

    @Test
    fun theDescriptionNamesTheOccasions() {
        val tool = tool()
        assertTrue(tool.description, tool.description.contains("BEFORE you answer") && tool.description.contains("exact facts"))
        tool.whenToAsk = BigBrotherWhen.ON_REQUEST
        assertTrue(tool.description, tool.description.contains("Only when the user tells you") && !tool.description.contains("BEFORE"))
        // Read by a slow model with every new chat.
        BigBrotherWhen.entries.forEach { tool.whenToAsk = it; assertTrue("${it.name} ${tool.description.length}", tool.description.length < 520) }
    }

    @Test
    fun baseUrlKeepsTheVersionItNames() {
        fun url(base: String) = RemoteServer(name = "s", baseUrl = base).endpoint("models")
        assertEquals("http://pc:8080/v1/models", url("http://pc:8080"))
        assertEquals("http://pc:8080/v1/models", url("http://pc:8080/v1/"))
        assertEquals("https://openrouter.ai/api/v1/models", url("https://openrouter.ai/api/v1"))
        assertEquals("https://g.example/v1beta/openai/models", url("https://g.example/v1beta/openai/"))
    }
}
