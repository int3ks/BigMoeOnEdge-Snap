package com.bigmoe.onedge.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.ui.common.Tip

private const val REPO_URL = "https://github.com/int3ks/BigMoeOnEdge-Snap"

/**
 * Settings → About: the installed version, links to the repository and its releases, the most important changes
 * (assets/about/HIGHLIGHTS.md) and the licenses shipped in the app (assets/about: LICENSE, NOTICE, llama.cpp's MIT
 * license), as Apache 2.0 and MIT ask for them to travel with the program.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun AboutSection() {
    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
    }
    var show by remember { mutableStateOf<Pair<String, String>?>(null) }
    fun open(url: String) = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("BigMoeOnEdge² $version", style = MaterialTheme.typography.titleSmall)
        Hint("Big MoE models on a phone or tablet, the experts streamed from flash. A fork of BigMoeOnEdge+ and BigMoeOnEdge, Apache License 2.0.")
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            run {
                Tip("Open the project on GitHub") {
                    OutlinedButton(onClick = { open(REPO_URL) }) { Text("GitHub") }
                }
            }
            run {
                Tip("All releases with their APKs") {
                    OutlinedButton(onClick = { open("$REPO_URL/releases") }) { Text("Releases") }
                }
            }
            run {
                Tip("The most important changes and fixes") {
                    OutlinedButton(onClick = { show = t("Version history") to asset(context, "about/HIGHLIGHTS.md") }) { Text("Version history") }
                }
            }
            run {
                Tip("License of this app and of the components it contains") {
                    OutlinedButton(onClick = {
                        show = t("Licenses") to listOf(
                            asset(context, "about/NOTICE.txt"),
                            "──────── Apache License 2.0 (this app, BigMoeOnEdge, BigMoeOnEdge+) ────────\n\n" + asset(context, "about/LICENSE.txt"),
                            "──────── MIT License (llama.cpp / ggml) ────────\n\n" + asset(context, "about/LICENSE-llama.cpp.txt")
                        ).joinToString("\n\n")
                    }) { Text("Licenses") }
                }
            }
        }
    }

    show?.let { (title, text) ->
        AlertDialog(
            onDismissRequest = { show = null },
            title = { Text(title) },
            text = {
                Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = if (title == t("Licenses")) FontFamily.Monospace else FontFamily.Default, fontSize = 12.sp))
                }
            },
            confirmButton = { TextButton(onClick = { show = null }) { Text("Close") } }
        )
    }
}

private fun asset(context: Context, path: String): String =
    runCatching { context.assets.open(path).bufferedReader().use { it.readText() } }.getOrDefault("($path missing)")
