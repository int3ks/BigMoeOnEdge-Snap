package com.bigmoe.onedge.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.core.GenerationPhase
import com.bigmoe.onedge.core.t
import kotlinx.coroutines.delay
import com.bigmoe.onedge.data.local.entity.MessageRole
import com.bigmoe.onedge.ui.common.Tip

/** One step of a turn's work, as the work block lists it. */
internal sealed interface WorkStep {
    /** The model's reasoning before a tool call or before the answer. */
    data class Thought(val text: String, val ms: Long?) : WorkStep

    /** A tool call ([label]: the tool's describe() text) and its result message once it came back. */
    data class Call(val label: String, val result: ChatMessageUiModel?) : WorkStep
}

/**
 * The steps of a run of agent actions ([actions]: tool-call rounds and their results) plus the reasoning of the
 * answer that follows them ([tail]). Each result is paired with the oldest call still waiting for one.
 */
internal fun workSteps(carrier: ChatMessageUiModel?, actions: List<ChatMessageUiModel>, tail: ChatMessageUiModel?): List<WorkStep> {
    val out = ArrayList<WorkStep>()
    val waiting = ArrayDeque<Int>()
    // The carrier's reasoning is in the block above its text; only its calls belong here.
    carrier?.toolCalls?.forEach { label -> waiting.addLast(out.size); out.add(WorkStep.Call(label, null)) }
    for (m in actions + listOfNotNull(tail)) {
        when (m.role) {
            MessageRole.ASSISTANT -> {
                val reasoning = m.reasoning
                if (!reasoning.isNullOrBlank()) out.add(WorkStep.Thought(reasoning, m.thinkingMs))
                // The answer's own calls stay chips under the answer.
                if (m !== tail) m.toolCalls.forEach { label -> waiting.addLast(out.size); out.add(WorkStep.Call(label, null)) }
            }
            MessageRole.TOOL -> {
                val i = waiting.removeFirstOrNull()
                val call = i?.let { out[it] as? WorkStep.Call }
                if (i != null && call != null) out[i] = call.copy(result = m)
                else out.add(WorkStep.Call(toolLabelOf(m.text), m))
            }
            else -> Unit
        }
    }
    return out
}

/** "Termux, web_search (3 steps) · Thought for 12 s"; empty when there is nothing to sum up. */
internal fun workSummary(steps: List<WorkStep>): String {
    val thoughtMs = steps.sumOf { (it as? WorkStep.Thought)?.ms ?: 0L }
    val calls = steps.filterIsInstance<WorkStep.Call>()
    val parts = ArrayList<String>()
    if (calls.isNotEmpty()) {
        val tools = calls.map { toolShortName(it) }.distinct()
        val names = tools.take(3).joinToString(", ") + if (tools.size > 3) ", …" else ""
        parts.add(if (calls.size == 1) names else "$names (" + t("{0} steps", calls.size) + ")")
    }
    if (thoughtMs > 0L) parts.add(t("Thought for {0}", formatDuration(thoughtMs)))
    else if (steps.any { it is WorkStep.Thought }) parts.add(t("Thought"))
    return parts.joinToString(" · ")
}

/** A result without its call (older chats): "Termux" or the tool's name; the outcome follows as the suffix. */
private fun toolLabelOf(body: String): String {
    val name = Regex("^\\[([A-Za-z0-9_.-]+)\\]").find(body.trimStart())?.groupValues?.get(1)
    return when (name) {
        null -> t("Tool result")
        "run_shell" -> "Termux"
        else -> name
    }
}

/** "Termux" for run_shell, else the tool's name from the result, else the label up to its colon. */
private fun toolShortName(call: WorkStep.Call): String {
    val name = call.result?.text?.let { Regex("^\\[([A-Za-z0-9_.-]+)\\]").find(it.trimStart())?.groupValues?.get(1) }
    return when {
        name == "run_shell" -> "Termux"
        name != null -> name
        else -> call.label.substringBefore(':').trim().take(24).ifBlank { t("Tool") }
    }
}

/** What the turn is doing right now; the work block of a finished turn gets none. */
internal class LiveWork(
    /** The live status line: null = reading the prompt, [StatusWords.READING_RESULT] = reading a tool result. */
    val status: String?,
    /** Reasoning of the round that is streaming now (not saved yet). */
    val reasoning: String,
    /** The answer text has begun: the work is over, the header stops moving. */
    val answering: Boolean,
    val timing: LiveTiming,
    /** Speed and tokens, or a running tool's time: shown only when the block is open. */
    val telemetry: String?,
    /** An approval or a question waits for the user: the header shows that line as it is. */
    val waitingForUser: Boolean = false
)

/**
 * A turn's work in one foldable block, as Claude shows it: folded, a single line (one moving cue while the model
 * works, a summary afterwards). Opened, one line per step (thought, tool call); a step opens on its own to show the
 * reasoning or the tool's result. Folding the block hides everything again.
 */
@Composable
internal fun TurnWorkBlock(
    steps: List<WorkStep>,
    live: LiveWork?,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val working = live != null && !live.answering
    val liveThought = live?.reasoning?.takeIf { it.isNotBlank() }
    val header = if (live != null && working) {
        liveHeaderText(live)
    } else {
        val all = if (liveThought != null) steps + WorkStep.Thought(liveThought, live?.timing?.thinkingMs) else steps
        workSummary(all).ifBlank { t("Thinking") }
    }
    val secondary = MaterialTheme.colorScheme.secondary
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
        Row(
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onToggle).padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (working) WorkingDots()
            else Icon(Icons.Default.Lightbulb, contentDescription = null, tint = secondary, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = header,
                style = MaterialTheme.typography.labelMedium,
                color = secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(4.dp))
            Tip(if (expanded) "Hide the steps" else "Show the steps") {
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null, tint = secondary, modifier = Modifier.size(16.dp)
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(150)) + fadeIn(tween(100)),
            exit = shrinkVertically(tween(120)) + fadeOut(tween(80))
        ) {
            val line = secondary.copy(alpha = 0.3f)
            Column(
                modifier = Modifier
                    .padding(start = 11.dp, top = 2.dp, bottom = 4.dp)
                    .drawBehind { drawLine(line, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 2.dp.toPx()) }
                    .padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                steps.forEach { step ->
                    when (step) {
                        is WorkStep.Thought -> ThoughtStep(step.text, step.ms, streaming = false)
                        is WorkStep.Call -> CallStep(step.label, step.result, running = live != null && working && step.result == null)
                    }
                }
                if (live != null && liveThought != null) ThoughtStep(liveThought, live.timing.thinkingMs, streaming = working && live.status == null)
                if (live != null) {
                    LiveStatusLine(live.timing.copy(decodeTokensPerSecond = 0.0))
                    live.telemetry?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/**
 * The header while the turn works: a word that fits what happens (changing every few seconds) and a number —
 * seconds while the prompt or a tool result is read or a tool runs, tokens per second once it decodes.
 * "Reading the chat… · 12 s", "Pondering… · 9.8 t/s", "Researching… · 4 s · Searching the web for "x"".
 */
@Composable
private fun liveHeaderText(live: LiveWork): String {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(500)
        }
    }
    val timing = live.timing
    val clock = headerClock(if (timing.phaseStartedAt > 0L) maxOf(0L, now - timing.phaseStartedAt) else 0L)
    val tps = timing.decodeTokensPerSecond.takeIf { it > 0.0 }?.let { String.format(java.util.Locale.US, "%.1f t/s", it) }
    val status = live.status
    return when {
        live.waitingForUser && status != null -> status
        timing.phase == GenerationPhase.TOOL -> {
            val web = timing.toolNames.isNotEmpty() && timing.toolNames.all { it in StatusWords.WEB_TOOLS }
            val word = rememberStatusWord(if (web) StatusWords.WEB else StatusWords.TOOL)
            listOfNotNull(word, clock, status?.trimEnd('…')?.takeIf { it.isNotBlank() }).joinToString(" · ")
        }
        status == StatusWords.READING_RESULT -> rememberStatusWord(StatusWords.RESULT) + " · " + clock
        status == null && timing.phase == GenerationPhase.THINKING -> rememberStatusWord(StatusWords.THINKING) + " · " + (tps ?: clock)
        status == null && live.reasoning.isNotBlank() -> rememberStatusWord(StatusWords.THINKING) + " · " + (tps ?: clock)
        status == null -> rememberStatusWord(StatusWords.READING) + " · " + clock
        // Writing a tool call: it decodes. Compacting, waking a server …: the line says it, plus the time.
        timing.phase == GenerationPhase.ANSWERING && tps != null -> "$status · $tps"
        status?.contains(Regex("\\d+ s$")) == true -> status
        else -> "$status · $clock"
    }
}

/** Whole seconds below a minute ("12 s"), then "1m 05s". */
private fun headerClock(ms: Long): String = if (ms < 60_000L) "${ms / 1000} s" else formatDuration(ms)

@Composable
private fun ThoughtStep(text: String, ms: Long?, streaming: Boolean) {
    var open by remember { mutableStateOf(false) }
    StepHeader(
        icon = Icons.Default.Lightbulb,
        label = when {
            streaming -> t("Thinking…")
            ms != null && ms > 0L -> t("Thought for {0}", formatDuration(ms))
            else -> t("Thought")
        },
        expandable = true, open = open, onToggle = { open = !open }
    )
    if (open) {
        SelectionContainer {
            Text(
                text = text.trim(),
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, bottom = 4.dp)
            )
        }
    }
}

@Composable
private fun CallStep(label: String, result: ChatMessageUiModel?, running: Boolean) {
    var open by remember { mutableStateOf(false) }
    val suffix = result?.let { r ->
        listOfNotNull(toolOutcome(r.text), r.toolMs?.takeIf { it > 0L }?.let { formatDuration(it) }).joinToString(" · ")
    }.orEmpty()
    StepHeader(
        icon = Icons.Default.Build,
        label = when {
            suffix.isNotEmpty() -> "$label · $suffix"
            running -> "$label…"
            else -> label
        },
        expandable = result != null, open = open, onToggle = { open = !open }
    )
    if (open && result != null) {
        val clipboard = LocalClipboardManager.current
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 2.dp, bottom = 4.dp)
        ) {
            Column(Modifier.padding(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    Tip("Copy the whole result") {
                        Icon(
                            Icons.Default.ContentCopy, contentDescription = null, tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp).clickable { clipboard.setText(AnnotatedString(result.text)) }
                        )
                    }
                }
                SelectionContainer {
                    Text(
                        text = result.text.trimEnd(),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StepHeader(icon: ImageVector, label: String, expandable: Boolean, open: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (expandable) Modifier.clickable(onClick = onToggle) else Modifier)
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (open) 3 else 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (expandable) {
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(14.dp)
            )
        }
    }
}
