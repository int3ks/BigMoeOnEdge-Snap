package com.bigmoe.onedge.di

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.bigmoe.onedge.ui.chat.ChatViewModel
import com.bigmoe.onedge.ui.files.FileViewModel
import com.bigmoe.onedge.ui.history.HistoryViewModel
import com.bigmoe.onedge.ui.models.ModelViewModel
import com.bigmoe.onedge.ui.settings.DeviceTuneViewModel
import com.bigmoe.onedge.ui.settings.SettingsViewModel

class AppViewModelFactory(
    private val container: AppContainer
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(ChatViewModel::class.java) -> ChatViewModel(
                repository = container.chatRepository,
                settingsDataStore = container.settingsDataStore,
                engineController = container.engineController,
                toolManager = container.toolManager,
                artifactRepository = container.artifactRepository,
                attachmentManager = container.attachmentManager,
                workspace = container.workspace,
                composerStore = container.chatComposerDataStore,
                generationManager = container.generationManager
            ) as T
            modelClass.isAssignableFrom(HistoryViewModel::class.java) ->
                HistoryViewModel(repository = container.chatRepository, composerStore = container.chatComposerDataStore, generationManager = container.generationManager) as T
            modelClass.isAssignableFrom(SettingsViewModel::class.java) -> SettingsViewModel(
                dataStore = container.settingsDataStore,
                engineController = container.engineController,
                modelManager = container.modelManager,
                apiServer = container.apiServerController,
                workspaceSwitcher = container.workspaceSwitcher,
                termuxStatus = { container.termuxBridge.isInstalled() to container.termuxBridge.hasPermission() },
                termuxInstall = {
                    // Settings → Agent → Termux → Install agent tools: the same one-line install as the copy line,
                    // run by the app through Termux (a few minutes on the first run).
                    val tool = container.toolManager.getTool("run_shell")
                    if (tool == null) "run_shell is not registered." else try {
                        val out = tool.execute(
                            org.json.JSONObject()
                                .put("command", com.bigmoe.onedge.ui.settings.AGENT_TOOLS_COMMAND)
                                .put("timeout_seconds", com.bigmoe.onedge.tools.RunShellTool.MAX_TIMEOUT_S)
                        )
                        val root = container.workspace.rootDir.takeIf { container.workspaceLocation.isShared(it) }
                        val env = if (root != null) (tool as? com.bigmoe.onedge.tools.RunShellTool)?.refreshEnvironment(root, force = true) else null
                        val tail = out.lines().takeLast(12).joinToString("\n")
                        if (env != null) "$tail\n\nThe agent is told: $env" else tail
                    } catch (e: com.bigmoe.onedge.tools.ToolInputException) {
                        "Error: ${e.message}"
                    }
                },
                termuxTest = {
                    val tool = container.toolManager.getTool("run_shell")
                    if (tool == null) "run_shell is not registered." else try {
                        // Also counts the packages with an update waiting: a half-done upgrade breaks curl and pkg.
                        val out = tool.execute(
                            org.json.JSONObject()
                                .put("command", "echo \"Termux answers from: \$(pwd)\"; uname -m; command -v python >/dev/null && python --version || echo 'Python is not installed yet'; " +
                                    "echo \"Packages with an update waiting: \$(apt list --upgradable 2>/dev/null | grep -c upgradable)\"")
                                .put("timeout_seconds", 60)
                        )
                        val waiting = Regex("Packages with an update waiting: (\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val app = container.termuxBridge.termuxVersion()
                        val notes = buildList {
                            if (app != null) add("Termux app $app" + if (isOlderThan(app, "0.118.0")) ": outdated, install the current one from F-Droid or GitHub (not Google Play)." else ".")
                            if (waiting > 0 || out.contains("CANNOT LINK EXECUTABLE")) add("Termux's packages are out of date ($waiting waiting): tap \"Install agent tools\", it updates them first.")
                        }
                        // Also refreshes what the agent is told about Termux (system prompt).
                        val root = container.workspace.rootDir.takeIf { container.workspaceLocation.isShared(it) }
                        val env = if (root != null) (tool as? com.bigmoe.onedge.tools.RunShellTool)?.refreshEnvironment(root, force = true) else null
                        val shown = if (notes.isEmpty()) out else out + "\n\n" + notes.joinToString("\n")
                        if (env != null) "$shown\n\nThe agent is told: $env" else shown
                    } catch (e: com.bigmoe.onedge.tools.ToolInputException) {
                        "Error: ${e.message}"
                    }
                }
            ) as T
            modelClass.isAssignableFrom(DeviceTuneViewModel::class.java) -> DeviceTuneViewModel(
                dataStore = container.settingsDataStore,
                engineController = container.engineController,
                modelManager = container.modelManager,
                store = container.deviceTuneStore,
                availRamMb = { container.availRamMb() }
            ) as T
            modelClass.isAssignableFrom(ModelViewModel::class.java) -> ModelViewModel(
                modelManager = container.modelManager,
                engineController = container.engineController,
                settingsDataStore = container.settingsDataStore,
                totalRamBytes = { container.totalRamBytes() },
                modelArchive = container.modelArchive,
                storageReport = container.appStorageReport
            ) as T
            modelClass.isAssignableFrom(FileViewModel::class.java) -> FileViewModel(
                workspace = container.workspace,
                artifactRepository = container.artifactRepository,
                javaScriptRunner = container.javaScriptRunner
            ) as T
            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}


/** True when version [v] ("0.118.3", "0.119.0-beta.1") is lower than [min], compared number by number. */
private fun isOlderThan(v: String, min: String): Boolean {
    val a = Regex("\\d+").findAll(v).map { it.value.toInt() }.toList()
    val b = Regex("\\d+").findAll(min).map { it.value.toInt() }.toList()
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x < y
    }
    return false
}
