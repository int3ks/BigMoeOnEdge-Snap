package com.bigmoe.onedge.ui.chat

import com.bigmoe.onedge.data.local.entity.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

/** The chat list is keyed; a key twice ends the app, and the chat then closes it each time it is opened. */
class ChatListKeysTest {
    private fun message(id: String, role: MessageRole, text: String = "", reasoning: String? = null, calls: List<String> = emptyList()) =
        ChatMessageUiModel(
            id = id, role = role, text = text, reasoning = reasoning, toolCalls = calls, artifacts = emptyList(), timestamp = 0L,
            tokensPerSecond = null, prefillMs = null, generatedTokens = null, cacheHitPct = null, generationElapsedMs = null,
            contextUsed = null, contextTotal = null, note = null
        )

    private val kinds = listOf<(String) -> ChatMessageUiModel>(
        { message(it, MessageRole.USER, "question") },
        { message(it, MessageRole.TOOL, "[web_search] result") },
        { message(it, MessageRole.ASSISTANT, "answer") },
        { message(it, MessageRole.ASSISTANT, "answer", "thinking") },
        { message(it, MessageRole.ASSISTANT, "text", null, listOf("call")) },
        { message(it, MessageRole.ASSISTANT, "text", "thinking", listOf("call")) },
        { message(it, MessageRole.ASSISTANT, "", null, listOf("call")) },
        { message(it, MessageRole.ASSISTANT, "", "thinking", listOf("call")) },
        { message(it, MessageRole.ASSISTANT, "", "thinking") }
    )

    private fun check(list: List<ChatMessageUiModel>) {
        val keys = groupActions(list).map { it.key }
        assertEquals("keys of $list", keys.distinct(), keys)
    }

    @Test
    fun anAnswerThatThinksWritesAndCallsAToolIsListedOnce() {
        check(listOf(kinds[0]("u"), kinds[5]("a")))
        check(listOf(kinds[0]("u"), kinds[5]("a"), kinds[1]("r"), kinds[3]("b")))
    }

    @Test
    fun noOrderOfMessagesGivesAKeyTwice() {
        fun extend(list: List<ChatMessageUiModel>) {
            check(list)
            if (list.size < 4) kinds.forEach { extend(list + it("m${list.size}")) }
        }
        extend(emptyList())
    }

    @Test
    fun plainViewCutsHugeTexts() {
        assertEquals(listOf(4000, 4000, 1), plainBlocks("x".repeat(8001)).map { it.length })
    }
}
