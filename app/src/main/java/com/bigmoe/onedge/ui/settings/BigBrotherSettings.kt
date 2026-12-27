package com.bigmoe.onedge.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.OnEdgeApplication
import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.data.local.datastore.EngineSettings
import com.bigmoe.onedge.tools.BigBrotherClient
import com.bigmoe.onedge.tools.BigBrotherWhen
import com.bigmoe.onedge.tools.ServerFailure
import com.bigmoe.onedge.ui.common.Tip
import com.bigmoe.onedge.ui.models.RemoteServerDialog
import kotlinx.coroutines.launch

/**
 * Settings → Web search → Big brother: may the model ask a larger one (tools/BigBrotherTool), and which ones, in which
 * order. They have a list of their own; the server models of the Models page do not appear here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BigBrotherSettings(settings: EngineSettings, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val store = remember { (context.applicationContext as OnEdgeApplication).container.bigBrotherStore }
    val servers by store.servers.collectAsState()
    // In the order they are asked; ids without an entry in this list drop out.
    val chosen = settings.bigBrotherServerIds.mapNotNull { id -> servers.firstOrNull { it.id == id } }
    fun choose(list: List<RemoteServer>) = viewModel.updateBigBrotherServerIds(list.map { it.id })
    var editing by remember { mutableStateOf<RemoteServer?>(null) }
    val scope = rememberCoroutineScope()
    /** Entry id to the result line of its test. */
    val results = remember { mutableStateMapOf<String, String>() }
    fun test(server: RemoteServer) {
        scope.launch {
            val started = System.currentTimeMillis()
            results[server.id] = t("Testing…")
            results[server.id] = try {
                val answer = BigBrotherClient.ask(server, "Hello! Greet me in one short sentence.", 100) { results[server.id] = it }
                "✓ " + t("Answers after {0} s:", "%.1f".format((System.currentTimeMillis() - started) / 1000.0)) + " " + answer
            } catch (e: ServerFailure) {
                "✗ " + e.message
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SwitchRow(
            "Big brother: ask a larger model",
            "While web search is on, a model on this device may ask a larger model when a question is too hard for it. It decides itself when to ask and puts what matters into one sentence.",
            settings.bigBrotherEnabled
        ) { viewModel.updateBigBrotherEnabled(it) }
        if (settings.bigBrotherEnabled) {
            if (servers.isNotEmpty()) {
                Hint("Larger models: tap to use or leave out. They are asked in the order of their numbers; when one cannot answer (limit used up, not reachable), the next one is asked.")
                (chosen + (servers - chosen.toSet())).forEach { server ->
                    val place = chosen.indexOf(server)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tip("Use this server model as big brother or leave it out") {
                            FilterChip(
                                selected = place >= 0,
                                onClick = { choose(if (place >= 0) chosen - server else chosen + server) },
                                label = { Text(if (place >= 0) "${place + 1} · ${server.name}" else server.name) }
                            )
                        }
                        if (place > 0) Tip("Ask this one earlier") {
                            TextButton(onClick = {
                                choose(chosen.toMutableList().apply { add(place - 1, removeAt(place)) })
                            }) { Text("↑") }
                        }
                        Tip("Change address, API key or model name, or delete it") {
                            TextButton(onClick = { editing = server }) { Text(t("Edit")) }
                        }
                        Tip("Says hello to this model and shows whether it answers, and why not") {
                            TextButton(onClick = { test(server) }) { Text(t("Test")) }
                        }
                    }
                    results[server.id]?.let {
                        Text(
                            it, style = MaterialTheme.typography.labelMedium,
                            color = if (it.startsWith("✗")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
            Tip("Add a larger model: address, API key and model name") {
                OutlinedButton(onClick = { editing = RemoteServer(name = "Big brother", baseUrl = "https://") }) { Text(t("Add larger model")) }
            }
            Tip("On which occasions the model on this device is told to ask the larger one") {
                ChoiceSetting(
                    "When to ask",
                    listOf(
                        BigBrotherWhen.ON_REQUEST to "Only when I say so",
                        BigBrotherWhen.HARD to "Hard questions",
                        BigBrotherWhen.KNOWLEDGE to "Every knowledge question"
                    ),
                    selected = settings.bigBrotherWhen
                ) { viewModel.updateBigBrotherWhen(it) }
            }
            Hint("Hard questions: exact facts, maths and logic with several steps, medicine, law, engineering, and when you doubt an answer. Small talk, creative writing and translations stay on the device; news, weather and prices are for the web search. Small models do not always follow this; you can still write \"ask your big brother\".")
            Tip("How much the larger model may answer; the model on this device has to read all of it") {
                ChoiceSetting(
                    "Answer length",
                    listOf(100 to "A few words (fastest)", 250 to "One or two sentences", 700 to "A short paragraph (slower)"),
                    selected = settings.bigBrotherAnswerChars
                ) { viewModel.updateBigBrotherAnswerChars(it) }
            }
            Hint("Any OpenAI-compatible address works, for example a PC with llama-server, OpenAI, OpenRouter or Google (https://generativelanguage.googleapis.com/v1beta/openai). Cloud services also need an API key and the model name.")
            KeyGuide(
                t("How to get a Google API key"), "https://aistudio.google.com/apikey",
                onEnter = { editing = RemoteServer(name = "Gemini", baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", model = "gemini-3.5-flash-lite") }
            ) {
                Hint("1. Tap \"Open key page\" (aistudio.google.com/apikey) and sign in with your Google account. You must be 18 or older.")
                Hint("2. Accept the terms. New users then get a project and a key automatically.")
                Hint("3. No key in the list? Tap \"Create API key\" and choose the project.")
                Hint("4. Copy the key, come back, tap \"Enter key\", paste it and save. Address and model are already filled in.")
                Hint("The model filled in is the small, quick one (gemini-3.5-flash-lite). gemini-3.8-flash knows more, but with a free account it is often overloaded and then takes minutes or does not answer. Test shows how long each one needs.")
                Hint("Your limits: aistudio.google.com/rate-limit. Daily limits start again at midnight Pacific time.")
            }
            Hint("Treat a key like a password: do not share it and do not post it in screenshots. Limits and costs depend on your account with the provider. \"HTTP 429\" means a limit is reached for now.")
            Hint("The server models of the Models page are not used here. To use a PC as big brother, add it here, too; it is never woken for a question, and skipped while it is off.")
            Hint("The question leaves the device. With \"Ask before the web\" on (wrench menu in the chat), you see the text and allow it first.")
        }
    }

    editing?.let { current ->
        RemoteServerDialog(
            initial = current,
            isNew = store.byId(current.id) == null,
            onSave = {
                // One added here is meant to be used here, after those already chosen.
                val isNew = store.byId(it.id) == null
                store.save(it)
                if (isNew) choose(chosen + it)
                test(it)
                editing = null
            },
            onDelete = { store.delete(current.id); results.remove(current.id); editing = null },
            onDismiss = { editing = null },
            bigBrother = true
        )
    }
}

/** A foldable guide to a provider's API key: the [steps], its key page, and a server model that only lacks the key. */
@Composable
private fun KeyGuide(title: String, keyUrl: String, onEnter: () -> Unit, steps: @Composable () -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Tip("Step by step: get a key and enter it here") {
            TextButton(onClick = { open = !open }) { Text((if (open) "▾ " else "▸ ") + title) }
        }
        if (open) {
            steps()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tip("Opens the provider's key page in your browser") {
                    OutlinedButton(onClick = { openExternally(context, keyUrl) }) { Text(t("Open key page")) }
                }
                Tip("New server model with address and model name filled in; only the key is missing") {
                    OutlinedButton(onClick = onEnter) { Text(t("Enter key")) }
                }
            }
        }
    }
}

/** In the real browser, not the in-app one: Google refuses its sign-in inside a WebView. */
private fun openExternally(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
