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
 * AgentController asks the user first (like for the web) and syncs [serverId] and [maxAnswerChars] before each run.
 */
class BigBrotherTool(private val serverOf: (String) -> RemoteServer?) : Tool {

    @Volatile var serverId: String = ""
    /** Longest tool result the model gets (Settings → Tools); the big model is told to stay below it. */
    @Volatile var maxAnswerChars: Int = 3_500

    /** The chosen server model; null = none chosen, or it was deleted. */
    fun server(): RemoteServer? = serverId.takeIf { it.isNotBlank() }?.let(serverOf)

    override val name = BIG_BROTHER_TOOL_NAME
    override val category = ToolCategory.WEB
    override val parallelSafe = true
    override val description =
        "Ask a much larger AI model for help. Use it when the question needs deeper knowledge, harder reasoning, maths or " +
            "code than you can do reliably, instead of guessing; not for small talk or what you know well. It cannot see " +
            "this chat, has no web access and does not know recent events (use the web tools for those)."
    override val parametersSchema = toolSchema(
        listOf(
            Triple("question", "string", "the complete question, understandable without this chat"),
            Triple("context", "string", "only what is needed to answer it: facts, numbers, code, an excerpt; no private details that do not matter")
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
        return "Answer of ${server.model.ifBlank { server.name }} (a larger AI model without web access; it can be wrong, " +
            "above all about recent events). Base your answer on it:\n\n$answer"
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
        private const val ANSWER_YOURSELF = "Answer from your own knowledge and say that the larger model could not be asked."
        private val THINK = Regex("^\\s*<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)

        /** Exactly what is sent for a call besides the fixed instructions; the permission question shows it, too. */
        fun messageOf(arguments: JSONObject): String {
            val question = arguments.optString("question").trim()
            val context = arguments.optString("context").trim()
            return if (question.isEmpty() || context.isEmpty()) question else "$question\n\n$context"
        }

        /** Only fields every OpenAI-compatible server knows: cloud APIs refuse unknown ones. */
        internal fun requestBody(server: RemoteServer, message: String, maxAnswerChars: Int): JSONObject {
            // Room for the line above the answer, and a model rarely hits a length exactly.
            val limit = (maxAnswerChars * 7 / 10).coerceAtLeast(500)
            val system = "A small AI model running on a tablet asks you for help and passes your answer on to its user. " +
                "Answer in the language of the question. Start with the result, then the reasons that matter. " +
                "Say so when you are unsure. Be complete but compact: at most $limit characters."
            val body = JSONObject().put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", message))
            )
            if (server.model.isNotBlank()) body.put("model", server.model)
            return body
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
