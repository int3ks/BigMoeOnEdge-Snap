package com.bigmoe.onedge.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import com.bigmoe.onedge.parser.ArtifactModel
import com.bigmoe.onedge.parser.ArtifactType
import com.bigmoe.onedge.ui.theme.AppTheme
import com.bigmoe.onedge.ui.ContextMenuAt
import com.bigmoe.onedge.ui.contextMenuTrigger
import com.bigmoe.onedge.ui.rememberContextMenuState
import com.bigmoe.onedge.ui.theme.appSurfaceModifier
import com.bigmoe.onedge.data.local.datastore.AppVisualStyle

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatMessageBubble(
    text: String,
    isUser: Boolean,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    reasoning: String? = null,
    isReasoningStreaming: Boolean = false,
    /** How long the reasoning took (known once it ended), shown as "Thought for 18 s". */
    thinkingMs: Long? = null,
    /** While the model is still thinking: when it started, so the header can count up. */
    thinkingStartedAt: Long? = null,
    toolCalls: List<String> = emptyList(),
    artifacts: List<ArtifactModel> = emptyList(),
    onOpenArtifact: (ArtifactModel) -> Unit = {},
    stats: String? = null,
    note: String? = null,
    onOpenCodeArtifact: (language: String, code: String) -> Unit = { _, _ -> },
    nativeUiEnabled: Boolean = false,
    onNativeUiAction: (String) -> Unit = {},
    /** Message menu (⋮ button, right-click): Edit (user messages only). Null hides the entry. */
    onEdit: (() -> Unit)? = null,
    /** Message menu and the Copy button under assistant messages. Copies the complete raw message. */
    onCopy: (() -> Unit)? = null,
    /** Message menu: answer this turn again, without editing it first. Null hides the entry. */
    onRegenerate: (() -> Unit)? = null,
    /** URLs returned by web-search/tool messages for the same user turn. */
    additionalSources: List<String> = emptyList(),
    /**
     * Footer details (full stats line, and in ChatScreen the turn's answer pager and run details) open. Hoisted so
     * the stats chip also opens the [TurnVariantBar] rendered under the bubble; null keeps the state local.
     */
    detailsExpanded: Boolean? = null,
    onToggleDetails: (() -> Unit)? = null
) {
    val menu = rememberContextMenuState()
    var sourcesOpen by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    val sourceTextKey = if (isStreaming) null else text
    val sources = remember(sourceTextKey, additionalSources) {
        val finalText = sourceTextKey
        if (finalText == null) emptyList() else {
            (extractWebSources(finalText) + additionalSources.mapNotNull { url -> normalizeWebUrl(url)?.let { it to sourceLabel(it) } })
                .distinctBy { it.first }
                .take(12)
        }
    }
    val hasMenu = onEdit != null || onCopy != null || onRegenerate != null
    var buttonMenuOpen by remember { mutableStateOf(false) }
    // Compose 1.6 has no right-click menu for selected text on Android and does not expose the selection. So the
    // bubble tracks whether its text was probably selected (a drag, long press or double click inside it while its
    // SelectionContainer has focus; a plain click clears it) and "Copy selection" sends a copy key to the focused
    // container, which copies exactly what Ctrl+C would. The host view is captured here: inside the menu popup
    // LocalView is the popup's own view.
    val hostView = androidx.compose.ui.platform.LocalView.current
    var selectionFocused by remember { mutableStateOf(false) }
    var selectedByGesture by remember { mutableStateOf(false) }
    // Edit / Regenerate / Copy: shown at the pointer on a right-click and under the ⋮ button.
    val menuItems: @Composable androidx.compose.foundation.layout.ColumnScope.(close: () -> Unit) -> Unit = { close ->
        if (onEdit != null) {
            DropdownMenuItem(
                text = { Text("Edit") },
                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                onClick = { close(); onEdit() }
            )
        }
        if (onRegenerate != null) {
            DropdownMenuItem(
                text = { Text("Regenerate") },
                leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                onClick = { close(); onRegenerate() }
            )
        }
        if (onCopy != null) {
            DropdownMenuItem(
                text = { Text("Copy") },
                leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                onClick = { close(); onCopy() }
            )
        }
    }
    val menuButton: @Composable () -> Unit = {
        Box {
            ActionIcon(Icons.Default.MoreVert, "Message menu", MaterialTheme.colorScheme.secondary) { buttonMenuOpen = true }
            DropdownMenu(expanded = buttonMenuOpen, onDismissRequest = { buttonMenuOpen = false }) {
                menuItems { buttonMenuOpen = false }
            }
        }
    }
    // The answer's links (web sources): a small button embedded at the bottom of the answer card.
    val sourcesButton: @Composable () -> Unit = {
        Box {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.size(30.dp).clickable { sourcesOpen = true }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Icon(Icons.Default.Link, contentDescription = "Sources", modifier = Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(sources.size.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            DropdownMenu(expanded = sourcesOpen, onDismissRequest = { sourcesOpen = false }) {
                sources.forEach { (url, label) ->
                    DropdownMenuItem(
                        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { Icon(Icons.Default.OpenInNew, contentDescription = null) },
                        onClick = {
                            sourcesOpen = false
                            if (url.startsWith("https://", true) || url.startsWith("http://", true)) {
                                runCatching { uriHandler.openUri(url) }
                            }
                        }
                    )
                }
            }
        }
    }
    val alignment = if (isUser) Alignment.End else Alignment.Start
    val bubbleShape = if (isUser) {
        RoundedCornerShape(topStart = 20.dp, topEnd = 4.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
    } else {
        RoundedCornerShape(topStart = 4.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
    }
    val bubbleColor = if (isUser) AppTheme.colors.userMessage else AppTheme.colors.aiMessage
    val textColor = if (isUser) AppTheme.colors.onUserMessage else AppTheme.colors.onAiMessage

    Column(
        modifier = modifier
            .fillMaxWidth()
            // LazyColumn items should remain content-measured even if a parent supplies a loose height bound.
            // In particular, never let the live assistant row inherit a viewport-sized minimum height.
            .wrapContentHeight(Alignment.Top)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalAlignment = alignment
    ) {
        if (!isUser && !reasoning.isNullOrBlank()) {
            ThinkingBlock(
                reasoning = reasoning,
                isStreaming = isReasoningStreaming,
                thinkingMs = thinkingMs,
                thinkingStartedAt = thinkingStartedAt,
                modifier = Modifier.padding(bottom = 6.dp)
            )
        }

        if (text.isNotBlank() || isStreaming) {
          Box {
            // Give the assistant bubble a responsive maximum width, but let its measured content
            // choose the actual width. fillMaxWidth() here forced even one-line answers across the
            // entire conversation pane (as visible in the reported screenshot).
            BoxWithConstraints(
                modifier = Modifier.fillMaxWidth(),
                // Align the bubble itself inside the full-width row container.
                contentAlignment = if (isUser) Alignment.TopEnd else Alignment.TopStart
            ) {
              Surface(
                shape = bubbleShape,
                color = if (AppTheme.visualStyle == AppVisualStyle.SOLID) bubbleColor else Color.Transparent,
                modifier = Modifier
                    .then(
                        if (isUser) {
                            Modifier.widthIn(max = 360.dp).wrapContentWidth(Alignment.End).wrapContentHeight(Alignment.Top)
                        } else {
                            Modifier
                                .animateContentSize(animationSpec = tween(durationMillis = 70))
                                .widthIn(max = maxWidth * 0.88f)
                                .wrapContentWidth(Alignment.Start)
                                .wrapContentHeight(Alignment.Top)
                        }
                    )
                    .then(if (AppTheme.visualStyle == AppVisualStyle.SOLID) Modifier else appSurfaceModifier(bubbleShape, bubbleColor, strong = true))
                    // Right-click opens the menu at the pointer; long-press and drag select text (SelectionContainer below),
                    // the ⋮ button under the bubble opens the menu with a finger.
                    .then(if (hasMenu) Modifier.contextMenuTrigger(menu) else Modifier)
              ) {
               // The menu opens where the bubble was right-clicked; this Box shares the bubble's origin.
               Box {
                Column(
                    modifier = Modifier
                        .wrapContentHeight(Alignment.Top)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    val body: @Composable () -> Unit = {
                        MessageBody(
                            text = text,
                            textColor = textColor,
                            isStreaming = isStreaming,
                            onOpenAsArtifact = onOpenCodeArtifact,
                            nativeUiEnabled = nativeUiEnabled,
                            onNativeUiAction = onNativeUiAction
                        )
                    }
                    // Words and passages can be selected and copied once the answer is complete (while it streams,
                    // every new token would recompose the text and drop the selection).
                    if (isStreaming) body() else androidx.compose.foundation.text.selection.SelectionContainer(
                        Modifier
                            .onFocusChanged { f ->
                                selectionFocused = f.hasFocus
                                if (!f.hasFocus) selectedByGesture = false
                            }
                            .pointerInput(Unit) { trackSelectionGestures { selectedByGesture = it } }
                    ) { body() }
                    if (!isUser && sources.isNotEmpty() && !isStreaming) {
                        Spacer(modifier = Modifier.height(8.dp))
                        sourcesButton()
                    }
                    // No separate block cursor: it appeared on its own line beneath short streamed replies.
                    // Live text updates already indicate progress without adding a stray rectangle.
                }
                ContextMenuAt(menu) {
                    if (selectionFocused && selectedByGesture && !isStreaming) {
                        DropdownMenuItem(
                            text = { Text(com.bigmoe.onedge.core.t("Copy selection")) },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                            onClick = {
                                menu.close()
                                for (action in intArrayOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                                    hostView.dispatchKeyEvent(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_COPY))
                                }
                            }
                        )
                    }
                    menuItems { menu.close() }
                }
               }
              }
            }
          }
        }

        if (isUser && hasMenu && text.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            menuButton()
        }

        toolCalls.forEach { label ->
            Spacer(modifier = Modifier.height(4.dp))
            InfoChip(icon = Icons.Default.Language, label = label, onClick = null)
        }
        artifacts.forEach { artifact ->
            Spacer(modifier = Modifier.height(4.dp))
            InfoChip(
                icon = Icons.Default.Visibility,
                label = if (artifact.type == ArtifactType.CODE) "Open: ${artifact.title}" else "Preview: ${artifact.title}",
                onClick = { onOpenArtifact(artifact) }
            )
        }

        if (!note.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        val canSpeak = !isUser && !isStreaming && text.isNotBlank()
        if (!isUser && (stats != null || canSpeak || (hasMenu && !isStreaming))) {
            Spacer(modifier = Modifier.height(4.dp))
            var localExpanded by remember { mutableStateOf(false) }
            val statsExpanded = detailsExpanded ?: localExpanded
            val toggle: () -> Unit = onToggleDetails ?: { localExpanded = !localExpanded }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (onCopy != null && !isStreaming) {
                    ActionIcon(Icons.Default.ContentCopy, "Copy message", MaterialTheme.colorScheme.secondary, onCopy)
                }
                if (canSpeak) ReadAloudChip(text)
                if (hasMenu && !isStreaming) menuButton()
                if (stats != null && !statsExpanded) {
                    StatsChip(stats, expanded = false, onToggle = toggle, modifier = Modifier.weight(1f, fill = false))
                }
            }
            if (stats != null && statsExpanded) {
                Spacer(modifier = Modifier.height(4.dp))
                StatsChip(stats, expanded = true, onToggle = toggle)
            }
        }
    }
}

/** Extract explicit markdown destinations and plain HTTP(S) URLs from a message/tool result. */
internal fun extractWebSources(text: String): List<Pair<String, String>> {
    val found = LinkedHashMap<String, String>()
    val markdown = Regex("""\[(.+?)\]\((https?://[^)\s]+)\)""", RegexOption.IGNORE_CASE)
    markdown.findAll(text).forEach { match ->
        val url = normalizeWebUrl(match.groupValues[2]) ?: return@forEach
        found.putIfAbsent(url, match.groupValues[1].trim().ifBlank { sourceLabel(url) })
    }
    val bare = Regex("""(?i)https?://[^\s<>()]+""")
    bare.findAll(text).forEach { match ->
        val url = normalizeWebUrl(match.value) ?: return@forEach
        found.putIfAbsent(url, sourceLabel(url))
    }
    return found.map { it.key to it.value }.toList()
}

private fun normalizeWebUrl(raw: String): String? {
    val clean = raw.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
    if (!(clean.startsWith("https://", true) || clean.startsWith("http://", true))) return null
    val parsed = runCatching { java.net.URI(clean) }.getOrNull() ?: return null
    if (parsed.host.isNullOrBlank() || !parsed.scheme.equals("https", true) && !parsed.scheme.equals("http", true)) return null
    return clean
}

private fun sourceLabel(url: String): String = runCatching {
    java.net.URI(url).host?.removePrefix("www.") ?: url
}.getOrDefault(url).take(90)

/** A tool result fed back to the model. Collapsed to a few lines by default. */
@Composable
fun ToolResultCard(body: String, modifier: Modifier = Modifier, toolMs: Long? = null) {
    var expanded by remember { mutableStateOf(false) }
    val title = remember(body) { toolResultTitle(body) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.Start
    ) {
        val toolShape = RoundedCornerShape(14.dp)
        val toolStyled = AppTheme.visualStyle != AppVisualStyle.SOLID
        Surface(
            shape = toolShape,
            color = if (toolStyled) Color.Transparent else MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .widthIn(max = 320.dp)
                .then(if (toolStyled) appSurfaceModifier(toolShape, MaterialTheme.colorScheme.surface) else Modifier)
        ) {
            Column(
                modifier = Modifier
                    .animateContentSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Build,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (toolMs != null && toolMs > 0L) "$title · ${formatDuration(toolMs)}" else title,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    // The whole result (e.g. a Termux error) to pass on, without screenshots.
                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Copy",
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(16.dp).clickable {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(body))
                        }
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                if (expanded) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            text = body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                } else {
                    LinkedInlineText(
                        text = body,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** Card title from a stored result ("[run_shell]\nexit code: 0 ..."): "Termux · exit 0 ✓", "Result: read_file". */
internal fun toolResultTitle(body: String): String {
    val name = toolResultName(body) ?: return com.bigmoe.onedge.core.t("Tool result")
    toolOutcome(body)?.let { return "Termux · $it" }
    return com.bigmoe.onedge.core.t("Result: {0}", name)
}

private fun toolResultName(body: String): String? =
    Regex("^\\[([A-Za-z0-9_.-]+)\\]").find(body.trimStart())?.groupValues?.get(1)

/** How a Termux command ended ("exit 0 ✓", "cancelled"); null for other tools. */
internal fun toolOutcome(body: String): String? {
    if (toolResultName(body) != "run_shell") return null
    val code = Regex("(?m)^exit code: (-?\\d+)").find(body)?.groupValues?.get(1)
    return when {
        body.contains("Cancelled by the user") -> com.bigmoe.onedge.core.t("cancelled")
        body.contains("No result after") -> com.bigmoe.onedge.core.t("stopped (time limit)")
        code == "0" -> "exit 0 ✓"
        code != null -> "exit $code ✗"
        else -> com.bigmoe.onedge.core.t("error")
    }
}

@Composable
private fun InfoChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: (() -> Unit)?
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .then(appSurfaceModifier(RoundedCornerShape(12.dp), MaterialTheme.colorScheme.surface))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 260.dp)
        )
    }
}

/** Collapsible "Thinking" block for the model's reasoning span. Folded while streaming too: only the moving dots and
 * a changing word show; a tap unfolds the time and the reasoning text. */
@Composable
private fun ThinkingBlock(
    reasoning: String,
    isStreaming: Boolean,
    thinkingMs: Long? = null,
    thinkingStartedAt: Long? = null,
    modifier: Modifier = Modifier
) {
    val liveElapsed = if (isStreaming) rememberElapsedSince(thinkingStartedAt) else null
    var isExpanded by remember(isStreaming) { mutableStateOf(false) }
    val thinkingWord = if (isStreaming) rememberStatusWord(StatusWords.THINKING) else ""

    val thinkShape = RoundedCornerShape(14.dp)
    val thinkStyled = AppTheme.visualStyle != AppVisualStyle.SOLID
    Surface(
        shape = thinkShape,
        color = if (thinkStyled) Color.Transparent else MaterialTheme.colorScheme.surface,
        modifier = modifier.widthIn(max = 320.dp)
            .then(if (thinkStyled) appSurfaceModifier(thinkShape, MaterialTheme.colorScheme.surface) else Modifier)
    ) {
        Column(
            modifier = Modifier
                .clickable { isExpanded = !isExpanded }
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isStreaming) WorkingDots()
                else Icon(
                    imageVector = Icons.Default.Lightbulb,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = when {
                        isStreaming && isExpanded && liveElapsed != null -> "$thinkingWord ${formatDuration(liveElapsed)}"
                        isStreaming -> thinkingWord
                        thinkingMs != null && thinkingMs > 0L -> com.bigmoe.onedge.core.t("Thought for {0}", formatDuration(thinkingMs))
                        else -> com.bigmoe.onedge.core.t("Thinking")
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (isExpanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(16.dp)
                )
            }
            // Animate only the explicit expand/collapse interaction. Once visible, incoming reasoning text
            // is measured naturally instead of re-animating the panel's height for every streamed token.
            AnimatedVisibility(
                visible = isExpanded,
                enter = expandVertically(animationSpec = tween(durationMillis = 150)) +
                    fadeIn(animationSpec = tween(durationMillis = 100)),
                exit = shrinkVertically(animationSpec = tween(durationMillis = 120)) +
                    fadeOut(animationSpec = tween(durationMillis = 80))
            ) {
                Column {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = reasoning,
                        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** Reads the answer aloud with the device's offline voice (speech/SpeechOutput.kt); tapped again it stops. */
@Composable
private fun ReadAloudChip(text: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val key = remember(text) { text.hashCode().toString() }
    val speakingKey by com.bigmoe.onedge.speech.SpeechOutput.speakingKey.collectAsState()
    val speaking = speakingKey == key
    var issue by remember { mutableStateOf<com.bigmoe.onedge.speech.SpeechIssue?>(null) }
    issue?.let { com.bigmoe.onedge.speech.SpeechIssueDialog(it, onDismiss = { issue = null }) }
    ActionIcon(
        imageVector = if (speaking) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
        description = if (speaking) "Stop reading" else "Read aloud",
        tint = if (speaking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
        onClick = { com.bigmoe.onedge.speech.SpeechOutput.toggle(context, key, text) { issue = it } }
    )
}

/**
 * Watches primary-button / touch gestures without consuming them and reports whether the last one probably left a
 * text selection: a drag, a long press or a double click selects; a plain click or tap clears the selection.
 * Right-clicks are ignored (the bubble's menu takes them).
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.trackSelectionGestures(onResult: (Boolean) -> Unit) {
    var lastUp = 0L
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            if (e.type != androidx.compose.ui.input.pointer.PointerEventType.Press) continue
            if (e.buttons.isSecondaryPressed) continue
            val down = e.changes.firstOrNull() ?: continue
            val t0 = down.uptimeMillis
            var moved = false
            var upTime = t0
            while (true) {
                val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                if (!c.pressed) { upTime = c.uptimeMillis; break }
            }
            val held = upTime - t0 >= viewConfiguration.longPressTimeoutMillis
            val doubleClick = t0 - lastUp < viewConfiguration.doubleTapTimeoutMillis
            lastUp = upTime
            onResult(moved || held || doubleClick)
        }
    }
}

/** Small icon-only button under an answer (copy, read aloud): saves the width the labels took on a phone. */
@Composable
private fun ActionIcon(
    imageVector: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .then(appSurfaceModifier(RoundedCornerShape(10.dp), MaterialTheme.colorScheme.surface))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Icon(imageVector = imageVector, contentDescription = description, tint = tint, modifier = Modifier.size(14.dp))
    }
}

/** The run statistics: one ellipsized line when collapsed, the full text when expanded; a tap toggles. */
@Composable
private fun StatsChip(stats: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .then(appSurfaceModifier(RoundedCornerShape(10.dp), MaterialTheme.colorScheme.surface))
            .clickable(onClick = onToggle)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Speed,
            contentDescription = "Inference speed",
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(12.dp)
        )
        Text(
            text = stats,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary,
            maxLines = if (expanded) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}
