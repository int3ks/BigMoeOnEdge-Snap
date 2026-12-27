package com.bigmoe.onedge.core

import com.bigmoe.onedge.tools.BigBrotherClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The models a server offers (GET /models), so nobody has to type a model name. Never wakes a machine. */
object RemoteModels {

    class Failure(message: String) : Exception(message)

    /** Model names for the chat, sorted; throws [Failure] with a readable reason. */
    suspend fun list(server: RemoteServer): List<String> = withContext(Dispatchers.IO) {
        val conn = try {
            URL(server.endpoint("models")).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw Failure(t("invalid address"))
        }
        try {
            conn.connectTimeout = 5_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/json")
            if (server.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.apiKey.trim()}")
            val code = conn.responseCode
            if (code !in 200..299) {
                val text = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                throw Failure(BigBrotherClient.httpError(code, text))
            }
            parse(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }, server.isGoogle)
                .ifEmpty { throw Failure(t("the server names no models")) }
        } catch (e: java.io.IOException) {
            throw Failure(t("not reachable ({0})", e.message ?: e.javaClass.simpleName))
        } finally {
            conn.disconnect()
        }
    }

    /** What a test request to a model gave: [ms] until the answer, or [note] = usable, but not right now. */
    data class Usable(val name: String, val ms: Long?, val note: String? = null)

    /**
     * Whether to test the listed models: Google names many that an account may not use. Not for other servers, since a
     * PC (LM Studio, llama-swap) would load one model after the other for it.
     */
    fun testsModels(server: RemoteServer): Boolean = server.isGoogle

    /** One tiny request per model, a few at a time; [onResult] gets each outcome, null = not usable with this account. */
    suspend fun test(server: RemoteServer, names: List<String>, onResult: (Usable?) -> Unit) = coroutineScope {
        val slots = Semaphore(PARALLEL)
        // As they come in, in the caller's context: one slow model does not hold back the others.
        names.map { name -> async { onResult(slots.withPermit { withContext(Dispatchers.IO) { probe(server, name) } }) } }.awaitAll()
        Unit
    }

    internal fun probe(server: RemoteServer, name: String): Usable? {
        val started = System.nanoTime()
        val conn = URL(server.endpoint("chat/completions")).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5_000
            conn.readTimeout = 15_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (server.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.apiKey.trim()}")
            val body = JSONObject().put("model", name).put("max_tokens", 1)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.use { it.readBytes() }
                Usable(name, (System.nanoTime() - started) / 1_000_000)
            } else outcome(name, code, runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty())
        } catch (e: java.io.IOException) {
            Usable(name, null, t("no answer right now"))
        } finally {
            conn.disconnect()
        }
    }

    /** A limit or an overload passes; everything else (unknown, retired, not for chat, not in this plan) does not. */
    internal fun outcome(name: String, code: Int, error: String): Usable? = when {
        code == 429 && NO_QUOTA.containsMatchIn(error) -> null
        code == 429 -> Usable(name, null, t("limit used up for now"))
        code >= 500 -> Usable(name, null, t("overloaded right now"))
        else -> null
    }

    private const val PARALLEL = 5
    /** Google's wording for a model that a free account has no requests for at all. */
    private val NO_QUOTA = Regex("limit: 0\\b")

    /** Google may list its models as "models/<name>"; the plain name is what its documentation uses for requests. */
    internal fun parse(json: String, google: Boolean): List<String> {
        val data = runCatching { JSONObject(json).optJSONArray("data") }.getOrNull() ?: return emptyList()
        val all = (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id")?.trim()?.ifEmpty { null } }
            .map { if (google) it.removePrefix("models/") else it }.distinct().sorted()
        // Only a convenience: when nothing is left, the names say nothing about their use, so show all of them.
        return all.filterNot { NOT_FOR_CHAT.containsMatchIn(it) }.ifEmpty { all }
    }

    private val NOT_FOR_CHAT = Regex(
        "(^|[-_/.])(embedding|embed|imagen|veo|lyria|tts|aqa|whisper|moderation|dall-e|sora|live|image|audio|realtime|transcribe|robotics)([-_/.:]|\\d|$)",
        RegexOption.IGNORE_CASE
    )
}
