package com.bigmoe.onedge.ui.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.ui.common.Tip

/** Context sizes offered on a model's card, besides "Default" (Settings → Context). */
private val CONTEXT_CHOICES = listOf(4096, 8192, 16384, 32768, 65536, 131072, 262144)

/**
 * The model's own context size (tokens), used whenever it loads; null = the global "Context (tokens)" setting.
 * A bigger context costs KV cache memory (see KV cache next to it).
 */
@Composable
internal fun ContextRow(
    selected: Int?,
    globalCtx: Int,
    /** The context the model is loaded with right now, or null when it is not loaded. */
    loadedWith: Int?,
    onSelect: (Int?) -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val effective = selected ?: globalCtx
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Context", style = MaterialTheme.typography.labelMedium)
                Text(
                    if (selected == null) t("Settings → Context (global value)") else t("This model only"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Box {
                Tip("Context size in tokens for this model; more costs memory") {
                    OutlinedButton(onClick = { menu = true }) { Text(if (selected == null) t("Global") + " ($globalCtx)" else "$selected") }
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(t("Global") + " ($globalCtx)") }, onClick = { menu = false; onSelect(null) })
                    CONTEXT_CHOICES.forEach { n ->
                        DropdownMenuItem(text = { Text("$n") }, onClick = { menu = false; onSelect(n) })
                    }
                }
            }
        }
        if (loadedWith != null && loadedWith != effective) {
            Text(
                t("Loaded with {0}. Changes apply the next time this model loads.", loadedWith),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
