package com.bigmoe.onedge.ui

import com.bigmoe.onedge.core.ModelFile
import com.bigmoe.onedge.ui.models.ModelListEntry
import com.bigmoe.onedge.ui.models.modelListEntries
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelListOrderTest {
    private fun model(path: String, lastUsed: Long = 0L) = ModelFile(path, path.substringAfterLast('/'), 1L, false, null, lastUsed)
    private fun folderOf(m: ModelFile) = m.path.substringBeforeLast('/', "").ifEmpty { null }

    /** [models] as ModelManager lists them: last used first, then by name. */
    private fun order(models: List<ModelFile>, aux: List<String> = emptyList()): List<String> {
        val listed = models.sortedWith(compareByDescending<ModelFile> { it.lastUsed }.thenBy { it.name.lowercase() })
        return modelListEntries(listed, aux, ::folderOf).map {
            when (it) {
                is ModelListEntry.Loose -> it.model.name
                is ModelListEntry.Folder -> "[" + it.name + "] " + it.models.joinToString(" ") { m -> m.name }
            }
        }
    }

    @Test
    fun theFolderOfTheLastUsedModelIsOnTop() {
        val models = listOf(
            model("loose.gguf", 20), model("Gemma4/g.gguf", 10),
            model("Qwen4-35B/q4_0.gguf", 5), model("Qwen4-35B/iq4_xs.gguf", 30)
        )
        assertEquals(listOf("[Qwen4-35B] iq4_xs.gguf q4_0.gguf", "loose.gguf", "[Gemma4] g.gguf"), order(models))
    }

    @Test
    fun neverUsedOnesFollowLooseFirstThenFoldersByName() {
        val models = listOf(model("z.gguf"), model("Zeta/a.gguf"), model("alpha/b.gguf"), model("Used/c.gguf", 1), model("b.gguf"))
        assertEquals(
            listOf("[Used] c.gguf", "b.gguf", "z.gguf", "[alpha] b.gguf", "[Mtp] ", "[Zeta] a.gguf"),
            order(models, aux = listOf("Mtp", "alpha", "Mtp"))
        )
    }
}
