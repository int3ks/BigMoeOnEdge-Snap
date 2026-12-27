package com.bigmoe.onedge.ui.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.OnEdgeApplication
import com.bigmoe.onedge.core.EngineState
import com.bigmoe.onedge.core.RemoteModels
import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.core.WakeOnLan
import com.bigmoe.onedge.core.t
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.launch

/** Models page: server models behind an OpenAI-compatible API (llama-server on the PC, ...). */
@Composable
fun RemoteServersCard(viewModel: ModelViewModel) {
    val context = LocalContext.current
    val store = remember { (context.applicationContext as OnEdgeApplication).container.remoteServerStore }
    val servers by store.servers.collectAsState()
    val engine by viewModel.engineState.collectAsState()
    val loadedPath = (engine as? EngineState.Ready)?.info?.path
    val loading = engine is EngineState.Loading
    var editing by remember { mutableStateOf<RemoteServer?>(null) }

    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Server models (OpenAI API)", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Text(
                "Use a model on another machine, e.g. llama-server on the PC: base URL like http://192.168.1.20:8080/v1. " +
                    "Tools and Termux work as with a local model.",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            servers.forEach { s ->
                val isLoaded = s.path == loadedPath
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            s.baseUrl + (s.model.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()) +
                                (if (s.wolMac.isNotBlank()) " • WoL" else "") + if (isLoaded) " • Loaded" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { editing = s }) { Text("Edit") }
                    OutlinedButton(
                        enabled = !loading,
                        onClick = { if (isLoaded) viewModel.unload() else viewModel.loadRemote(s.path) }
                    ) { Text(if (isLoaded) "Unload" else "Use") }
                }
            }
            OutlinedButton(onClick = { editing = RemoteServer(name = "PC llama.cpp", baseUrl = "http://") }) { Text("Add server model") }
        }
    }

    editing?.let { current ->
        RemoteServerDialog(
            initial = current,
            isNew = store.byId(current.id) == null,
            onSave = { store.save(it); editing = null },
            onDelete = {
                if (current.path == loadedPath) viewModel.unload()
                store.delete(current.id); editing = null
            },
            onDismiss = { editing = null }
        )
    }
}

@Composable
internal fun RemoteServerDialog(
    initial: RemoteServer,
    isNew: Boolean,
    onSave: (RemoteServer) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    /** For the big brother list: no context size and no Wake-on-LAN (it never wakes a machine). */
    bigBrother: Boolean = false
) {
    var name by remember { mutableStateOf(initial.name) }
    var url by remember { mutableStateOf(initial.baseUrl) }
    var key by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var ctx by remember { mutableStateOf(initial.contextSize.toString()) }
    var mac by remember { mutableStateOf(initial.wolMac) }
    var wolHost by remember { mutableStateOf(initial.wolHost) }
    var wolPort by remember { mutableStateOf(if (initial.wolPort > 0) initial.wolPort.toString() else "") }
    var wolWait by remember { mutableStateOf(initial.wolTimeoutS.toString()) }
    var advanced by remember { mutableStateOf(initial.wolMac.isNotBlank()) }
    var wakeResult by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val macOk = mac.isBlank() || WakeOnLan.parseMac(mac) != null
    val valid = name.isNotBlank() && (url.startsWith("http://") || url.startsWith("https://")) && url.length > 10 && macOk
    fun edited() = initial.copy(
        name = name.trim(), baseUrl = url, apiKey = key, model = model,
        contextSize = (ctx.toIntOrNull() ?: 32768).coerceIn(1024, 2_000_000),
        wolMac = mac.trim(), wolHost = wolHost.trim(),
        wolPort = wolPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0,
        wolTimeoutS = (wolWait.toIntOrNull() ?: 120).coerceIn(10, 600)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (bigBrother) { if (isNew) t("Add larger model") else t("Edit larger model") }
                else if (isNew) "Add server model" else "Edit server model"
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())
            ) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(
                    url, { url = it.trim() }, label = { Text("Base URL (…/v1 or …/v1beta/openai)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )
                OutlinedTextField(
                    key, { key = it.trim() }, label = { Text("API key (optional)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                OutlinedTextField(model, { model = it.trim() }, label = { Text("Model name (optional)") }, singleLine = true)
                ModelChooser(
                    enabled = url.startsWith("http://") || url.startsWith("https://"),
                    server = { edited() }, current = model, onPick = { model = it }
                )
                if (!bigBrother) OutlinedTextField(
                    ctx, { ctx = it.filter(Char::isDigit) }, label = { Text("Context size (tokens)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                if (!bigBrother) com.bigmoe.onedge.ui.common.Tip("Wake-on-LAN and other extra settings") {
                    TextButton(onClick = { advanced = !advanced }) {
                        Text((if (advanced) "▾ " else "▸ ") + t("Advanced: Wake-on-LAN"))
                    }
                }
                if (advanced && !bigBrother) {
                    Text(
                        t("Wakes the machine when the server does not answer: magic packets go to its IP (ports 9 and 7), to the LAN broadcast and, if set, to the external address. Then the app waits until the server answers."),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        mac, { mac = it.trim() }, label = { Text(t("MAC address (blank = no waking)")) }, singleLine = true,
                        isError = !macOk, placeholder = { Text("AA:BB:CC:DD:EE:FF") }
                    )
                    OutlinedTextField(
                        wolHost, { wolHost = it.trim() }, label = { Text(t("External address (optional)")) }, singleLine = true,
                        placeholder = { Text("home.example.org") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            wolPort, { wolPort = it.filter(Char::isDigit).take(5) }, label = { Text(t("Its port (9)")) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            wolWait, { wolWait = it.filter(Char::isDigit).take(3) }, label = { Text(t("Wait (s)")) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f)
                        )
                    }
                    com.bigmoe.onedge.ui.common.Tip("Send the magic packet now and wait until the server answers") {
                        OutlinedButton(
                            enabled = valid && mac.isNotBlank() && wakeResult != WAKING,
                            onClick = {
                                wakeResult = WAKING
                                scope.launch {
                                    val server = edited()
                                    // Sends even when the server already answers (a test of the packet itself).
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { WakeOnLan.send(server) }
                                    wakeResult = WakeOnLan.wakeAndWait(server) { wakeResult = it } ?: t("The server answers.")
                                }
                            }
                        ) { Text(t("Wake now")) }
                    }
                    wakeResult?.let {
                        Text(
                            if (it == WAKING) t("Sending…") else it,
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    if (bigBrother) t("The API key stays in the app; it is not synced and not part of the settings export.")
                    else "The API key stays in the app and in your own OneDrive (sync); it is not part of the settings export.",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!isNew) TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onSave(edited()) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Asks the server for its models and offers them for picking, below the Model name field. */
@Composable
private fun ModelChooser(enabled: Boolean, server: () -> RemoteServer, current: String, onPick: (String) -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var models by remember { mutableStateOf<List<RemoteModels.Usable>>(emptyList()) }
    /** "7/22" while the models are tested. */
    var tested by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    com.bigmoe.onedge.ui.common.Tip("Asks the server which models it offers; Google's are tested with one tiny request each, so only usable ones appear") {
        OutlinedButton(
            enabled = enabled && !busy,
            onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val s = server()
                        filter = ""
                        models = emptyList()
                        val names = RemoteModels.list(s)
                        if (!RemoteModels.testsModels(s)) models = names.map { RemoteModels.Usable(it, null) }
                        else {
                            var done = 0
                            tested = "0/${names.size}"
                            RemoteModels.test(s, names) { r ->
                                done++
                                tested = "$done/${names.size}"
                                // The quickest first, those that cannot answer right now last.
                                if (r != null) models = (models + r).sortedBy { it.ms ?: Long.MAX_VALUE }
                            }
                            if (models.isEmpty()) error = t("None of the models can be used with this key.")
                        }
                    } catch (e: RemoteModels.Failure) {
                        models = emptyList()
                        error = e.message
                    } finally {
                        busy = false
                        tested = null
                    }
                }
            }
        ) { Text(tested?.let { t("Testing models {0}…", it) } ?: if (busy) t("Loading…") else t("Choose model")) }
    }
    error?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
    if (models.isNotEmpty()) {
        if (models.size > 12) OutlinedTextField(filter, { filter = it }, label = { Text(t("Search models")) }, singleLine = true)
        val shown = models.filter { it.name.contains(filter.trim(), ignoreCase = true) }
        // Scrolls on its own; some services offer hundreds of models, the search finds the rest.
        Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            shown.take(MAX_SHOWN).forEach { m ->
                TextButton(enabled = !busy, onClick = { onPick(m.name); models = emptyList() }, modifier = Modifier.fillMaxWidth()) {
                    val extra = m.note ?: m.ms?.let { "%.1f s".format(it / 1000.0) }
                    Text(
                        (if (m.name == current) "✓ " else "") + m.name + (extra?.let { " · $it" } ?: ""),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            if (shown.size > MAX_SHOWN) Text(
                t("{0} more, use the search", shown.size - MAX_SHOWN),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Most models listed at once in [ModelChooser]. */
private const val MAX_SHOWN = 60

/** wakeResult while the Wake now test runs. */
private const val WAKING = "\u0000waking"
