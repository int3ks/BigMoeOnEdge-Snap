package com.bigmoe.onedge.core

import com.bigmoe.onedge.testutil.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

/** Talks to a real local HTTP server that refuses fields like a cloud API does. */
class RemoteChatClientTest {

    private lateinit var server: HttpServer
    private val sent = ArrayList<JSONObject>()
    private var refuses = setOf("chat_template_kwargs", "top_k")
    private var broken = false

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val o = JSONObject(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            sent.add(o)
            val bad = refuses.filter { o.has(it) }
            val (code, text) = when {
                broken -> 400 to """[{"error":{"code":400,"message":"Please pass a valid API key"}}]"""
                bad.isNotEmpty() -> 400 to """[{"error":{"code":400,"message":"${bad.joinToString(" ") { "Unknown name \\\"$it\\\": Cannot find field." }}"}}]"""
                else -> 200 to "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}\n\ndata: [DONE]\n\n"
            }
            val bytes = text.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    private fun entry() = RemoteServer(name = "S", baseUrl = "http://127.0.0.1:${server.address.port}/v1", model = "m")
    private fun request(think: Boolean = true) = GenerationRequest(system = "s", history = emptyList(), prompt = "q", expectedKey = "", maxTokens = 50, think = think, sampling = SamplingOverride(temperature = 0.8f, topP = 0.9f, topK = 40, minP = 0.05f, repeatPenalty = 1.1f))

    private fun ask(client: RemoteChatClient) = runBlocking {
        client.generate(entry(), request(), emptyList(), "q").toList().last() as EngineEvent.Finished
    }

    @Test
    fun aRefusedFieldIsLeftOutAndRemembered() {
        val client = RemoteChatClient()
        val first = ask(client)
        assertTrue(first.error, first.ok)
        assertEquals("Hi", first.answer)
        assertEquals(2, sent.size)
        assertTrue(sent[1].has("temperature") && sent[1].getInt("max_tokens") == 50)
        ask(client)
        assertEquals("no second detour", 3, sent.size)
    }

    @Test
    fun anotherErrorIsShownInOneLineWithoutARetry() {
        broken = true
        val r = ask(RemoteChatClient())
        assertFalse(r.ok)
        assertEquals(1, sent.size)
        assertTrue(r.error, r.error.startsWith("Server: API key refused (HTTP 400)") && '\n' !in r.error)
    }

    @Test
    fun googleNeverGetsLlamaServersFields() {
        val google = RemoteServer(name = "G", baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", model = "gemini")
        val o = RemoteChatClient.requestBody(google, request(think = false), emptyList(), "q")
        listOf("chat_template_kwargs", "top_k", "min_p", "repeat_penalty").forEach { assertFalse(it, o.has(it)) }
        assertEquals("low", o.getString("reasoning_effort"))
        assertFalse(RemoteChatClient.requestBody(google, request(), emptyList(), "q").has("reasoning_effort"))
        assertTrue(RemoteChatClient.requestBody(entry(), request(), emptyList(), "q").has("chat_template_kwargs"))
    }

    @Test
    fun openAisOtherNameForTheTokenLimit() {
        val o = JSONObject().put("max_tokens", 5)
        val refused = RemoteChatClient.refusedFields(o, "Unsupported parameter: 'max_tokens'. Use 'max_completion_tokens' instead.")
        refused.forEach { RemoteChatClient.dropField(o, it) }
        assertEquals(5, o.getInt("max_completion_tokens"))
        assertFalse(o.has("max_tokens"))
    }
}
