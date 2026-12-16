package com.bigmoe.onedge.ui.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.attachments.PendingAttachment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.bigmoe.onedge.data.local.entity.AttachmentKind
import com.bigmoe.onedge.ui.theme.AppTheme
import com.bigmoe.onedge.ui.theme.appSurfaceModifier
import com.bigmoe.onedge.data.local.datastore.AppVisualStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatInputBar(
    textValue: String,
    onTextChanged: (String) -> Unit,
    onSendClicked: () -> Unit,
    onStopClicked: () -> Unit,
    isGenerating: Boolean,
    isWebSearchEnabled: Boolean,
    onToggleWebSearch: () -> Unit,
    isThinkingEnabled: Boolean,
    thinkingSwitchable: Boolean,
    onToggleThinking: () -> Unit,
    effortLevels: List<String> = emptyList(),
    effort: String = "",
    chatPreset: String = "",
    onSetThinkingLevel: (String?) -> Unit = {},
    onSetChatPreset: (String) -> Unit = {},
    visionActive: Boolean,
    pendingAttachments: List<PendingAttachment>,
    pendingLinks: List<String> = emptyList(),
    onRemoveLink: (String) -> Unit = {},
    onAddAttachment: (android.net.Uri, AttachmentKind) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    toolsFilesEnabled: Boolean,
    toolsCodeEnabled: Boolean,
    toolsUtilitiesEnabled: Boolean,
    toolsTermuxEnabled: Boolean = false,
    toolsHelpEnabled: Boolean = false,
    toolsWikiEnabled: Boolean = false,
    toolsAskUserEnabled: Boolean = false,
    onToggleToolFiles: () -> Unit,
    onToggleToolCode: () -> Unit,
    onToggleToolUtilities: () -> Unit,
    onToggleToolTermux: () -> Unit = {},
    onToggleToolHelp: () -> Unit = {},
    onToggleToolWiki: () -> Unit = {},
    onToggleToolAskUser: () -> Unit = {},
    toolsExternalEnabled: Boolean = false,
    onToggleToolExternal: () -> Unit = {},
    nativeUiEnabled: Boolean = false,
    onToggleNativeUi: () -> Unit = {},
    chooseFromOptions: Boolean = false,
    choiceOptions: String = "",
    onToggleChooseFromOptions: () -> Unit = {},
    onChoiceOptionsChanged: (String) -> Unit = {},
    systemPrompts: List<com.bigmoe.onedge.data.local.datastore.SystemPromptProfile> = emptyList(),
    activeSystemPromptId: String = "",
    onSelectSystemPrompt: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var attachMenu by remember { mutableStateOf(false) }
    var promptMenu by remember { mutableStateOf(false) }
    var thinkMenu by remember { mutableStateOf(false) }
    var toolsMenu by remember { mutableStateOf(false) }

    val context = androidx.compose.ui.platform.LocalContext.current
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { onAddAttachment(it, AttachmentKind.FILE) }
    }
    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris -> uris.forEach { onAddAttachment(it, AttachmentKind.IMAGE) } }
    val imageFallback = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris -> uris.forEach { onAddAttachment(it, AttachmentKind.IMAGE) } }
    val videoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris -> uris.forEach { onAddAttachment(it, AttachmentKind.VIDEO) } }
    val videoFallback = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris -> uris.forEach { onAddAttachment(it, AttachmentKind.VIDEO) } }

    // Offline dictation into the message box (speech/Dictation.kt); the mic sits next to the send button.
    val dictation = remember { com.bigmoe.onedge.speech.Dictation(context.applicationContext) }
    DisposableEffect(dictation) { onDispose { dictation.release() } }
    val latestText by rememberUpdatedState(textValue)
    val latestOnText by rememberUpdatedState(onTextChanged)
    val toggleDictation = { dictation.toggle({ latestText }, { latestOnText(it) }) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) dictation.issue = com.bigmoe.onedge.speech.SpeechIssue.MicrophoneDenied
        if (granted) toggleDictation()
    }
    // A new answer starts (send, regenerate, queued message): stop dictating and stop reading the previous one aloud.
    LaunchedEffect(isGenerating) {
        if (isGenerating) {
            dictation.cancel()
            com.bigmoe.onedge.speech.SpeechOutput.stop()
        }
    }
    // Sending folds the on-screen keyboard away so more of the answer is visible. Focus stays in the input:
    // a tap on it brings the keyboard back, and a hardware keyboard keeps typing without a tap.
    val keyboard = LocalSoftwareKeyboardController.current
    val send = {
        dictation.cancel()
        keyboard?.hide()
        onSendClicked()
    }
    dictation.issue?.let { issue ->
        com.bigmoe.onedge.speech.SpeechIssueDialog(issue, onDismiss = { dictation.issue = null })
    }

    val inputShape = RoundedCornerShape(24.dp)
    val styledSurface = AppTheme.visualStyle != AppVisualStyle.SOLID
    Surface(
        modifier = modifier.fillMaxWidth().then(if (styledSurface) appSurfaceModifier(inputShape) else Modifier),
        shape = inputShape,
        color = if (styledSurface) Color.Transparent else MaterialTheme.colorScheme.surface,
        border = if (styledSurface) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = if (styledSurface) 0.dp else 2.dp
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp, max = 140.dp)
                    .padding(top = 4.dp)
            ) {
                if (textValue.isEmpty()) {
                    Text(
                        text = systemPrompts.firstOrNull { it.id == activeSystemPromptId }?.name?.trim()?.takeIf { it.isNotEmpty() }
                            ?: "Ask anything",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)
                    )
                }
                // Selection is kept here (the caller only stores the text), so the mouse menu can cut/copy/paste it.
                var fieldValue by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(textValue, androidx.compose.ui.text.TextRange(textValue.length))) }
                val shown = if (fieldValue.text == textValue) fieldValue
                else fieldValue.copy(text = textValue, selection = androidx.compose.ui.text.TextRange(textValue.length), composition = null)
                val change: (androidx.compose.ui.text.input.TextFieldValue) -> Unit = { v ->
                    fieldValue = v
                    if (v.text != textValue) onTextChanged(v.text)
                }
                com.bigmoe.onedge.ui.TextFieldWithMouseMenu(shown, change, Modifier.fillMaxWidth()) { menuModifier ->
                    BasicTextField(
                        value = shown,
                        onValueChange = change,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        modifier = menuModifier.fillMaxWidth().onPreviewKeyEvent { e ->
                            // Hardware keyboard: Enter sends, Shift+Enter is a new line. Left/Right are handled here
                            // because on the tablet they did not move the cursor (Shift extends the selection).
                            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (e.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    if (e.isShiftPressed) false else {
                                        if (!isGenerating && (shown.text.isNotBlank() || pendingAttachments.isNotEmpty() || pendingLinks.isNotEmpty())) send()
                                        true
                                    }
                                }
                                Key.DirectionLeft, Key.DirectionRight -> {
                                    val sel = shown.selection
                                    val left = e.key == Key.DirectionLeft
                                    val target = if (!e.isShiftPressed && !sel.collapsed) {
                                        if (left) sel.min else sel.max
                                    } else {
                                        (sel.end + if (left) -1 else 1).coerceIn(0, shown.text.length)
                                    }
                                    val next = if (e.isShiftPressed) androidx.compose.ui.text.TextRange(sel.start, target)
                                    else androidx.compose.ui.text.TextRange(target)
                                    change(shown.copy(selection = next))
                                    true
                                }
                                else -> false
                            }
                        }
                    )
                }
            }

            if (chooseFromOptions) {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    Text(
                        "Options — one per line",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    BasicTextField(
                        value = choiceOptions,
                        onValueChange = onChoiceOptionsChanged,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp, max = 110.dp)
                    )
                }
            }

            if (pendingLinks.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    pendingLinks.forEach { url -> LinkChip(url, onRemove = { onRemoveLink(url) }) }
                }
            }

            if (pendingAttachments.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 4.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    pendingAttachments.forEach { a ->
                        AttachmentChip(a, onRemove = { onRemoveAttachment(a.id) })
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Box {
                        ToggleIcon(
                            icon = Icons.Default.AttachFile,
                            on = pendingAttachments.isNotEmpty(),
                            description = "Attach file, image or video",
                            onClick = { attachMenu = true }
                        )
                        DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("File") },
                                leadingIcon = { Icon(Icons.Default.Description, null) },
                                onClick = {
                                    attachMenu = false
                                    filePicker.launch(arrayOf("*/*"))
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Image") },
                                leadingIcon = { Icon(Icons.Default.Image, null) },
                                trailingIcon = { if (!visionActive) Text("Vision required", style = MaterialTheme.typography.labelSmall) },
                                enabled = visionActive,
                                onClick = {
                                    attachMenu = false
                                    if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(context)) {
                                        imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    } else {
                                        imageFallback.launch("image/*")
                                    }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Video") },
                                leadingIcon = { Icon(Icons.Default.VideoFile, null) },
                                trailingIcon = { if (!visionActive) Text("Vision required", style = MaterialTheme.typography.labelSmall) },
                                enabled = visionActive,
                                onClick = {
                                    attachMenu = false
                                    if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(context)) {
                                        videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                                    } else {
                                        videoFallback.launch("video/*")
                                    }
                                }
                            )
                        }
                    }
                    ToggleIcon(
                        icon = Icons.Default.Language,
                        on = isWebSearchEnabled,
                        description = if (isWebSearchEnabled) "Web & image search: ON" else "Web & image search: OFF",
                        onClick = onToggleWebSearch
                    )
                    // The brain button opens a menu: thinking off / on or the model's effort levels, and the chat's
                    // decoding preset. Neither changes the other on its own.
                    Box {
                        val thinkOn = isThinkingEnabled || !thinkingSwitchable
                        ToggleIcon(
                            icon = Icons.Default.Lightbulb,
                            on = thinkOn,
                            description = when {
                                !thinkOn -> "Thinking: OFF"
                                effort.isNotBlank() -> "Thinking: $effort"
                                !thinkingSwitchable -> "Thinking: always on for this model"
                                else -> "Thinking: ON"
                            } + (com.bigmoe.onedge.core.SamplingPreset.entries.firstOrNull { it.name == chatPreset }?.let { " • " + it.label } ?: ""),
                            onClick = { thinkMenu = true }
                        )
                        DropdownMenu(expanded = thinkMenu, onDismissRequest = { thinkMenu = false }) {
                            @Composable
                            fun item(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) =
                                DropdownMenuItem(
                                    text = { Text((if (selected) "✓ " else "    ") + label) },
                                    enabled = enabled,
                                    onClick = { thinkMenu = false; onClick() }
                                )
                            Text(com.bigmoe.onedge.core.t("Thinking"), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                            item(com.bigmoe.onedge.core.t("Off"), !thinkOn, enabled = thinkingSwitchable) { onSetThinkingLevel(null) }
                            if (effortLevels.isEmpty()) {
                                item(com.bigmoe.onedge.core.t("On"), thinkOn) { onSetThinkingLevel("") }
                            } else {
                                effortLevels.forEach { level ->
                                    item(level, thinkOn && (effort == level || (effort.isBlank() && level == "high"))) { onSetThinkingLevel(level) }
                                }
                            }
                            androidx.compose.material3.HorizontalDivider()
                            Text(com.bigmoe.onedge.core.t("Decoding"), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                            item(com.bigmoe.onedge.core.t("Model card / Settings"), chatPreset.isBlank()) { onSetChatPreset("") }
                            com.bigmoe.onedge.core.SamplingPreset.entries.forEach { p ->
                                item(com.bigmoe.onedge.core.t(p.label), chatPreset == p.name) { onSetChatPreset(p.name) }
                            }
                        }
                    }
                    // Only worth a button when there is something to choose from (Settings → Chat).
                    if (systemPrompts.size > 1) {
                        val active = systemPrompts.firstOrNull { it.id == activeSystemPromptId }
                        Box {
                            ToggleIcon(
                                icon = Icons.Default.Psychology,
                                on = promptMenu,
                                description = "System prompt: " + (active?.name?.ifBlank { "(unnamed)" } ?: "none"),
                                onClick = { promptMenu = true }
                            )
                            DropdownMenu(expanded = promptMenu, onDismissRequest = { promptMenu = false }) {
                                systemPrompts.forEach { p ->
                                    DropdownMenuItem(
                                        text = { Text(p.name.ifBlank { "(unnamed)" }) },
                                        trailingIcon = { if (p.id == activeSystemPromptId) Icon(Icons.Default.Check, "Selected") },
                                        onClick = {
                                            promptMenu = false
                                            onSelectSystemPrompt(p.id)
                                        }
                                    )
                                }
                            }
                        }
                    }
                    Box {
                        ToggleIcon(
                            icon = Icons.Default.Build,
                            on = toolsFilesEnabled || toolsCodeEnabled || toolsUtilitiesEnabled || toolsTermuxEnabled || toolsHelpEnabled || toolsWikiEnabled || toolsExternalEnabled || nativeUiEnabled,
                            description = "Tool access",
                            onClick = { toolsMenu = true }
                        )
                        DropdownMenu(
                            expanded = toolsMenu, onDismissRequest = { toolsMenu = false },
                            modifier = Modifier.widthIn(min = 300.dp)
                        ) {
                            Text(com.bigmoe.onedge.core.t("Tool access"), modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Files"),
                                hint = com.bigmoe.onedge.core.t("Read, write and edit files in the workspace"),
                                checked = toolsFilesEnabled,
                                onCheckedChange = onToggleToolFiles
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Code"),
                                hint = com.bigmoe.onedge.core.t("Search and analyze code, run JavaScript"),
                                checked = toolsCodeEnabled,
                                onCheckedChange = onToggleToolCode
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Utilities"),
                                hint = com.bigmoe.onedge.core.t("Date and time, calculator, units, random, device info"),
                                checked = toolsUtilitiesEnabled,
                                onCheckedChange = onToggleToolUtilities
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Help"),
                                hint = com.bigmoe.onedge.core.t("Answers about this app from its help"),
                                checked = toolsHelpEnabled,
                                onCheckedChange = onToggleToolHelp
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Wiki"),
                                hint = com.bigmoe.onedge.core.t("Search your own notes in the wiki folder"),
                                checked = toolsWikiEnabled,
                                onCheckedChange = onToggleToolWiki
                            )
                            ToolToggleRow(
                                // The model may always ask back now; this switch decides whether it must ask before the web.
                                label = com.bigmoe.onedge.core.t("Ask before the web"),
                                hint = com.bigmoe.onedge.core.t("Asks you once before searching the web (asking back is always possible)"),
                                checked = toolsAskUserEnabled,
                                onCheckedChange = onToggleToolAskUser
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Termux"),
                                hint = com.bigmoe.onedge.core.t("Run shell commands in Termux"),
                                checked = toolsTermuxEnabled,
                                onCheckedChange = onToggleToolTermux
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("External"),
                                hint = com.bigmoe.onedge.core.t("Your HTTP tools and MCP servers"),
                                checked = toolsExternalEnabled,
                                onCheckedChange = onToggleToolExternal
                            )
                            ToolToggleRow(
                                label = com.bigmoe.onedge.core.t("Native UI"),
                                hint = com.bigmoe.onedge.core.t("Answers with cards, tables and charts"),
                                checked = nativeUiEnabled,
                                onCheckedChange = onToggleNativeUi
                            )
                        }
                    }
                }

                val canSend = textValue.isNotBlank() || pendingAttachments.isNotEmpty() || pendingLinks.isNotEmpty()
                val active = isGenerating || canSend
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ToggleIcon(
                    icon = Icons.Default.Mic,
                    on = dictation.listening,
                    description = if (dictation.listening) "Stop dictation" else "Dictate (offline)",
                    onClick = {
                        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                            context, android.Manifest.permission.RECORD_AUDIO
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (granted || dictation.listening) toggleDictation()
                        else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                    }
                )
                IconButton(
                    onClick = if (isGenerating) onStopClicked else send,
                    enabled = active,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Icon(
                        imageVector = if (isGenerating) Icons.Default.Stop else Icons.Default.ArrowUpward,
                        contentDescription = if (isGenerating) "Stop" else "Send",
                        tint = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                }
            }
        }
    }
}

@Composable
private fun ToolToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: () -> Unit,
    hint: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCheckedChange)
            .padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (hint != null) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
        Checkbox(checked = checked, onCheckedChange = { onCheckedChange() })
    }
}

@Composable
private fun AttachmentChip(item: PendingAttachment, onRemove: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.widthIn(max = 230.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 8.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = when (item.kind) {
                    AttachmentKind.FILE -> Icons.Default.Description
                    AttachmentKind.IMAGE -> Icons.Default.Image
                    AttachmentKind.VIDEO -> Icons.Default.VideoFile
                },
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                text = item.name,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                modifier = Modifier.weight(1f, fill = false)
            )
            IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.Close, contentDescription = "Remove attachment", modifier = Modifier.size(15.dp))
            }
        }
    }
}

@Composable
private fun ToggleIcon(
    icon: ImageVector,
    on: Boolean,
    description: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(20.dp)
        )
    }
}


/**
 * A shared link above the message box, shortened as a browser shows it; a long press shows the whole link. It is sent
 * in full after the typed text.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LinkChip(url: String, onRemove: () -> Unit) {
    var full by remember { mutableStateOf(false) }
    androidx.compose.material3.Surface(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.combinedClickable(onClick = { full = true }, onLongClick = { full = true })
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 10.dp)) {
            Text("🔗 " + shortUrl(url), style = MaterialTheme.typography.labelMedium, maxLines = 1)
            IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.Close, contentDescription = "Remove link", modifier = Modifier.size(16.dp))
            }
        }
    }
    if (full) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { full = false },
            title = { Text("Link") },
            text = { androidx.compose.foundation.text.selection.SelectionContainer { Text(url, style = MaterialTheme.typography.bodySmall) } },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { full = false }) { Text("OK") } }
        )
    }
}

/** "https://www.google.com/search?q=..." -> "google.com/search?q=gra…": scheme and www dropped, cut at [max]. */
internal fun shortUrl(url: String, max: Int = 36): String {
    val s = url.removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')
    return if (s.length <= max) s else s.take(max - 1) + "…"
}
