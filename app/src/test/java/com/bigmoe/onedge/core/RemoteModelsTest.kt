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
