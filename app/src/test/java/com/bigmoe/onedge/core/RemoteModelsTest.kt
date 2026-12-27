package com.bigmoe.onedge.core

import com.bigmoe.onedge.testutil.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class RemoteModelsTest {

    private fun json(vararg ids: String) = """{"object":"list","data":[${ids.joinToString(",") { "{\"id\":\"$it\"}" }}]}"""

    @Test
    fun googlesNamesAreThoseForRequestsAndOnlyChatModelsStay() {
        val list = RemoteModels.parse(
            json("models/gemini-3.8-flash", "models/gemini-3.5-flash-lite", "models/gemini-embedding-2", "models/imagen-4.0-generate",
                "models/gemini-2.5-flash-image", "models/gemini-2.5-flash-preview-tts", "models/veo-3.1", "models/gemini-live-1"), google = true
        )
        assertEquals(listOf("gemini-3.5-flash-lite", "gemini-3.8-flash"), list)
    }

    @Test
    fun otherServersKeepTheirNamesAndAreNeverEmptiedByTheFilter() {
        assertEquals(listOf("Qwen4-35B-A3B-Q4_0.gguf", "models/x"), RemoteModels.parse(json("models/x", "Qwen4-35B-A3B-Q4_0.gguf"), google = false))
        assertEquals(listOf("alive-7b", "imagery-chat"), RemoteModels.parse(json("alive-7b", "imagery-chat"), google = false))
        assertEquals(listOf("nomic-embed-text"), RemoteModels.parse(json("nomic-embed-text"), google = false))
        assertTrue(RemoteModels.parse("<html>", google = false).isEmpty())
    }

    @Test
    fun onlyModelsThatAnswerOrWillLaterAreListed() = runBlocking {
        val replies = mapOf(
            "good" to (200 to "{}"),
            "retired" to (404 to """[{"error":{"message":"This model is no longer available to new users."}}]"""),
            "paid" to (429 to """[{"error":{"message":"Quota exceeded for metric: free_tier_requests, limit: 0, model: paid"}}]"""),
            "full" to (429 to """[{"error":{"message":"Quota exceeded, limit: 20"}}]"""),
            "busy" to (503 to "{}")
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val o = org.json.JSONObject(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val (code, text) = replies.getValue(o.getString("model"))
            ex.sendResponseHeaders(code, text.length.toLong())
            ex.responseBody.use { it.write(text.toByteArray()) }
        }
        server.start()
        try {
            val results = ArrayList<RemoteModels.Usable?>()
            RemoteModels.test(RemoteServer(name = "S", baseUrl = "http://127.0.0.1:${server.address.port}"), replies.keys.toList()) { results.add(it) }
            assertEquals("one result per model", 5, results.size)
            assertEquals(listOf("busy", "full", "good"), results.filterNotNull().map { it.name }.sorted())
            assertEquals(listOf("good"), results.filterNotNull().filter { it.ms != null }.map { it.name })
        } finally {
            server.stop(0)
        }
        assertTrue(!RemoteModels.testsModels(RemoteServer(name = "PC", baseUrl = "http://192.168.1.20:8080")))
    }

    @Test
    fun asksTheServerWithTheKeyAndNamesAFailure() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val ok = ex.requestURI.path == "/v1/models" && ex.requestHeaders.getFirst("Authorization") == "Bearer K"
            val bytes = (if (ok) json("m1") else """{"error":{"message":"bad key"}}""").toByteArray()
            ex.sendResponseHeaders(if (ok) 200 else 401, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val s = RemoteServer(name = "S", baseUrl = "http://127.0.0.1:${server.address.port}", apiKey = "K")
            assertEquals(listOf("m1"), RemoteModels.list(s))
            val error = try { RemoteModels.list(s.copy(apiKey = "wrong")); "" } catch (e: RemoteModels.Failure) { e.message.orEmpty() }
            assertTrue(error, error.startsWith("API key refused (HTTP 401)"))
        } finally {
            server.stop(0)
        }
    }
}
