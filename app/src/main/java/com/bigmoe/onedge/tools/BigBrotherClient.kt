package com.bigmoe.onedge.tools

import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.core.t
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

/** This server did not answer. [pauseMs] > 0: it goes last for that long (BigBrotherTool). */
class ServerFailure(message: String, val pauseMs: Long) : Exception(message)

/**
 * One short question to a larger model over an OpenAI-compatible API, for BigBrotherTool and the Test button in the
 * settings. The answer is streamed, so the chat can show what happens, a silent server is given up early, and an
 * answer that gets too long is cut off at once. It never wakes a machine: one that is off just does not answer.
 */
object BigBrotherClient {
    private const val CONNECT_TIMEOUT_MS = 5_000
    /** Longest silence: without any sign for that long the server is given up (free cloud tiers can hang for minutes). */
    const val SILENCE_MS = 30_000
    /** Longest whole answer, thinking included. */
    const val MAX_MS = 90_000L
    /** How long a server goes last when it does not say itself when it can be asked again. */
    private const val PAUSE_MS = 10 * 60_000L
    private val RETRY_DELAY = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)")
    private val SENTENCE_END = Regex("[.!?](?=\\s)")

    /** The answer, at most about [maxChars] long; throws [ServerFailure]. [onProgress] gets short lines for the chat. */
    suspend fun ask(server: RemoteServer, message: String, maxChars: Int, silenceMs: Int = SILENCE_MS, onProgress: (String) -> Unit = {}): String =
        withTimeoutOrNull(MAX_MS) { request(server, requestBody(server, message, maxChars), maxChars, silenceMs, onProgress) }
            ?: throw ServerFailure(t("no complete answer within {0} s", MAX_MS / 1000), PAUSE_MS)

    /** The blocking request; cancelling (Stop, the cancel button, the time limit) closes the connection at once. */
    private suspend fun request(server: RemoteServer, body: JSONObject, maxChars: Int, silenceMs: Int, onProgress: (String) -> Unit): String = coroutineScope {
        val active = AtomicReference<HttpURLConnection?>(null)
        val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { active.get()?.disconnect() } }
        }
        try {
            async(Dispatchers.IO) {
                var sent = false
                val conn = try {
                    URL(server.endpoint("chat/completions")).openConnection() as HttpURLConnection
                } catch (e: Exception) {
                    throw ServerFailure(t("invalid address"), 0)
                }
                active.set(conn)
                try {
                    onProgress(t("{0}: connecting…", server.name))
                    conn.requestMethod = "POST"
                    conn.connectTimeout = CONNECT_TIMEOUT_MS
                    conn.readTimeout = silenceMs
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Accept", "text/event-stream, application/json")
                    if (server.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.apiKey.trim()}")
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    sent = true
                    onProgress(t("{0}: question sent, waiting at most {1} s", server.name, silenceMs / 1000))
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val text = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                        throw ServerFailure(httpError(code, text), pauseFor(code, conn.getHeaderField("Retry-After"), text))
                    }
                    val answer = Answer(server.name, maxChars, onProgress)
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        while (true) if (answer.line(r.readLine() ?: break)) break
                    }
                    clip(answer.text().ifEmpty { throw ServerFailure(t("empty answer"), 0) }, maxChars)
                } catch (e: java.io.IOException) {
                    ensureActive() // closed by a cancel: that is not a failure of the server
                    throw ServerFailure(
                        if (sent && e is SocketTimeoutException) t("no answer within {0} s", silenceMs / 1000)
                        else t("not reachable ({0})", e.message ?: e.javaClass.simpleName),
                        PAUSE_MS
                    )
                } finally {
                    conn.disconnect()
                }
            }.await()
        } finally {
            closer.cancel()
        }
    }

    /** Collects a streamed answer line by line; a server that ignores "stream" and sends one JSON object works, too. */
    internal class Answer(private val name: String, private val maxChars: Int, private val onProgress: (String) -> Unit) {
        private val content = StringBuilder()
        private val plain = StringBuilder()
        private var thinking = false
        private var shownAt = 0L

        /** True = complete, or already longer than what is used of it. */
        fun line(raw: String): Boolean {
            if (!raw.startsWith("data:")) {
                if (content.isEmpty() && !raw.startsWith(":") && !raw.startsWith("event:")) plain.append(raw).append('\n')
                return false
            }
            val data = raw.removePrefix("data:").trim()
            if (data == "[DONE]") return true
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return false
            o.optJSONObject("error")?.let {
                val code = it.optInt("code", 500)
                throw ServerFailure(httpError(code, data), pauseFor(code, null, data))
            }
            val delta = o.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: return false
            if (!thinking && content.isEmpty() && (textOf(delta, "reasoning_content") + textOf(delta, "reasoning")).isNotEmpty()) {
                thinking = true
                onProgress(t("{0} is thinking…", name))
            }
            content.append(textOf(delta, "content"))
            val text = visible(content.toString())
            val now = System.currentTimeMillis()
            if (text.isNotEmpty() && now - shownAt >= 200) {
                shownAt = now
                onProgress(t("{0} answers:", name) + " " + text.takeLast(80))
            }
            return text.length > limitOf(maxChars)
        }

        fun text(): String = if (content.isNotEmpty()) visible(content.toString()) else answerOf(plain.toString()).orEmpty()
    }

    private fun textOf(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key)

    /** [text] without a leading reasoning block; empty while that block is still open. */
    private fun visible(text: String): String {
        val s = text.trim()
        return if (s.startsWith("<think>")) s.substringAfter("</think>", "").trim() else s
    }

    /** Only fields every OpenAI-compatible server knows; less thinking for Google, which documents how to ask for it. */
    internal fun requestBody(server: RemoteServer, message: String, maxChars: Int): JSONObject {
        val system = "A small, slow AI model asks you; every word costs it time. Reply with the bare answer in the " +
            "language of the question, one word if that is enough, never more than $maxChars characters. " +
            "Plain text, no introduction, no repeated question, no Markdown. If you are unsure, add \"unsure\"."
        val body = JSONObject().put(
            "messages",
            JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", message))
        ).put("stream", true)
        if (server.model.isNotBlank()) body.put("model", server.model)
        if (server.isGoogle) body.put("reasoning_effort", "low")
        return body
    }

    private fun limitOf(maxChars: Int) = maxChars + maxChars / 4

    /** For a model that ignores the length: cut after the last whole sentence, else the last word, that fits. */
    internal fun clip(text: String, maxChars: Int): String {
        val limit = limitOf(maxChars)
        if (text.length <= limit) return text
        val head = text.substring(0, limit)
        val sentence = SENTENCE_END.findAll(head).lastOrNull()?.range?.first ?: -1
        if (sentence >= limit / 2) return head.substring(0, sentence + 1)
        return head.substringBeforeLast(' ', head).trimEnd() + " …"
    }

    /** The text of an unstreamed answer; null when there is none. */
    internal fun answerOf(json: String): String? {
        val message = runCatching { JSONObject(json) }.getOrNull()
            ?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return null
        return visible(textOf(message, "content")).ifEmpty { null }
    }

    internal fun httpError(code: Int, body: String, maxDetail: Int = 120): String {
        // {"error": {"message": ..}}; Google wraps the same object in an array.
        val root = runCatching { JSONTokener(body).nextValue() }.getOrNull()
        val o = root as? JSONObject ?: (root as? JSONArray)?.optJSONObject(0)
        val detail = (o?.optJSONObject("error")?.optString("message") ?: o?.optString("error")).orEmpty()
            .ifBlank { body }.replace(Regex("\\s+"), " ").trim().take(maxDetail)
        val what = when {
            // Google answers a wrong key with 400.
            code == 401 || code == 403 || (code == 400 && detail.contains("API key", ignoreCase = true)) -> t("API key refused (HTTP {0})", code)
            code == 404 -> t("address or model unknown (HTTP 404)")
            code == 429 -> t("limit used up for now (HTTP 429)")
            code == 503 -> t("overloaded right now (HTTP 503)")
            else -> "HTTP $code"
        }
        return what + (if (detail.isEmpty()) "" else ": $detail")
    }

    /** Used-up limit, empty balance or overload: the time the server names (header, or Google's retryDelay), else [PAUSE_MS]. */
    internal fun pauseFor(code: Int, retryAfter: String?, body: String): Long {
        if (code != 429 && code != 402 && code < 500) return 0
        val seconds = retryAfter?.trim()?.toDoubleOrNull()?.toLong() ?: RETRY_DELAY.find(body)?.groupValues?.get(1)?.toLongOrNull()
        return seconds?.let { it.coerceIn(5, 24 * 3600) * 1000 } ?: PAUSE_MS
    }
}
