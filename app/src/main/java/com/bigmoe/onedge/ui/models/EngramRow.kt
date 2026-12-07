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
import com.bigmoe.onedge.core.Engram
import com.bigmoe.onedge.core.ModelFile
import java.io.File
import com.bigmoe.onedge.core.t

/**
 * Qwen4's engram table (per_layer_token_embd): inside the model (Check / Split off), a part of its own, or a table file
 * attached from the Models folder, loaded as the model's second part. Shown only for models that have one or need one.
 */
@Composable
internal fun EngramRow(
    info: Engram.Info?,
    engrams: List<ModelFile>,
    attached: String?,
    isLoaded: Boolean,
    onAttach: (String?) -> Unit,
    onCheck: () -> Unit,
    onSplit: () -> Unit
) {
    if (info == null || (info.type == null && !info.needsTable && attached == null)) return
    var menu by remember { mutableStateOf(false) }
    fun gb(b: Long) = String.format(java.util.Locale.US, "%.1f GB", b / 1e9)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(t("Engram (n-gram table)"), style = MaterialTheme.typography.labelMedium)
                val line = when {
                    info.inside -> t("In the model: {0}, {1}", info.type ?: "?", gb(info.bytes)) +
                        (if (attached != null) " • " + t("the attached table is not used") else "")
                    attached != null -> File(attached).name
                    info.type != null -> t("Own part: {0}, {1}", info.type, gb(info.bytes))
                    else -> t("None attached: this model needs one")
                }
                Text(
                    line,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (info.needsTable && attached == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!info.inside) Box {
                com.bigmoe.onedge.ui.common.Tip("Attach an engram table file from the Models folder; it loads as the model's second part") {
                    OutlinedButton(onClick = { menu = true }) { Text(if (attached == null) t("Attach") else t("Change")) }
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (engrams.isEmpty()) DropdownMenuItem(text = { Text(t("No engram files in the Models folder")) }, onClick = { menu = false }, enabled = false)
                    engrams.forEach { e ->
                        DropdownMenuItem(text = { Text(e.name) }, onClick = { menu = false; onAttach(e.path) })
                    }
                    if (attached != null) DropdownMenuItem(text = { Text(t("Detach")) }, onClick = { menu = false; onAttach(null) })
                }
            }
        }
        if (info.inside) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.bigmoe.onedge.ui.common.Tip("Shows what splitting off the engram table would write; changes nothing") {
                OutlinedButton(onClick = onCheck) { Text(t("Check")) }
            }
            com.bigmoe.onedge.ui.common.Tip("Writes the model without its table (-noEngram.gguf) and the table (-engram-TYPE.gguf) next to it; the model itself stays") {
                OutlinedButton(onClick = onSplit) { Text(t("Split off")) }
            }
        }
        if (attached != null && isLoaded) {
            Text(t("Changes apply the next time this model loads."), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
