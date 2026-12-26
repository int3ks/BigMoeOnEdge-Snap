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
import java.util.concurrent.atomic.AtomicReference

const val BIG_BROTHER_TOOL_NAME = "ask_big_brother"

/**
 * ask_big_brother: the loaded model asks a larger one (Settings → Web search → Big brother), any server model of the
 * Models page: llama-server on the PC, OpenAI, OpenRouter, Google's OpenAI-compatible address ...
 *
 * The local model decides when to ask and what the other one needs to know; nothing of the chat is added by the app.
 * It writes and reads slowly, so both directions are short: one sentence there ([MAX_QUESTION_CHARS], enforced while it
 * is written, see ToolGrammar) and an answer of a few words to a short paragraph back ([maxAnswerChars], cut if longer).
 * AgentController asks the user first (like for the web) and syncs [serverId] and [maxAnswerChars] before each run.
 */
class BigBrotherTool(private val serverOf: (String) -> RemoteServer?) : Tool {

    @Volatile var serverId: String = ""
    /** Length asked of the larger model (Settings → Web search → Answer length). */
    @Volatile var maxAnswerChars: Int = DEFAULT_ANSWER_CHARS

    /** The chosen server model; null = none chosen, or it was deleted. */
    fun server(): RemoteServer? = serverId.takeIf { it.isNotBlank() }?.let(serverOf)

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
        t("Asking {0}: {1}", server()?.name ?: t("Big brother"), arguments.optString("question").trim().take(60))

    /** A big model may think for minutes, and a PC may have to wake up first. */
    override fun timeoutMs(arguments: JSONObject): Long =
        ANSWER_TIMEOUT_MS + (server()?.takeIf { it.wolMac.isNotBlank() }?.let { it.wolTimeoutS.coerceIn(10, 600) * 1000L } ?: 0L)

    override suspend fun execute(arguments: JSONObject): String = execute(arguments, ToolContext.NONE)

    override suspend fun execute(arguments: JSONObject, ctx: ToolContext): String {
        val message = messageOf(arguments)
        if (message.isEmpty()) throw ToolInputException("\"question\" is empty")
        val server = server() ?: throw ToolInputException("no larger model is set up; answer from your own knowledge")
        WakeOnLan.wakeAndWait(server) { ctx.onProgress(it) }?.let { throw ToolInputException("$it $ANSWER_YOURSELF") }
        val answer = post(server, requestBody(server, message, maxAnswerChars))
        return "Larger model: ${clip(answer, maxAnswerChars)}\nNow answer the user briefly from this."
    }

    /** The blocking request; cancelling (Stop, the cancel button, the time limit) closes the connection at once. */
    private suspend fun post(server: RemoteServer, body: JSONObject): String = coroutineScope {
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
                    conn.connectTimeout = 15_000
                    conn.readTimeout = ANSWER_TIMEOUT_MS.toInt()
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Accept", "application/json")
                    if (server.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.apiKey.trim()}")
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val text = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                        throw ToolInputException(httpError(code, text))
                    }
                    answerOf(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                        ?: throw ToolInputException("the larger model sent an empty answer. $ANSWER_YOURSELF")
                } catch (e: java.io.IOException) {
                    ensureActive() // closed by a cancel: that is not a failure of the server
                    throw ToolInputException("the larger model is not reachable (${e.message ?: e.javaClass.simpleName}). $ANSWER_YOURSELF")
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
                .ifBlank { body }.trim().take(300)
            val what = when (code) {
                401, 403 -> "the larger model's server refused the API key (HTTP $code)"
                404 -> "the larger model's server does not know this address or model (HTTP 404)"
                429 -> "the larger model's request limit is used up for now (HTTP 429)"
                else -> "the larger model's server answered with HTTP $code"
            }
            return what + (if (detail.isEmpty()) "" else ": $detail") + ". " + ANSWER_YOURSELF
        }
    }
}
