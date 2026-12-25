package com.bigmoe.onedge.ui.models

import com.bigmoe.onedge.core.ModelFile

/** One entry of the Models page: a model on the top level of the model folder, or a subfolder with its models. */
internal sealed interface ModelListEntry {
    data class Loose(val model: ModelFile) : ModelListEntry
    data class Folder(val name: String, val models: List<ModelFile>) : ModelListEntry
}

/**
 * The order of the Models page: what was used last is on top, and a folder counts as used when one of its models was,
 * so the folder of the last loaded model stands above every other folder and every loose model. What was never loaded
 * follows: loose models first, then folders by name. Inside a folder the order of [models] stays (last used first).
 * [auxFolders]: folders of drafters, projectors, LoRAs and engram tables; they are listed without a model, too.
 */
internal fun modelListEntries(
    models: List<ModelFile>,
    auxFolders: Collection<String>,
    folderOf: (ModelFile) -> String?
): List<ModelListEntry> {
    val byFolder = models.groupBy(folderOf)
    val loose = byFolder[null].orEmpty().map { ModelListEntry.Loose(it) }
    val folders = (byFolder.keys.filterNotNull() + auxFolders).distinct().sortedBy { it.lowercase() }
        .map { ModelListEntry.Folder(it, byFolder[it].orEmpty()) }
    // The sort is stable: entries that were never used keep the order they are put in here.
    return (loose + folders).sortedByDescending { entry ->
        when (entry) {
            is ModelListEntry.Loose -> entry.model.lastUsed
            is ModelListEntry.Folder -> entry.models.maxOfOrNull { it.lastUsed } ?: 0L
        }
    }
}
