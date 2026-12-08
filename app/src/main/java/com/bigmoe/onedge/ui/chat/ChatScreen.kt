package com.bigmoe.onedge.ui.chat

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.core.EngineState
import kotlinx.coroutines.flow.first
import com.bigmoe.onedge.core.GenerationPhase
import com.bigmoe.onedge.ui.history.HistoryViewModel
import com.bigmoe.onedge.ui.home.ChatHistoryPanel
import com.bigmoe.onedge.ui.models.ModelPickerButton
import com.bigmoe.onedge.ui.models.ModelViewModel
import com.bigmoe.onedge.ui.navigation.MainNavButtons
import com.bigmoe.onedge.ui.navigation.NavMenuItem
import com.bigmoe.onedge.ui.navigation.TopTab
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import com.bigmoe.onedge.data.local.entity.MessageRole
import com.bigmoe.onedge.workspace.FileKinds
import com.bigmoe.onedge.data.local.datastore.AppVisualStyle
import com.bigmoe.onedge.ui.theme.AppTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    historyViewModel: HistoryViewModel,
    onNewChat: () -> Unit,
    onOpenChat: (String) -> Unit,
    onNavigateHome: () -> Unit,
    onNavigateToModels: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onOpenFile: (String) -> Unit,
    modelViewModel: ModelViewModel,
    wideMode: Boolean = false,
    historyPaneVisible: Boolean = true,
    onToggleHistoryPane: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    // Leaving the chat screen (settings, models, ...) withdraws the web permission given with ask_user.
    DisposableEffect(Unit) { onDispose { viewModel.onChatScreenLeft() } }
    // Send or Regenerate with no model loaded: ask which model, load it, then send / answer again.
    // The value is the message to regenerate, or "" for sending the message box.
    var regenAsk by remember { mutableStateOf<String?>(null) }
    var regenPending by remember { mutableStateOf<Pair<String, String>?>(null) }
    // No model loaded in a chat that has been used: load the model of its last answer (or the one it was started with)
    // and send / answer again once it loads; only without such a model (new chat, file gone) ask which one.
    // Server models ("remote:<id>") are not in the GGUF list: they come from the server store and load with loadRemote.
    val appCtx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val remoteStore = remember(appCtx) { (appCtx as com.bigmoe.onedge.OnEdgeApplication).container.remoteServerStore }
    fun loadAny(path: String) {
        if (com.bigmoe.onedge.core.RemoteServer.isRemotePath(path)) modelViewModel.loadRemote(path) else modelViewModel.requestLoad(path)
    }
    fun loadChatModelOrAsk(messageId: String) {
        val last = uiState.messages.lastOrNull { !it.runInfo?.path.isNullOrBlank() }?.runInfo?.path
            ?: uiState.currentSession?.modelPath
        val known = last?.takeIf { p -> modelViewModel.uiState.value.models.any { it.path == p } || remoteStore.byPath(p) != null }
        if (known != null) {
            loadAny(known)
            regenPending = messageId to known
        } else regenAsk = messageId
    }
    regenAsk?.let { messageId ->
        val modelsUi by modelViewModel.uiState.collectAsState()
        val servers by remoteStore.servers.collectAsState()
        com.bigmoe.onedge.ui.share.ModelPickerDialog(
            title = if (messageId.isEmpty()) "No model is loaded — send with which one?" else "No model is loaded — answer with which one?",
            models = modelsUi.models.filter { !com.bigmoe.onedge.core.ModelManager.isProjectorName(it.path) } +
                servers.map { com.bigmoe.onedge.core.ModelFile(path = it.path, name = it.name, sizeBytes = 0, inAppStorage = false, displayNameOverride = it.name + " (server)") },
            onPick = { path ->
                regenAsk = null
                loadAny(path)
                regenPending = messageId to path
            },
            onDismiss = { regenAsk = null }
        )
    }
    LaunchedEffect(regenPending) {
        val (messageId, path) = regenPending ?: return@LaunchedEffect
        var sawDialog = false
        // Wait for the load (a load that asks first shows its dialog on the Models page), then regenerate.
        val ready = kotlinx.coroutines.withTimeoutOrNull(10 * 60_000L) {
            kotlinx.coroutines.flow.combine(viewModel.uiState, modelViewModel.uiState) { c, m ->
                val s = c.engineState
                if (m.pendingLoad != null && !sawDialog) { sawDialog = true; onNavigateToModels() }
                // Sending only needs the load to have started: a message sent while loading is queued.
                (s is EngineState.Ready && s.info.path == path) || (messageId.isEmpty() && s is EngineState.Loading && s.path == path)
            }.first { it }
        }
        regenPending = null
        if (ready == true) {
            when (messageId) {
                "" -> viewModel.sendMessage(viewModel.uiState.value.inputDraft)
                CONTINUE_AFTER_LOAD -> viewModel.continueStopped()
                else -> viewModel.regenerate(messageId)
            }
        }
    }
    val latestUiState = rememberUpdatedState(uiState)
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // Copies [text] verbatim and says so.
    val copyToClipboard: (String) -> Unit = { text ->
        clipboard.setText(AnnotatedString(text))
        android.widget.Toast.makeText(context, "Copied", android.widget.Toast.LENGTH_SHORT).show()
    }
    DisposableEffect(Unit) {
        onDispose { viewModel.flushDraft() }
    }
    val listState = rememberLazyListState()
    val chatsDrawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    var showFilesSheet by remember { mutableStateOf(false) }
    // The top bar's title and model line; a tap on them unfolds both in a panel below the bar.
    var headerExpanded by remember { mutableStateOf(false) }
    val chatTitle = uiState.currentSession?.title ?: "New chat"
    // One model: the loaded one (it answers the next message), else the last one this chat used.
    val headerModelLine = chatHeaderModelLine(
        (uiState.engineState as? EngineState.Ready)?.info?.name ?: uiState.currentSession?.modelNames?.lastOrNull()
    )
    // Editing a sent message happens in the input bar (not in a dialog: there the text field's copy/paste menu did not
    // show on some devices). The unsent draft stays untouched and comes back after the edit.
    var editingMessage by remember { mutableStateOf<ChatMessageUiModel?>(null) }
    var editedText by remember { mutableStateOf("") }
    LaunchedEffect(uiState.currentSession?.id) { editingMessage = null } // another chat: no edit carries over

    // The live bubble shows while a response is in progress: reasoning-only counts too (a reasoning model
    // can think for a while before the first answer token), and so does a running tool.
    val showLiveBubble = uiState.isGeneratingHere
    val itemCount = uiState.messages.size + if (showLiveBubble) 1 else 0

    // Build web-source associations once per message-list update. Doing indexOfFirst/subList
    // inside each lazy row made source discovery quadratic and repeated it during recomposition.
    // Tool rounds (calls without answer text and their results) fold into one line per run of actions.
    val displayItems = remember(uiState.messages) { groupActions(uiState.messages) }
    val sourcesByAssistantId = remember(uiState.messages) {
        val result = HashMap<String, List<String>>()
        var currentTurnSources = linkedSetOf<String>()
        uiState.messages.forEach { item ->
            when (item.role) {
                MessageRole.USER -> currentTurnSources = linkedSetOf()
                MessageRole.TOOL -> currentTurnSources.addAll(extractWebSources(item.text).map { it.first })
                MessageRole.ASSISTANT -> result[item.id] = currentTurnSources.toList()
                MessageRole.SYSTEM, MessageRole.CONTEXT, MessageRole.SUMMARY -> Unit
            }
        }
        result
    }

    // "Follow" = the list sticks to the newest text while the model writes. The moment the person drags the list
    // up to read something, following stops (the model keeps writing below); the arrow button or reaching the
    // bottom again turns it back on. Programmatic scrolling never goes through nested scroll, so only real
    // finger movement switches it off.
    var follow by remember { mutableStateOf(true) }
    val atBottom by remember { derivedStateOf { !listState.canScrollForward } }
    val stopFollowing = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // finger moving down = the content moves down = the person is looking at EARLIER text
                if (available.y > 0f) follow = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(atBottom) {
        if (atBottom) follow = true
    }

    // Coalesce bursty token/reasoning updates into a bounded-rate autoscroll. Scrolling to an
    // enormous offset for every token made the UI do unnecessary layout work while generation ran.
    LaunchedEffect(listState, follow, itemCount) {
        if (follow && itemCount > 0) {
            snapshotFlow {
                    val latest = latestUiState.value
                    Triple(latest.messages.size, latest.liveText.length, latest.liveReasoning.length)
                }
                .conflate()
                .collect {
                    if (follow && itemCount > 0) {
                        listState.scrollToItem(itemCount - 1)
                        listState.scrollBy(1_000_000f) // a tall last item: show its END, not its top
                    }
                    delay(32) // at most about 30 follow-scroll passes per second
                }
        }
    }

    ModalNavigationDrawer(
        modifier = modifier,
        drawerState = chatsDrawerState,
        gesturesEnabled = !wideMode,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = if (AppTheme.visualStyle == AppVisualStyle.SOLID) MaterialTheme.colorScheme.surfaceContainerLow
                else MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
            ) {
                ChatHistoryPanel(
                    embedded = true,
                    viewModel = historyViewModel,
                    selectedSessionId = uiState.currentSession?.id,
                    onNewChat = {
                        drawerScope.launch {
                            chatsDrawerState.close()
                            onNewChat()
                        }
                    },
                    onOpenChat = { id ->
                        drawerScope.launch {
                            chatsDrawerState.close()
                            onOpenChat(id)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    ) {
    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = if (AppTheme.visualStyle == AppVisualStyle.SOLID) MaterialTheme.colorScheme.surface else Color.Transparent
                ),
                title = {
                    // One line each in the bar (it has a fixed height). A tap shows both in full right under the bar, in the
                    // bar's own colour, and the bar itself then shows nothing: the bar looks taller, nothing twice.
                    if (headerExpanded) {
                        androidx.compose.foundation.layout.Box(
                            Modifier.fillMaxWidth().height(40.dp).clickable { headerExpanded = false }
                        )
                    } else Column(Modifier.clickable { headerExpanded = !headerExpanded }) {
                        Text(
                            chatTitle,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                        if (headerModelLine != null) {
                            Text(
                                text = headerModelLine,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (!wideMode) {
                        IconButton(onClick = { drawerScope.launch { chatsDrawerState.open() } }) {
                            Icon(imageVector = Icons.Default.Menu, contentDescription = "Open chats")
                        }
                    } else {
                        IconButton(onClick = onToggleHistoryPane) {
                            Icon(
                                imageVector = Icons.Default.Menu,
                                contentDescription = if (historyPaneVisible) "Hide chat history pane" else "Show chat history pane"
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { showFilesSheet = true }) {
                        Icon(imageVector = Icons.Default.FolderOpen, contentDescription = "Chat files")
                    }
                    // The same page buttons as on every other page (Chats here shows the chat list). Models opens a
                    // small list of your models (load / unload) instead of jumping to the Models page.
                    MainNavButtons(current = TopTab.CHATS, modelsButton = {
                        ModelPickerButton(
                            viewModel = modelViewModel,
                            isGenerating = uiState.isGenerating,
                            onManageModels = onNavigateToModels
                        )
                    }, menuItems = listOf(
                        // Forget this chat's saved KV (snapshots and the held context): the next message prefills anew.
                        NavMenuItem(
                            com.bigmoe.onedge.core.t("Forget this chat's saved KV"),
                            Icons.Default.DeleteSweep,
                            enabled = uiState.currentSession != null && !uiState.isGenerating
                        ) { viewModel.forgetChatKv() }
                    ))
                }
            )
        },
        modifier = Modifier.fillMaxSize(),
        containerColor = if (AppTheme.visualStyle == AppVisualStyle.SOLID) MaterialTheme.colorScheme.surface else Color.Transparent
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
        ) {
            if (headerExpanded) {
                // The full chat title and model line (the bar cuts them to one line each); a tap folds it again.
                Surface(
                    color = if (AppTheme.visualStyle == AppVisualStyle.SOLID) MaterialTheme.colorScheme.surface else Color.Transparent,
                    modifier = Modifier.fillMaxWidth().clickable { headerExpanded = false }
                ) {
                    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 0.dp, bottom = 8.dp)) {
                        Text(chatTitle, style = MaterialTheme.typography.titleLarge)
                        if (headerModelLine != null) {
                            Text(
                                headerModelLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }
            EngineBanner(state = uiState.engineState, onOpenModels = onNavigateToModels)
            val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
            val goneOnOneDrive by remember { (appContext as com.bigmoe.onedge.OnEdgeApplication).container.chatSync.remoteDeleted }.collectAsState()
            if (uiState.currentSession?.id?.let { it in goneOnOneDrive } == true) {
                BannerRow(
                    text = "Deleted on OneDrive (another device or the PC). Writing in this chat uploads it again; to remove it here, delete it in the chat list.",
                    action = null,
                    onAction = {}
                )
            }
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (uiState.messages.isEmpty() && !showLiveBubble) {
                    EmptyChatView(onSuggestionSelected = { prompt -> viewModel.sendMessage(prompt) })
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().nestedScroll(stopFollowing)) {
                        items(items = displayItems, key = { it.key }) { item ->
                            val renderMessage: @Composable (ChatMessageUiModel) -> Unit = { message ->
                            if (message.role == MessageRole.SUMMARY) {
                                CompactionCard(summary = message.text)
                            } else if (message.role == MessageRole.TOOL) {
                                if (ImageSearchResultParser.parse(message.text) != null) {
                                    ImageSearchResultsCard(body = message.text)
                                } else {
                                    ToolResultCard(body = message.text, toolMs = message.toolMs)
                                }
                            } else {
                                val messageAttachments = uiState.attachments.filter { it.messageId == message.id }
                                val turnTools = if (message.role == MessageRole.ASSISTANT) {
                                    sourcesByAssistantId[message.id].orEmpty()
                                } else emptyList()
                                ChatMessageBubble(
                                    text = message.text,
                                    isUser = message.role == MessageRole.USER,
                                    additionalSources = turnTools,
                                    reasoning = message.reasoning,
                                    toolCalls = message.toolCalls,
                                    artifacts = message.artifacts,
                                    onOpenArtifact = viewModel::openArtifact,
                                    stats = formatStats(
                                        message.tokensPerSecond,
                                        message.prefillMs,
                                        message.generatedTokens,
                                        message.cacheHitPct,
                                        message.generationElapsedMs,
                                        message.contextUsed,
                                        message.contextTotal,
                                        message.prefillTokens,
                                        message.thinkingMs
                                    ),
                                    thinkingMs = message.thinkingMs,
                                    note = message.note,
                                    onOpenCodeArtifact = viewModel::saveCodeAsArtifact,
                                    nativeUiEnabled = uiState.settings.interactiveUiEnabled,
                                    onNativeUiAction = viewModel::sendMessage,
                                    // Long-press: user message -> Edit + Copy, assistant message -> Copy.
                                    onEdit = if (message.role == MessageRole.USER && !uiState.isGenerating) {
                                        { editingMessage = message; editedText = message.text }
                                    } else null,
                                    // Long-press / right-click: answer this turn again without editing it first.
                                    onRegenerate = if ((message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT) && !uiState.isGenerating) {
                                        {
                                            follow = true
                                            val e = uiState.engineState
                                            if (e is EngineState.Ready || e is EngineState.Loading) viewModel.regenerate(message.id)
                                            else loadChatModelOrAsk(message.id)
                                        }
                                    } else null,
                                    // The complete message exactly as stored: no telemetry, labels or renderer fences.
                                    onCopy = if (message.rawContent.isNotEmpty()) {
                                        { copyToClipboard(message.rawContent) }
                                    } else null
                                )
                                if (message.role == MessageRole.USER && messageAttachments.isNotEmpty()) {
                                    AttachmentMessageChips(messageAttachments, onOpenFile)
                                }
                                if (message.role == MessageRole.ASSISTANT) {
                                    ArtifactMessageChips(uiState.artifacts.filter { it.messageId == message.id && it.language != FileKinds.FOLDER }, onOpenFile)
                                }
                                // An answer with a bmoe-settings block (settings advice): show the changes, apply on tap.
                                if (message.role == MessageRole.ASSISTANT && !message.archived &&
                                    com.bigmoe.onedge.core.SettingsAdvice.hasBlock(message.rawContent)
                                ) {
                                    SuggestedSettingsCard(
                                        text = message.rawContent,
                                        settings = uiState.settings,
                                        onApply = { viewModel.applySuggestedSettings(it) }
                                    )
                                }
                                // Last answer of a turn: page through Regenerate's answers, model and run details.
                                message.variant?.let { v ->
                                    TurnVariantBar(
                                        info = v,
                                        runInfo = message.runInfo,
                                        timestamp = message.timestamp,
                                        statsLine = formatStats(
                                            message.tokensPerSecond, message.prefillMs, message.generatedTokens,
                                            message.cacheHitPct, message.generationElapsedMs, message.contextUsed,
                                            message.contextTotal, message.prefillTokens, message.thinkingMs
                                        ),
                                        enabled = true,
                                        onShow = { slot -> viewModel.showVariant(v, slot) }
                                    )
                                }
                            }
                            }
                            when (item) {
                                is ChatDisplayItem.Single -> renderMessage(item.message)
                                is ChatDisplayItem.Actions -> ActionGroupRow(item.messages, renderMessage)
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                        }
                        // A run stopped before its final answer (last message: an answer marked Stopped, or a tool
                        // result): Continue goes on with everything gathered instead of starting over like Regenerate.
                        val lastMsg = uiState.messages.lastOrNull()
                        // Shown also without a loaded model (after an update, say): a tap then says to load one.
                        val canContinue = !uiState.isGenerating && !showLiveBubble && lastMsg != null &&
                            (lastMsg.role == MessageRole.TOOL ||
                                (lastMsg.role == MessageRole.ASSISTANT && lastMsg.note == com.bigmoe.onedge.core.AgentController.NOTE_STOPPED))
                        if (canContinue) {
                            item(key = "continue_stopped") {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                                    com.bigmoe.onedge.ui.common.Tip("Go on where it stopped, with everything it found so far") {
                                        androidx.compose.material3.OutlinedButton(onClick = {
                                            // No model: load the chat's last one (or ask), then continue, as sending does.
                                            if (uiState.engineState is com.bigmoe.onedge.core.EngineState.Ready) viewModel.continueStopped()
                                            else loadChatModelOrAsk(CONTINUE_AFTER_LOAD)
                                        }) { Text("Continue") }
                                    }
                                }
                            }
                        }
                        if (showLiveBubble) {
                            item(key = "live_bubble") {
                              Column {
                                if (uiState.liveText.isEmpty() && uiState.liveReasoning.isEmpty()) {
                                    LiveStatusRow(
                                        uiState.liveStatus,
                                        if (uiState.pendingConfirmation != null) null else if (uiState.toolRunning) formatToolTelemetry(uiState.toolElapsedMs, uiState.toolLimitMs, uiState.toolQuietMs) else formatStats(
                                            uiState.liveTokensPerSecond, null, uiState.generationTokens, null,
                                            uiState.generationElapsedMs, uiState.contextUsed.takeIf { it > 0 }, uiState.contextTotal
                                        ),
                                        detail = uiState.liveDetail,
                                        onCancel = if (uiState.toolRunning) viewModel::cancelTool else null,
                                        output = uiState.liveOutput,
                                        cancelling = uiState.toolCancelling,
                                        approval = uiState.pendingConfirmation,
                                        onApprove = { viewModel.resolveConfirmation(it) }
                                    )
                                } else {
                                    ChatMessageBubble(
                                        text = uiState.liveText,
                                        isUser = false,
                                        isStreaming = uiState.liveText.isNotEmpty() || uiState.liveStatus == null,
                                        reasoning = uiState.liveReasoning.ifEmpty { null },
                                        isReasoningStreaming = uiState.liveText.isEmpty(),
                                        // While only the reasoning streams: no changing numbers, just the folded block.
                                        stats = if (uiState.liveText.isEmpty()) null else formatStats(
                                            uiState.liveTokensPerSecond, null, uiState.generationTokens, null,
                                            uiState.generationElapsedMs, uiState.contextUsed.takeIf { it > 0 }, uiState.contextTotal
                                        ),
                                        thinkingMs = uiState.liveTiming.thinkingMs,
                                        thinkingStartedAt = uiState.liveTiming.phaseStartedAt.takeIf { uiState.liveTiming.phase == GenerationPhase.THINKING },
                                        onOpenCodeArtifact = viewModel::saveCodeAsArtifact,
                                        nativeUiEnabled = uiState.settings.interactiveUiEnabled,
                                        onNativeUiAction = viewModel::sendMessage
                                    )
                                    uiState.liveStatus?.let {
                                        LiveStatusRow(
                                            it,
                                            if (uiState.pendingConfirmation != null) null else if (uiState.toolRunning) formatToolTelemetry(uiState.toolElapsedMs, uiState.toolLimitMs, uiState.toolQuietMs) else formatStats(
                                                uiState.liveTokensPerSecond, null, uiState.generationTokens, null,
                                                uiState.generationElapsedMs, uiState.contextUsed.takeIf { it > 0 }, uiState.contextTotal
                                            ),
                                            detail = uiState.liveDetail,
                                            onCancel = if (uiState.toolRunning) viewModel::cancelTool else null,
                                            output = uiState.liveOutput,
                                            cancelling = uiState.toolCancelling,
                                            approval = uiState.pendingConfirmation,
                                            onApprove = { viewModel.resolveConfirmation(it) }
                                        )
                                    }
                                    if (!uiState.toolRunning && uiState.pendingConfirmation == null) {
                                        // Phase timer, "Thought for", prefill speed (BigMoeOnEdge+); the decode speed is in the stats above.
                                        LiveStatusLine(uiState.liveTiming.copy(decodeTokensPerSecond = 0.0))
                                    }
                                }
                              }
                            }
                        }
                    }
                }
                if (!follow && itemCount > 0) {
                    SmallFloatingActionButton(
                        onClick = { follow = true },
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 12.dp)
                    ) {
                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Jump to the newest text")
                    }
                }
            }

            uiState.info?.let { InfoBar(text = it, onDismiss = { viewModel.dismissInfo() }) }
            uiState.notice?.let { NoticeBar(text = it, onDismiss = { viewModel.dismissNotice() }) }

            // ask_user: pinned above the input bar (not in the list), so it stays visible above the keyboard.
            uiState.pendingQuestion?.let { q ->
                AskUserCard(
                    question = q,
                    onAnswer = { viewModel.resolveQuestion(it) },
                    onDismiss = { viewModel.resolveQuestion(null) }
                )
            }

            val editing = editingMessage
            if (editing != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp)
                ) {
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Editing your message. Sending it replaces the replies after it.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { editingMessage = null }) { Text("Cancel") }
                    }
                }
            }
            Box(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
            ChatInputBar(
                textValue = if (editing != null) editedText else uiState.inputDraft,
                onTextChanged = { if (editing != null) editedText = it else viewModel.setInputDraft(it) },
                onSendClicked = {
                    if (editing != null) {
                        if (editedText.isNotBlank() && !uiState.isGenerating) {
                            follow = true
                            viewModel.editUserMessage(editing.id, editedText)
                            editingMessage = null
                        }
                    } else if ((uiState.inputDraft.isNotBlank() || uiState.pendingAttachments.isNotEmpty() || uiState.pendingLinks.isNotEmpty()) && !uiState.isGenerating) {
                        follow = true
                        val e = uiState.engineState
                        if (e is EngineState.Ready || e is EngineState.Loading) viewModel.sendMessage(uiState.inputDraft)
                        else loadChatModelOrAsk("")
                    }
                },
                onStopClicked = { viewModel.stopGeneration() },
                isGenerating = uiState.isGenerating,
                isWebSearchEnabled = uiState.settings.isWebSearchEnabled,
                onToggleWebSearch = { viewModel.toggleWebSearch() },
                isThinkingEnabled = uiState.settings.thinkingEnabled,
                thinkingSwitchable = uiState.thinkingSwitchable,
                onToggleThinking = { viewModel.toggleThinking() },
                effortLevels = uiState.effortLevels,
                effort = uiState.settings.reasoningEffort,
                chatPreset = uiState.settings.chatSamplingPreset,
                onSetThinkingLevel = { viewModel.setThinkingLevel(it) },
                onSetChatPreset = { viewModel.setChatPreset(it) },
                systemPrompts = uiState.settings.systemPrompts,
                activeSystemPromptId = uiState.settings.systemPromptId,
                onSelectSystemPrompt = viewModel::selectSystemPrompt,
                visionActive = uiState.visionActive,
                pendingAttachments = uiState.pendingAttachments,
                pendingLinks = uiState.pendingLinks,
                onRemoveLink = viewModel::removePendingLink,
                onAddAttachment = { uri, kind -> viewModel.addAttachment(context.contentResolver, uri, kind) },
                onRemoveAttachment = viewModel::removePendingAttachment,
                toolsFilesEnabled = uiState.settings.toolsFilesEnabled,
                toolsCodeEnabled = uiState.settings.toolsCodeEnabled,
                toolsUtilitiesEnabled = uiState.settings.toolsUtilitiesEnabled,
                toolsTermuxEnabled = uiState.settings.toolsTermuxEnabled,
                toolsHelpEnabled = uiState.settings.toolsHelpEnabled,
                toolsWikiEnabled = uiState.settings.toolsWikiEnabled,
                toolsAskUserEnabled = uiState.settings.toolsAskUserEnabled,
                onToggleToolFiles = viewModel::toggleToolFiles,
                onToggleToolCode = viewModel::toggleToolCode,
                onToggleToolUtilities = viewModel::toggleToolUtilities,
                onToggleToolTermux = viewModel::toggleToolTermux,
                onToggleToolHelp = viewModel::toggleToolHelp,
                onToggleToolWiki = viewModel::toggleToolWiki,
                onToggleToolAskUser = viewModel::toggleToolAskUser,
                toolsExternalEnabled = uiState.settings.toolsExternalEnabled,
                onToggleToolExternal = viewModel::toggleToolExternal,
                nativeUiEnabled = uiState.settings.interactiveUiEnabled,
                onToggleNativeUi = viewModel::toggleNativeUi,
                chooseFromOptions = uiState.chooseFromOptions,
                choiceOptions = uiState.choiceOptions,
                onToggleChooseFromOptions = viewModel::toggleChooseFromOptions,
                onChoiceOptionsChanged = viewModel::setChoiceOptions,
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(vertical = 8.dp)
            )
            }
        }
    }
    }

    LaunchedEffect(uiState.openFilePath) {
        uiState.openFilePath?.let { path ->
            onOpenFile(path)
            viewModel.consumeOpenFile()
        }
    }

    if (showFilesSheet) {
        ChatFilesSheet(
            artifacts = uiState.artifacts,
            attachments = uiState.attachments,
            onOpenFile = { path -> showFilesSheet = false; onOpenFile(path) },
            onDismiss = { showFilesSheet = false }
        )
    }

    uiState.pendingConfirmation?.let { request ->
        AlertDialog(
            onDismissRequest = { viewModel.resolveConfirmation(false) },
            title = { Text(request.title) },
            text = {
                Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(request.message)
                    request.diff?.let { DiffPreview(it) }
                }
            },
            confirmButton = { TextButton(onClick = { viewModel.resolveConfirmation(true) }) { Text(request.approveText) } },
            dismissButton = { TextButton(onClick = { viewModel.resolveConfirmation(false) }) { Text(request.rejectText) } }
        )
    }
}

@Composable
private fun DiffPreview(diff: String) {
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        diff.lineSequence().forEach { line ->
            val color = when {
                line.startsWith("+") && !line.startsWith("+++") -> Color(0xFF3AA76D)
                line.startsWith("-") && !line.startsWith("---") -> Color(0xFFD45B5B)
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = color)
        }
    }
}

@Composable
private fun AttachmentMessageChips(attachments: List<com.bigmoe.onedge.data.repository.AttachmentDomainModel>, onOpenFile: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        attachments.forEach { a ->
            Text(
                "${a.kind.name.lowercase().replaceFirstChar { it.uppercase() }}: ${a.name}",
                modifier = Modifier.padding(vertical = 3.dp).clickable(onClick = { onOpenFile(a.path) }),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun ArtifactMessageChips(artifacts: List<com.bigmoe.onedge.data.repository.ArtifactDomainModel>, onOpenFile: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        artifacts.forEach { a ->
            Text(
                "Artifact: ${a.title}",
                modifier = Modifier.padding(vertical = 3.dp).clickable(onClick = { onOpenFile(a.path) }),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun EngineBanner(state: EngineState, onOpenModels: () -> Unit) {
    when (state) {
        is EngineState.Ready -> Unit
        is EngineState.Loading -> BannerRow(
            text = "Loading model… " + when (state.step) {
                com.bigmoe.onedge.core.LoadStep.NONE -> "this can take a minute."
                com.bigmoe.onedge.core.LoadStep.MODEL, com.bigmoe.onedge.core.LoadStep.DRAFT,
                com.bigmoe.onedge.core.LoadStep.WEIGHTS -> "${state.step.label} • ${(state.fraction * 100).toInt()} %"
                else -> "${state.step.label}…"
            },
            action = null,
            onAction = {},
            showSpinner = true
        )
        is EngineState.Failed -> {
            // Tap the text for the whole message; short by default so the chat keeps its room.
            var full by remember(state) { mutableStateOf(false) }
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val long = state.message.length > 160
            BannerRow(
                text = t("Model failed to load: {0}", if (full || !long) state.message else state.message.take(160) + " …"),
                action = t("Models"),
                onAction = onOpenModels,
                onTextClick = if (long) ({ full = !full }) else null,
                // What a failed NPU load leaves behind is cleared only by a fresh process (like Force stop).
                extraAction = if (com.bigmoe.onedge.core.ModelFamilies.isNpuMemoryError(state.message)) t("Restart app") else null,
                extraTip = "Ends and restarts the app, like Force stop, so the NPU is clean again. Load the model yourself afterwards.",
                onExtraAction = { com.bigmoe.onedge.core.AppRestart.restart(ctx) }
            )
        }
        EngineState.Unloaded -> BannerRow(
            text = "No model loaded • Tap the model icon in the top-right to load one.",
            action = null,
            onAction = onOpenModels
        )
    }
}

@Composable
private fun BannerRow(
    text: String,
    action: String?,
    onAction: () -> Unit,
    showSpinner: Boolean = false,
    onTextClick: (() -> Unit)? = null,
    extraAction: String? = null,
    extraTip: String = "",
    onExtraAction: () -> Unit = {}
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (showSpinner) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f).then(if (onTextClick != null) Modifier.clickable(onClick = onTextClick) else Modifier)
            )
            if (extraAction != null) com.bigmoe.onedge.ui.common.Tip(extraTip) { TextButton(onClick = onExtraAction) { Text(extraAction) } }
            if (action != null) TextButton(onClick = onAction) { Text(action) }
        }
    }
}

/** A plain hint (message queued, settings applied): quiet colors, errors keep the red [NoticeBar]. */
@Composable
private fun InfoBar(text: String, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(imageVector = Icons.Default.Close, contentDescription = "Dismiss", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun NoticeBar(text: String, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            IconButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)) }) {
                Icon(imageVector = Icons.Default.ContentCopy, contentDescription = "Copy")
            }
            IconButton(onClick = onDismiss) {
                Icon(imageVector = Icons.Default.Close, contentDescription = "Dismiss")
            }
        }
    }
}

@Composable
private fun LiveStatusRow(
    /** null = the prompt is being read; [StatusWords.READING_RESULT] = a tool result is: both show changing words. */
    status: String?,
    telemetry: String? = null,
    detail: String? = null,
    onCancel: (() -> Unit)? = null,
    /** A running command's output so far: folded to its last line ([detail]), unfolds to all of it. */
    output: String? = null,
    cancelling: Boolean = false,
    /** A tool waits for the user's approval: shown right here with Accept / Reject (the dialog may be out of sight). */
    approval: com.bigmoe.onedge.tools.ConfirmationRequest? = null,
    onApprove: (Boolean) -> Unit = {}
) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    // Folded by default: only the dots and the status. Telemetry and a command's output on tap.
    var details by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val hasDetails = !telemetry.isNullOrBlank() || !output.isNullOrBlank() || !detail.isNullOrBlank()
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = if (hasDetails) Modifier.clickable { details = !details } else Modifier
        ) {
            WorkingDots()
            val text = when (status) {
                null -> rememberStatusWord(StatusWords.READING)
                StatusWords.READING_RESULT -> rememberStatusWord(StatusWords.RESULT)
                else -> status
            }
            Text(
                text = text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary,
                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (hasDetails) {
                com.bigmoe.onedge.ui.common.Tip(if (details) t("Hide details") else t("Show speed, tokens and output")) {
                    Icon(
                        imageVector = if (details) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null, tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            if (approval != null) {
                androidx.compose.material3.Button(
                    onClick = { onApprove(true) },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(approval.approveText, style = MaterialTheme.typography.labelMedium) }
                androidx.compose.material3.OutlinedButton(
                    onClick = { onApprove(false) },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(approval.rejectText, style = MaterialTheme.typography.labelMedium) }
            } else if (onCancel != null) {
                androidx.compose.material3.OutlinedButton(
                    onClick = onCancel,
                    enabled = !cancelling,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(if (cancelling) "Stopping…" else "Cancel", style = MaterialTheme.typography.labelMedium) }
            }
        }
        if (details && !telemetry.isNullOrBlank()) {
            // Own line: in the status row a long telemetry took the whole width and squeezed the status to nothing.
            Text(
                telemetry, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(start = 16.dp, top = 2.dp)
            )
        }
        val mono = androidx.compose.ui.text.font.FontFamily.Monospace
        if (approval != null) {
            // What is to be approved, e.g. "$ pip install -q fpdf2 / Folder: workspace".
            Text(
                approval.title + "\n" + approval.message,
                style = MaterialTheme.typography.labelSmall, fontFamily = mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 6, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp)
            )
        } else if (details && !output.isNullOrBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .padding(start = 16.dp, top = 2.dp)
                    .clickable { expanded = !expanded }
            ) {
                Text(
                    if (expanded) "▾ Output" else "▸ Output",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary
                )
                if (expanded) {
                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                    Text(
                        "Copy",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { clipboard.setText(androidx.compose.ui.text.AnnotatedString(output.trimEnd())) }
                    )
                }
                if (!expanded && !detail.isNullOrBlank()) {
                    Text(
                        detail, style = MaterialTheme.typography.labelSmall, fontFamily = mono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
            if (expanded) {
                val scroll = androidx.compose.foundation.rememberScrollState()
                // Follows the end like a terminal: after each new chunk, once it is laid out, scroll to the bottom.
                androidx.compose.runtime.LaunchedEffect(output) {
                    androidx.compose.runtime.withFrameNanos { }
                    scroll.scrollTo(scroll.maxValue)
                }
                androidx.compose.material3.Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp)
                ) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            output.trimEnd(),
                            style = MaterialTheme.typography.labelSmall, fontFamily = mono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .heightIn(max = 280.dp)
                                .verticalScroll(scroll)
                                .padding(8.dp)
                        )
                    }
                }
            }
        } else if (details && !detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp, top = 2.dp)
            )
        }
    }
}

/** "3 min 05 s / 30 min • no output for 2 min" for a running tool. */
internal fun formatToolTelemetry(elapsedMs: Long, limitMs: Long?, quietMs: Long): String {
    val b = StringBuilder(formatToolElapsed(elapsedMs))
    if (limitMs != null && limitMs > 0) {
        b.append(" / ").append(if (limitMs % 60_000L == 0L) "${limitMs / 60_000L} min" else formatToolElapsed(limitMs))
    }
    if (quietMs >= 60_000L) b.append(" • no output for ").append(quietMs / 60_000L).append(" min")
    return b.toString()
}

/** "12 s" / "3 min 05 s" for a running tool. */
internal fun formatToolElapsed(ms: Long): String {
    val s = ms / 1000
    return if (s < 60) "$s s" else "${s / 60} min ${(s % 60).toString().padStart(2, '0')} s"
}

/**
 * The chat header's model line: the model's name (or alias) with free RAM, the expert cache, zram and faults (sampled
 * every 2 s, the figures to watch when a big model and its cache leave the device little room), temperature and cores.
 * Null without a model.
 */
@Composable
private fun chatHeaderModelLine(modelName: String?): String? {
    val memoryNow by com.bigmoe.onedge.core.MemoryWatch.now.collectAsState()
    val aliases by com.bigmoe.onedge.core.ModelAliases.map.collectAsState()
    val cacheNow by com.bigmoe.onedge.core.CacheGrow.cache.collectAsState()
    val thermal by com.bigmoe.onedge.core.AutoCores.reading.collectAsState()
    if (modelName == null) return null
    return (aliases[modelName] ?: modelName) + (memoryNow?.let { m ->
        " • ${m.freeMb} MiB free" +
            (cacheNow?.let { c -> " • ${c.first} MiB cache (${c.second} used)" } ?: "") +
            (if (m.swapMb >= 0) " • ${m.swapMb} MiB in zram" else "") +
            (if (m.faultsPerSec >= 0) " • ${m.faultsPerSec} faults/s" else "")
    } ?: "") +
        (thermal.headroom?.let { " • heat ${(it * 100).toInt()} %" } ?: "") +
        (if (thermal.status > 0) " (throttle ${thermal.status})" else "") +
        (if (thermal.honorLevel > 0) " (Honor ${thermal.honorLevel})" else "") +
        (thermal.cores?.let { n ->
            " • $n cores" + (thermal.busy?.let { b -> " (" + String.format(java.util.Locale.US, "%.1f", b) + " busy)" } ?: "")
        } ?: "")
}

/** One row of the chat list: a normal message, or a run of agent actions shown as one foldable line. */
sealed interface ChatDisplayItem {
    val key: String
    data class Single(val message: ChatMessageUiModel) : ChatDisplayItem { override val key get() = message.id }
    data class Actions(val messages: List<ChatMessageUiModel>) : ChatDisplayItem { override val key get() = "actions_" + messages.first().id }
}

/** A tool call round without answer text, or a tool result (image results stay visible as cards). */
private fun isAction(m: ChatMessageUiModel): Boolean = when (m.role) {
    MessageRole.TOOL -> ImageSearchResultParser.parse(m.text) == null
    MessageRole.ASSISTANT -> m.text.isBlank() && m.toolCalls.isNotEmpty() && m.variant == null
    else -> false
}

internal fun groupActions(messages: List<ChatMessageUiModel>): List<ChatDisplayItem> {
    val out = ArrayList<ChatDisplayItem>()
    var run = ArrayList<ChatMessageUiModel>()
    fun flush() { if (run.isNotEmpty()) { out.add(ChatDisplayItem.Actions(run)); run = ArrayList() } }
    for (m in messages) {
        if (isAction(m)) run.add(m) else { flush(); out.add(ChatDisplayItem.Single(m)) }
    }
    flush()
    return out
}

/** Folded: the latest action and how many there were; a tap shows every call and result as before. */
@Composable
private fun ActionGroupRow(messages: List<ChatMessageUiModel>, renderMessage: @Composable (ChatMessageUiModel) -> Unit) {
    var expanded by remember(messages.first().id) { mutableStateOf(false) }
    val steps = messages.count { it.role == MessageRole.ASSISTANT }.coerceAtLeast(1)
    val latest = messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.toolCalls?.lastOrNull()
        ?: toolResultTitle(messages.last().text)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(horizontal = 16.dp, vertical = 6.dp),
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
            text = if (steps > 1) "$latest · " + t("{0} steps", steps) else latest,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = if (expanded) "Collapse" else "Expand",
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(16.dp)
        )
    }
    if (expanded) Column { messages.forEach { renderMessage(it) } }
}


/** regenPending's message id for "continue the stopped run once the chat's model has loaded". */
private const val CONTINUE_AFTER_LOAD = "\u0000continue"
