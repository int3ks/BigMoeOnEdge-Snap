package com.bigmoe.onedge.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.OnEdgeApplication
import com.bigmoe.onedge.core.RemoteServer
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.data.local.datastore.EngineSettings
import com.bigmoe.onedge.ui.common.Tip
import com.bigmoe.onedge.ui.models.RemoteServerDialog

/**
 * Settings → Web search → Big brother: may the model ask a larger one (tools/BigBrotherTool), and which. The choices are
 * the server models of the Models page, so address, API key and Wake-on-LAN are kept in one place.
 */
@Composable
internal fun BigBrotherSettings(settings: EngineSettings, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val store = remember { (context.applicationContext as OnEdgeApplication).container.remoteServerStore }
    val servers by store.servers.collectAsState()
    val chosen = servers.firstOrNull { it.id == settings.bigBrotherServerId }
    var editing by remember { mutableStateOf<RemoteServer?>(null) }
    var googleHelp by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SwitchRow(
            "Big brother: ask a larger model",
            "While web search is on, the model may ask a larger model when a question is too hard for it. It decides itself when to ask and puts what matters into one sentence.",
            settings.bigBrotherEnabled
        ) { viewModel.updateBigBrotherEnabled(it) }
        if (settings.bigBrotherEnabled) {
            if (servers.isNotEmpty()) {
                Tip("The server model that gets the questions; the same list as on the Models page") {
                    ChoiceSetting(
                        "Larger model",
                        listOf("" to "None chosen") + servers.map { it.id to it.name },
                        selected = chosen?.id.orEmpty()
                    ) { viewModel.updateBigBrotherServerId(it) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tip("Add a server model: address, API key and model name") {
                    OutlinedButton(onClick = { editing = RemoteServer(name = "Big brother", baseUrl = "https://") }) { Text(t("Add server model")) }
                }
                if (chosen != null) Tip("Change address, API key or model name of the chosen server model") {
                    OutlinedButton(onClick = { editing = chosen }) { Text(t("Edit")) }
                }
            }
            Tip("How much the larger model may answer; the model on this device has to read all of it") {
                ChoiceSetting(
                    "Answer length",
                    listOf(100 to "A few words (fastest)", 250 to "One or two sentences", 700 to "A short paragraph (slower)"),
                    selected = settings.bigBrotherAnswerChars
                ) { viewModel.updateBigBrotherAnswerChars(it) }
            }
            Hint("Any OpenAI-compatible address works, for example a PC with llama-server, OpenAI, OpenRouter or Google (https://generativelanguage.googleapis.com/v1beta/openai). Cloud services also need an API key and the model name.")
            Tip("Step by step: get a key from Google and enter it here") {
                TextButton(onClick = { googleHelp = !googleHelp }) {
                    Text((if (googleHelp) "▾ " else "▸ ") + t("How to get a Google API key"))
                }
            }
            if (googleHelp) GoogleKeyHelp(
                onOpen = { openExternally(context, GOOGLE_KEY_URL) },
                onEnter = { editing = RemoteServer(name = "Gemini", baseUrl = GOOGLE_BASE_URL, model = GOOGLE_MODEL) }
            )
            Hint("The question leaves the device. With \"Ask before the web\" on (wrench menu in the chat), you see the text and allow it first.")
        }
    }

    editing?.let { current ->
        RemoteServerDialog(
            initial = current,
            isNew = store.byId(current.id) == null,
            onSave = {
                store.save(it)
                // The first one added here is meant to be used here.
                if (chosen == null) viewModel.updateBigBrotherServerId(it.id)
                editing = null
            },
            onDelete = null,
            onDismiss = { editing = null }
        )
    }
}

private const val GOOGLE_KEY_URL = "https://aistudio.google.com/apikey"
private const val GOOGLE_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
private const val GOOGLE_MODEL = "gemini-3.8-flash"

@Composable
private fun GoogleKeyHelp(onOpen: () -> Unit, onEnter: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Hint("1. Open Google AI Studio (aistudio.google.com/apikey) and sign in with your Google account. You must be 18 or older.")
        Hint("2. Accept the terms. New users then get a project and a key automatically.")
        Hint("3. No key in the list? Tap \"Create API key\" and choose the project.")
        Hint("4. Copy the key. Treat it like a password: do not share it and do not post it in screenshots.")
        Hint("5. Come back, tap \"Enter Google key\", paste the key and save. Address and model are already filled in.")
        Hint("6. Turn on web search in the chat (globe button) and ask something hard.")
        Hint("How many questions Google allows, and whether they cost anything, depends on your account and the model: aistudio.google.com/rate-limit. \"HTTP 429\" means the limit is reached for now; daily limits start again at midnight Pacific time.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tip("Opens the key page in your browser") {
                OutlinedButton(onClick = onOpen) { Text(t("Open Google AI Studio")) }
            }
            Tip("New server model with Google's address and model name; only the key is missing") {
                OutlinedButton(onClick = onEnter) { Text(t("Enter Google key")) }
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
