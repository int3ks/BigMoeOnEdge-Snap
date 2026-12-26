package com.bigmoe.onedge.tools

import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.core.WakeOnLan
import com.bigmoe.onedge.core.t
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

const val BIG_BROTHER_TOOL_NAME = "ask_big_brother"

/**
 * ask_big_brother: the loaded model asks a larger one (Settings → Web search → Big brother), any server model of the
 * Models page: llama-server on the PC, OpenAI, OpenRouter, Google's OpenAI-compatible address ...
 *
 * The local model decides when to ask and what the other one needs to know; nothing of the chat is added by the app.
 * It writes and reads slowly, so both directions are short: one sentence there ([MAX_QUESTION_CHARS], enforced while it
 * is written, see ToolGrammar) and an answer of a few words to a short paragraph back ([maxAnswerChars], cut if longer).
 * Several server models can be chosen: they are asked in that order until one answers, so a used-up free limit moves on
 * to the next. One that reported its limit or was not reachable is tried last for a while ([pausedUntil]).
 * AgentController asks the user first (like for the web) and syncs [serverIds], [answeringPath] and [maxAnswerChars].
 */
class BigBrotherTool(private val serverOf: (String) -> RemoteServer?) : Tool {

    /** Ids of the chosen server models, in the order they are asked. */
    @Volatile var serverIds: List<String> = emptyList()
    /** Path of the loaded model: when it is a server model itself, it is not asked for help. */
    @Volatile var answeringPath: String? = null
    /** Length asked of the larger model (Settings → Web search → Answer length). */
    @Volatile var maxAnswerChars: Int = DEFAULT_ANSWER_CHARS

    /** Until when a server goes last. The whole entry is the key: after an edit (new API key, ...) it starts afresh. */
    private val pausedUntil = ConcurrentHashMap<RemoteServer, Long>()

    /** The chosen server models that still exist, in their order; empty = nobody to ask. */
    fun servers(): List<RemoteServer> = serverIds.distinct().mapNotNull(serverOf).filter { it.path != answeringPath }

    /** [servers] with the paused ones at the end: still tried, in case nobody else answers. */
    internal fun askOrder(now: Long = System.currentTimeMillis()): List<RemoteServer> =
        servers().partition { (pausedUntil[it] ?: 0L) <= now }.let { (ready, paused) -> ready + paused }

    override val name = BIG_BROTHER_TOOL_NAME
    override val category = ToolCategory.WEB
    override val parallelSafe = true
    override val description =
        "Ask a much larger AI model instead of guessing when a question is too hard for you. It cannot see this chat, " +
            "has no web access and knows no recent events."
    override val parametersSchema = toolSchema(
        listOf(
            Triple("question", "string", "ONE short sentence with every fact needed to answer it")
        ),
        listOf("question")
    )

    override fun describe(arguments: JSONObject) =
        t("Asking {0}: {1}", askOrder().firstOrNull()?.name ?: t("Big brother"), arguments.optString("question").trim().take(60))

    /** A big model may think for minutes, and a PC may have to wake up first. */
    override fun timeoutMs(arguments: JSONObject): Long = servers().let { list ->
        ANSWER_TIMEOUT_MS + (list.size - 1).coerceAtLeast(0) * (CONNECT_TIMEOUT_MS + NEXT_AFTER_MS) +
            list.filter { it.wolMac.isNotBlank() }.sumOf { it.wolTimeoutS.coerceIn(10, 600) * 1000L }
    }

    override suspend fun execute(arguments: JSONObject): String = execute(arguments, ToolContext.NONE)

    override suspend fun execute(arguments: JSONObject, ctx: ToolContext): String {
        val message = messageOf(arguments)
        if (message.isEmpty()) throw ToolInputException("\"question\" is empty")
        val order = askOrder()
        if (order.isEmpty()) throw ToolInputException("no larger model is set up; answer from your own knowledge")
        val failures = ArrayList<String>()
        order.forEachIndexed { i, server ->
            val next = order.getOrNull(i + 1)
            try {
                WakeOnLan.wakeAndWait(server) { ctx.onProgress(it) }?.let { throw ServerFailure(it.trimEnd('.'), PAUSE_MS) }
                val answer = post(server, requestBody(server, message, maxAnswerChars), if (next == null) ANSWER_TIMEOUT_MS else NEXT_AFTER_MS)
                pausedUntil.remove(server)
                return "Larger model (${server.name}): ${clip(answer, maxAnswerChars)}\nNow answer the user briefly from this."
            } catch (e: ServerFailure) {
                if (e.pauseMs > 0) pausedUntil[server] = System.currentTimeMillis() + e.pauseMs
                failures.add("${server.name}: ${e.message}")
                if (next != null) ctx.onProgress(t("{0} cannot answer now, asking {1}", server.name, next.name))
            }
        }
        throw ToolInputException("no larger model answered (${failures.joinToString("; ")}). $ANSWER_YOURSELF")
    }

    /** This server did not answer; the next one is asked. [pauseMs] > 0: it goes last for that long. */
    internal class ServerFailure(message: String, val pauseMs: Long) : Exception(message)

    /** The blocking request; cancelling (Stop, the cancel button, the time limit) closes the connection at once. */
    private suspend fun post(server: RemoteServer, body: JSONObject, readTimeoutMs: Long): String = coroutineScope {
        val active = AtomicReference<HttpURLConnection?>(null)
        val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { active.get()?.disconnect() } }
        }
        try {
            async(Dispatchers.IO) {
                val conn = URL(server.endpoint("chat/completions")).openConnection() as HttpURLConnection
                active.set(conn)
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = CONNECT_TIMEOUT_MS.toInt()
                    conn.readTimeout = readTimeoutMs.toInt()
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Accept", "application/json")
                    if (server.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.apiKey.trim()}")
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val text = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                        throw ServerFailure(httpError(code, text), pauseFor(code, conn.getHeaderField("Retry-After"), text))
                    }
                    answerOf(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                        ?: throw ServerFailure("empty answer", 0)
                } catch (e: java.io.IOException) {
                    ensureActive() // closed by a cancel: that is not a failure of the server
                    throw ServerFailure("not reachable (${e.message ?: e.javaClass.simpleName})", PAUSE_MS)
                } finally {
                    conn.disconnect()
                }
            }.await()
        } finally {
            closer.cancel()
        }
    }

    companion object {
        const val ANSWER_TIMEOUT_MS = 180_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        /** With another server to ask, one that has not answered by then is given up. */
        private const val NEXT_AFTER_MS = 60_000L
        /** How long a server goes last when it does not say itself when it can be asked again. */
        private const val PAUSE_MS = 10 * 60_000L
        private val RETRY_DELAY = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)")
        const val DEFAULT_ANSWER_CHARS = 250
        /** One sentence; the tool-call grammar does not let the model write more. */
        const val MAX_QUESTION_CHARS = 240
        private val SENTENCE_END = Regex("[.!?](?=\\s)")
        private const val ANSWER_YOURSELF = "Answer from your own knowledge and say that the larger model could not be asked."
        private val THINK = Regex("^\\s*<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)

        /** Exactly what is sent for a call besides the fixed instructions; the permission question shows it, too. */
        fun messageOf(arguments: JSONObject): String = arguments.optString("question").trim()

        /** Only fields every OpenAI-compatible server knows: cloud APIs refuse unknown ones. */
        internal fun requestBody(server: RemoteServer, message: String, maxAnswerChars: Int): JSONObject {
            val system = "A small, slow AI model asks you; every word costs it time. Reply with the bare answer in the " +
                "language of the question, one word if that is enough, never more than $maxAnswerChars characters. " +
                "Plain text, no introduction, no repeated question, no Markdown. If you are unsure, add \"unsure\"."
            val body = JSONObject().put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", message))
            )
            if (server.model.isNotBlank()) body.put("model", server.model)
            return body
        }

        /** For a model that ignores the length: cut after the last whole sentence, else the last word, that fits. */
        internal fun clip(text: String, maxChars: Int): String {
            val limit = maxChars + maxChars / 4
            if (text.length <= limit) return text
            val head = text.substring(0, limit)
            val sentence = SENTENCE_END.findAll(head).lastOrNull()?.range?.first ?: -1
            if (sentence >= limit / 2) return head.substring(0, sentence + 1)
            return head.substringBeforeLast(' ', head).trimEnd() + " …"
        }

        /** The answer's text without a leading reasoning block; null when there is none. */
        internal fun answerOf(json: String): String? {
            val message = runCatching { JSONObject(json) }.getOrNull()
                ?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return null
            if (message.isNull("content")) return null
            return THINK.replace(message.optString("content"), "").trim().ifEmpty { null }
        }

        internal fun httpError(code: Int, body: String): String {
            // {"error": {"message": ..}}; Google wraps the same object in an array.
            val root = runCatching { JSONTokener(body).nextValue() }.getOrNull()
            val o = root as? JSONObject ?: (root as? JSONArray)?.optJSONObject(0)
            val detail = (o?.optJSONObject("error")?.optString("message") ?: o?.optString("error")).orEmpty()
                .ifBlank { body }.trim().take(120)
            val what = when (code) {
                401, 403 -> "API key refused (HTTP $code)"
                404 -> "address or model unknown (HTTP 404)"
                429 -> "limit used up for now (HTTP 429)"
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
}
