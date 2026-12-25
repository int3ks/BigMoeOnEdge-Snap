package com.bigmoe.onedge.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.data.local.entity.MessageRole

/** Long texts are cut into several rows: one huge text can be too tall for a single layout. */
internal fun plainBlocks(text: String, max: Int = 4000): List<String> = text.chunked(max)

/**
 * A chat without anything that reads or lays out its content: no Markdown, tables, cards, work blocks or list keys.
 * For a chat that closed the app in the normal view (ChatCrashGuard).
 */
@Composable
internal fun PlainChatView(messages: List<ChatMessageUiModel>, liveText: String?) {
    val rows = messages.flatMap { m ->
        val who = when (m.role) {
            MessageRole.USER -> t("You")
            MessageRole.ASSISTANT -> t("Model")
            MessageRole.TOOL -> t("Tool result")
            else -> t("Note")
        }
        val body = listOfNotNull(m.text.takeIf { it.isNotBlank() }, m.toolCalls.joinToString("\n").takeIf { it.isNotBlank() })
            .joinToString("\n").ifBlank { "…" }
        plainBlocks(body).mapIndexed { i, part -> (if (i == 0) who else null) to part }
    } + listOfNotNull(liveText?.let { t("Model") to it.takeLast(4000).ifBlank { "…" } })
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (rows.size - 1).coerceAtLeast(0))
    LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
        items(rows.size) { i ->
            val (who, part) = rows[i]
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                if (who != null) Text(who, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                SelectionContainer { Text(part, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}
