package com.bigmoe.onedge.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
