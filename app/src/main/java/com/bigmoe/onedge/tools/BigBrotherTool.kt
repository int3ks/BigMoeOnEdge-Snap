package com.bigmoe.onedge.tools

import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.core.t
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

const val BIG_BROTHER_TOOL_NAME = "ask_big_brother"

/**
 * When the model is to ask (Settings → Web search → When to ask). The rules name occasions: a small model does not
 * notice that a question is too hard for it, and would always follow "do not call a tool when you can answer directly".
 */
enum class BigBrotherWhen(internal val rule: String) {
    ON_REQUEST("Only when the user tells you to ask it (\"big brother\", \"großer Bruder\")."),
    HARD("Call it BEFORE you answer, even if you think you know, for: exact facts (people, dates, places, works, technical data), " +
        "maths or logic with several steps, medicine, law, engineering, and when the user doubts your answer or tells you to ask. $NOT_FOR"),
    KNOWLEDGE("Call it BEFORE you answer every question about facts, knowledge, maths, logic or code, even if you think you know; " +
        "when in doubt, ask. $NOT_FOR")
}

private const val NOT_FOR = "Not for small talk, creative writing, opinions, translating or rewording, nor for news, weather or prices."

/**
 * ask_big_brother: the loaded model asks a larger one behind an OpenAI-compatible API (Settings → Web search → Big
 * brother). Those servers have a list of their own (AppContainer.bigBrotherStore); the server models of the Models page
 * are not used, so nobody's PC is asked, let alone woken, unless it was entered there on purpose.
 *
 * The local model decides when to ask and what the other one needs to know; nothing of the chat is added by the app.
 * It writes and reads slowly, so both directions are short: one sentence there ([MAX_QUESTION_CHARS], enforced while it
 * is written, see ToolGrammar) and an answer of a few words to a short paragraph back ([maxAnswerChars], cut if longer).
 * Several servers can be chosen: they are asked in that order until one answers, so a used-up free limit moves on to the
 * next. One that reported its limit or did not answer is tried last for a while ([pausedUntil]).
 * AgentController asks the user first (like for the web) and syncs [serverIds], [answeringPath],
 * [maxAnswerChars] and [whenToAsk].
 */
class BigBrotherTool(private val serverOf: (String) -> RemoteServer?) : Tool {

    /** Ids of the chosen servers, in the order they are asked. */
    @Volatile var serverIds: List<String> = emptyList()
    /** Path of the loaded model: only a model on this device gets help, a server model is a big one itself. */
    @Volatile var answeringPath: String? = null
    /** Length asked of the larger model (Settings → Web search → Answer length). */
    @Volatile var maxAnswerChars: Int = DEFAULT_ANSWER_CHARS

    /** When the model is told to ask; part of the system prompt. */
    @Volatile var whenToAsk: BigBrotherWhen = BigBrotherWhen.HARD

    /** Until when a server goes last. The whole entry is the key: after an edit (new API key, ...) it starts afresh. */
    private val pausedUntil = ConcurrentHashMap<RemoteServer, Long>()

    /** The chosen servers that still exist, in their order; empty = nobody to ask, or a server model is answering. */
    fun servers(): List<RemoteServer> =
        if (RemoteServer.isRemotePath(answeringPath)) emptyList() else serverIds.distinct().mapNotNull(serverOf)

    /** [servers] with the paused ones at the end: still tried, in case nobody else answers. */
    internal fun askOrder(now: Long = System.currentTimeMillis()): List<RemoteServer> =
        servers().partition { (pausedUntil[it] ?: 0L) <= now }.let { (ready, paused) -> ready + paused }

    override val name = BIG_BROTHER_TOOL_NAME
    override val category = ToolCategory.WEB
    override val parallelSafe = true
    override val description: String
        get() = "Ask a much larger AI model (cannot see this chat, no web access, knows no recent events). ${whenToAsk.rule}"
    override val parametersSchema = toolSchema(
        listOf(
            Triple("question", "string", "ONE short sentence with every fact needed to answer it")
        ),
        listOf("question")
    )

    override fun describe(arguments: JSONObject) =
        t("Asking {0}: {1}", askOrder().firstOrNull()?.name ?: t("Big brother"), arguments.optString("question").trim().take(60))

    /** Every server may use its whole time; the client itself gives up earlier. */
    override fun timeoutMs(arguments: JSONObject): Long = servers().size.coerceAtLeast(1) * (BigBrotherClient.MAX_MS + 5_000)

    override suspend fun execute(arguments: JSONObject): String = execute(arguments, ToolContext.NONE)

    override suspend fun execute(arguments: JSONObject, ctx: ToolContext): String {
        val message = messageOf(arguments)
        if (message.isEmpty()) throw ToolInputException("\"question\" is empty")
        val order = askOrder()
        if (order.isEmpty()) throw ToolInputException("no larger model is set up; answer from your own knowledge")
        val failures = ArrayList<String>()
        order.forEachIndexed { i, server ->
            try {
                val answer = BigBrotherClient.ask(server, message, maxAnswerChars) { ctx.onProgress((failures + it).joinToString("\n")) }
                pausedUntil.remove(server)
                return "Larger model (${server.name}): $answer\nNow answer the user briefly from this."
            } catch (e: ServerFailure) {
                if (e.pauseMs > 0) pausedUntil[server] = System.currentTimeMillis() + e.pauseMs
                failures.add("${server.name}: ${e.message}")
                order.getOrNull(i + 1)?.let { ctx.onProgress(failures.joinToString("\n")) }
            }
        }
        throw ToolInputException("no larger model answered (${failures.joinToString("; ")}). $ANSWER_YOURSELF")
    }

    companion object {
        const val DEFAULT_ANSWER_CHARS = 250
        /** One sentence; the tool-call grammar does not let the model write more. */
        const val MAX_QUESTION_CHARS = 240
        private const val ANSWER_YOURSELF = "Tell the user this reason in one short sentence, then answer from your own knowledge."

        /** Exactly what is sent for a call besides the fixed instructions; the permission question shows it, too. */
        fun messageOf(arguments: JSONObject): String = arguments.optString("question").trim()
    }
}
