package com.bigmoe.onedge.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bigmoe.onedge.core.DenseWeights
import com.bigmoe.onedge.core.DecisionPrefixCache
import com.bigmoe.onedge.core.SpecSource
import com.bigmoe.onedge.core.EngineController
import com.bigmoe.onedge.core.EngineState
import com.bigmoe.onedge.core.ModelManager
import com.bigmoe.onedge.data.local.datastore.EngineSettings
import com.bigmoe.onedge.data.local.datastore.EngineSettingsDataStore
import com.bigmoe.onedge.data.local.datastore.AppVisualStyle
import com.bigmoe.onedge.data.local.datastore.SystemPromptProfile
import com.bigmoe.onedge.data.local.datastore.WebSearchMode
import com.bigmoe.onedge.ui.theme.PalettePresets
import com.bigmoe.onedge.ui.theme.PaletteSpec
import com.bigmoe.onedge.ui.theme.PaletteStore
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

class SettingsViewModel(
    private val dataStore: EngineSettingsDataStore,
    private val engineController: EngineController,
    private val modelManager: ModelManager,
    private val apiServer: com.bigmoe.onedge.server.ApiServerController,
    private val workspaceSwitcher: com.bigmoe.onedge.core.WorkspaceSwitcher,
    /** (Termux installed, RUN_COMMAND permission granted); cheap, read when the Termux section is shown. */
    private val termuxStatus: () -> Pair<Boolean, Boolean> = { false to false },
    /** Runs a harmless command through run_shell and returns what the model would see. */
    private val termuxTest: suspend () -> String = { "Termux is not available in this build." },
    private val termuxInstall: suspend () -> String = { "Termux is not available in this build." }
) : ViewModel() {

    /** null until the first DataStore read finished, so the screen never seeds text fields with defaults. */
    val settingsState: StateFlow<EngineSettings?> = dataStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val engineState: StateFlow<EngineState> = engineController.state
    val npuPrefillAvailable: Boolean get() = engineController.capabilities.npuPrefill
    val npuPrefillStatus: String get() = engineController.npuPrefillStatus

    private fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    // ---- per-request (apply to the next message) ----
    fun addSystemPrompt() = launch {
        dataStore.editSystemPrompts { list ->
            list + SystemPromptProfile(SystemPromptProfile.newId(list), "Prompt ${list.size + 1}", "")
        }
    }
    fun updateSystemPrompt(id: String, name: String, prompt: String) = launch {
        dataStore.editSystemPrompts { list -> list.map { if (it.id == id) it.copy(name = name, prompt = prompt) else it } }
    }
    fun deleteSystemPrompt(id: String) = launch { dataStore.editSystemPrompts { list -> list.filterNot { it.id == id } } }
    fun setDefaultSystemPrompt(id: String) = launch { dataStore.updateDefaultSystemPromptId(id) }

    /** Switches the log recording on or off right now and remembers it for the next start. */
    fun updateLogCapture(v: Boolean) = launch {
        dataStore.updateLogCapture(v)
        val toFile = dataStore.settingsFlow.first().logToFile
        withContext(Dispatchers.IO) {
            runCatching {
                val bridge = com.bigmoe.onedge.core.EngineNativeBridge()
                if (v) com.bigmoe.onedge.core.LogFiles.startRecording(bridge, toFile)
                else com.bigmoe.onedge.core.LogFiles.stopRecording(bridge)
            }
        }
    }

    /** Log file on/off; while recording, restarts the recording so the change applies at once (the kept lines stay). */
    fun updateLogToFile(v: Boolean) = launch {
        dataStore.updateLogToFile(v)
        val recording = dataStore.settingsFlow.first().logCapture
        if (!recording) return@launch
        withContext(Dispatchers.IO) {
            runCatching {
                val bridge = com.bigmoe.onedge.core.EngineNativeBridge()
                com.bigmoe.onedge.core.LogFiles.stopRecording(bridge)
                com.bigmoe.onedge.core.LogFiles.startRecording(bridge, v)
            }
        }
    }
    fun updateThinkingEnabled(v: Boolean) = launch { dataStore.updateThinkingEnabled(v) }
    fun updateWebSearchEnabled(v: Boolean) = launch { dataStore.updateWebSearchEnabled(v) }
    fun updateWebSearchMode(v: WebSearchMode) = launch { dataStore.updateWebSearchMode(v) }
    fun updateWebSearchResults(v: Int) = launch { dataStore.updateWebSearchResults(v) }
    fun updateInteractiveUiEnabled(v: Boolean) = launch { dataStore.updateInteractiveUiEnabled(v) }
    fun updateImageSearchEnabled(v: Boolean) = launch { dataStore.updateImageSearchEnabled(v) }
    fun updateAutoImageSearchAfterWebSearch(v: Boolean) = launch { dataStore.updateAutoImageSearchAfterWebSearch(v) }
    fun updateBigBrotherEnabled(v: Boolean) = launch { dataStore.updateBigBrotherEnabled(v) }
    fun updateBigBrotherServerIds(v: List<String>) = launch { dataStore.updateBigBrotherServerIds(v) }
    fun updateBigBrotherAnswerChars(v: Int) = launch { dataStore.updateBigBrotherAnswerChars(v) }
    fun updateBigBrotherWhen(v: com.bigmoe.onedge.tools.BigBrotherWhen) = launch { dataStore.updateBigBrotherWhen(v) }
    fun updateBraveApiKey(v: String) = launch { dataStore.updateBraveApiKey(v.trim()) }
    fun updateSearxngUrl(v: String) = launch { dataStore.updateSearxngUrl(v.trim()) }
    fun updateToolsFilesEnabled(v: Boolean) = launch { dataStore.updateToolsFilesEnabled(v) }
    fun updateToolsCodeEnabled(v: Boolean) = launch { dataStore.updateToolsCodeEnabled(v) }
    fun updateToolsUtilitiesEnabled(v: Boolean) = launch { dataStore.updateToolsUtilitiesEnabled(v) }
    fun updateToolsHelpEnabled(v: Boolean) = launch { dataStore.updateToolsHelpEnabled(v) }
    fun updateToolsWikiEnabled(v: Boolean) = launch { dataStore.updateToolsWikiEnabled(v) }
    fun updateToolsAskUserEnabled(v: Boolean) = launch { dataStore.updateToolsAskUserEnabled(v) }
    fun updateToolsExternalEnabled(v: Boolean) = launch { dataStore.updateToolsExternalEnabled(v) }
    fun updateExternalToolsJson(v: String) = launch { dataStore.updateExternalToolsJson(v) }
    fun updateToolResultChars(v: Int) = launch { dataStore.updateToolResultChars(v) }
    fun updateThinkAfterTools(v: Boolean) = launch { dataStore.updateThinkAfterTools(v) }
    fun updateToolsTermuxEnabled(v: Boolean) = launch { dataStore.updateToolsTermuxEnabled(v) }
    fun updateAgentMaxSteps(v: Int) = launch { dataStore.updateAgentMaxSteps(v) }
    fun updateAgentApproval(v: com.bigmoe.onedge.data.local.datastore.AgentApproval) = launch { dataStore.updateAgentApproval(v) }
    fun updateToolCallGrammar(v: Boolean) = launch { dataStore.updateToolCallGrammar(v) }
    fun updateImageMaxDim(v: Int) = launch { dataStore.updateImageMaxDim(v) }
    fun updateVideoFrames(v: Int) = launch { dataStore.updateVideoFrames(v) }

    // ---- engine (apply after the model is reloaded) ----
    fun updateContextLength(v: Int) = launch { dataStore.updateContextLength(v) }
    fun updateThreadCount(v: Int) = launch { dataStore.updateThreadCount(v) }
    fun updateBatchThreadCount(v: Int) = launch { dataStore.updateBatchThreadCount(v) }
    fun updateBatchWidth(v: Int) = launch { dataStore.updateBatchWidth(v) }
    fun updateTemperature(v: Float) = launch { dataStore.updateTemperature(v) }
    fun updateTopP(v: Float) = launch { dataStore.updateTopP(v) }
    fun updateTopK(v: Int) = launch { dataStore.updateTopK(v) }
    fun applySamplingPreset(p: com.bigmoe.onedge.core.SamplingPreset) = launch { dataStore.applySamplingPreset(p) }
    fun updateMinP(v: Float) = launch { dataStore.updateMinP(v) }
    fun updateRepeatPenalty(v: Float) = launch { dataStore.updateRepeatPenalty(v) }
    fun updateRepeatLastN(v: Int) = launch { dataStore.updateRepeatLastN(v) }
    fun updateFrequencyPenalty(v: Float) = launch { dataStore.updateFrequencyPenalty(v) }
    fun updatePresencePenalty(v: Float) = launch { dataStore.updatePresencePenalty(v) }
    fun updateSeed(v: Int) = launch { dataStore.updateSeed(v) }
    fun updateCacheMb(v: Int) = launch { dataStore.updateCacheMb(v) }
    fun updateCacheGrow(v: Boolean) = launch { dataStore.updateCacheGrow(v) }
    fun updateCacheFloorMb(v: Int) = launch { dataStore.updateCacheFloorMb(v) }
    fun updateAutoCores(v: Boolean) = launch { dataStore.updateAutoCores(v) }
    fun updateAutoCoresMaxStatus(v: Int) = launch { dataStore.updateAutoCoresMaxStatus(v) }
    fun updateAutoCoresMin(v: Int) = launch { dataStore.updateAutoCoresMin(v) }
    fun updateCacheGrowStepMb(v: Int) = launch { dataStore.updateCacheGrowStepMb(v) }
    fun updateCacheGrowEverySec(v: Int) = launch { dataStore.updateCacheGrowEverySec(v) }
    fun updateCacheGrowHeadroomMb(v: Int) = launch { dataStore.updateCacheGrowHeadroomMb(v) }
    fun updateCacheShrinkMinMb(v: Int) = launch { dataStore.updateCacheShrinkMinMb(v) }
    fun updateCacheQuietSec(v: Int) = launch { dataStore.updateCacheQuietSec(v) }
    fun updateIoThreads(v: Int) = launch { dataStore.updateIoThreads(v) }
    fun updateODirect(v: Boolean) = launch { dataStore.updateODirect(v) }
    fun updateOverlap(v: Boolean) = launch { dataStore.updateOverlap(v) }
    fun updateIoTwoWave(v: Boolean) = launch { dataStore.updateIoTwoWave(v) }
    fun updateDenseWeights(v: DenseWeights) = launch { dataStore.updateDenseWeights(v) }
    fun updateRowStreamMb(v: Int) = launch { dataStore.updateRowStreamMb(v) }
    fun updateNExpertUsed(v: Int) = launch { dataStore.updateNExpertUsed(v) }
    fun updateDropColdPct(v: Int) = launch { dataStore.updateDropColdPct(v) }
    fun updateDropRenorm(v: Boolean) = launch { dataStore.updateDropRenorm(v) }
    fun updateDropInPrefill(v: Boolean) = launch { dataStore.updateDropInPrefill(v) }
    fun updateSubstitutePct(v: Int) = launch { dataStore.updateSubstitutePct(v) }
    fun updatePrefetchLayers(v: Int) = launch { dataStore.updatePrefetchLayers(v) }
    fun updateCacheDiscardPct(v: Int) = launch { dataStore.updateCacheDiscardPct(v) }
    fun updatePredictPrefetch(v: Boolean) = launch { dataStore.updatePredictPrefetch(v) }
    fun updatePredictSpecMax(v: Int) = launch { dataStore.updatePredictSpecMax(v) }
    fun updatePredictionProbe(v: Boolean) = launch { dataStore.updatePredictionProbe(v) }
    fun updateRouteAhead(v: Int) = launch { dataStore.updateRouteAhead(v) }
    fun updateRowStream(v: Boolean) = launch { dataStore.updateRowStream(v) }
    fun updateLoadAllExpertsForBenchmark(v: Boolean) = launch { dataStore.updateLoadAllExpertsForBenchmark(v) }
    fun updateReleaseMmap(v: Boolean) = launch { dataStore.updateReleaseMmap(v) }
    fun updateSpec(v: SpecSource) = launch { dataStore.updateSpec(v) }

    private val _backupMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** The result of the last settings export or import, for the screen. */
    val backupMessage: kotlinx.coroutines.flow.StateFlow<String?> = _backupMessage
    fun dismissBackupMessage() { _backupMessage.value = null }

    /** Writes all settings (without paths and API keys) to [uri]. */
    fun exportSettings(resolver: android.content.ContentResolver, uri: android.net.Uri) = launch {
        _backupMessage.value = try {
            val json = dataStore.exportJson()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                resolver.openOutputStream(uri, "wt")?.use { it.write(json.toByteArray()) } ?: error("cannot write")
            }
            "Settings exported."
        } catch (e: Throwable) {
            "Export failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Reads a settings file from [uri]; settings not in it stay as they are. */
    fun importSettings(resolver: android.content.ContentResolver, uri: android.net.Uri) = launch {
        _backupMessage.value = try {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                resolver.openInputStream(uri)?.use { input ->
                    val bytes = input.readBytes()
                    require(bytes.size <= 1_000_000) { "the file is too large" }
                    String(bytes, Charsets.UTF_8)
                } ?: error("cannot read")
            }
            val n = dataStore.importJson(text)
            "Imported $n settings. Engine settings take effect at the next model load."
        } catch (e: Throwable) {
            "Import failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    fun updateCpuMask(v: Long) = launch { dataStore.updateCpuMask(v) }
    fun updateCpuMaskPrefill(v: Long) = launch { dataStore.updateCpuMaskPrefill(v) }
    /** CPU cores Android lets the app use (bit i = cpu i), 0 when unknown. */
    val allowedCpus: Long get() = engineController.allowedCpus()
    fun updateDraftMax(v: Int) = launch { dataStore.updateDraftMax(v) }
    fun updateMtpPMinPct(v: Int) = launch { dataStore.updateMtpPMinPct(v) }
    fun updateSeparateMtpDraftEnabled(v: Boolean) = launch { dataStore.updateSeparateMtpDraftEnabled(v) }
    fun updateKvSnapshots(v: Boolean) = launch { dataStore.updateKvSnapshots(v) }
    fun updateAutoCompactEnabled(v: Boolean) = launch { dataStore.updateAutoCompactEnabled(v) }
    fun updateAutoCompactThresholdPct(v: Int) = launch { dataStore.updateAutoCompactThresholdPct(v) }
    fun updateNpuPrefill(v: Boolean) = launch { dataStore.updateNpuPrefill(v) }
    fun updateNpuLoaders(v: Int) = launch { dataStore.updateNpuLoaders(v) }
    fun updateNpuMinTokens(v: Int) = launch { dataStore.updateNpuMinTokens(v) }
    fun updateNpuRoutedPrefill(v: Boolean) = launch { dataStore.updateNpuRoutedPrefill(v) }
    fun updateNpuRoutedFullPct(v: Int) = launch { dataStore.updateNpuRoutedFullPct(v) }
    fun updateNgramMinMatch(v: Int) = launch { dataStore.updateNgramMinMatch(v) }
    fun updateNgramMaxMatch(v: Int) = launch { dataStore.updateNgramMaxMatch(v) }
    fun updateDecisionPrefixCache(v: DecisionPrefixCache) = launch { dataStore.updateDecisionPrefixCache(v) }
    fun updateForceCache(v: Boolean) = launch { dataStore.updateForceCache(v) }

    // ---- local API server ----
    fun setServerEnabled(v: Boolean) = launch { apiServer.setEnabled(v) }
    fun updateServerPort(v: Int) = launch { dataStore.updateServerPort(v) }
    fun regenerateServerKey() = launch { apiServer.regenerateKey() }
    fun updateServerRequireKey(v: Boolean) = launch { dataStore.updateServerRequireKey(v) }
    fun updateServerBindAll(v: Boolean) = launch { dataStore.updateServerBindAll(v) }
    fun updateServerForceSettings(v: Boolean) = launch { dataStore.updateServerForceSettings(v) }
    fun updateServerQueueTimeoutSec(v: Int) = launch { dataStore.updateServerQueueTimeoutSec(v) }

    // ---- workspace location (private or shared folder) ----
    val workspaceState: StateFlow<com.bigmoe.onedge.core.WorkspaceSwitcher.State> = workspaceSwitcher.state
    fun refreshWorkspace() = workspaceSwitcher.refresh()
    fun setSharedWorkspace(v: Boolean) = workspaceSwitcher.requestShared(v)
    fun showWorkspaceMessage(text: String) = workspaceSwitcher.showMessage(text)

    // ---- Termux ----
    fun termuxInstalledAndPermitted(): Pair<Boolean, Boolean> = termuxStatus()
    private val _termuxTestResult = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val termuxTestResult: StateFlow<String?> = _termuxTestResult
    fun installAgentTools() = launch {
        _termuxTestResult.value = "Installing… (a few minutes; Termux shows it in its notification)"
        _termuxTestResult.value = try { termuxInstall() } catch (e: Exception) { "Error: ${e.message ?: e.javaClass.simpleName}" }
    }

    fun testTermux() = launch {
        _termuxTestResult.value = "Running…"
        _termuxTestResult.value = try { termuxTest() } catch (e: Exception) { "Error: ${e.message ?: e.javaClass.simpleName}" }
    }

    // ---- appearance ----
    fun selectTheme(id: String) = launch { dataStore.updateThemeId(id) }
    fun updateVisualStyle(style: AppVisualStyle) = launch { dataStore.updateVisualStyle(style) }

    /** Saves (insert or replace) a custom palette and selects it. */
    fun saveCustomPalette(palette: PaletteSpec) = launch {
        val current = PaletteStore.parse(dataStore.settingsFlow.first().customPalettesJson)
        dataStore.updateCustomPalettesJson(PaletteStore.serialize(PaletteStore.upsert(current, palette)))
        dataStore.updateThemeId(palette.id)
    }

    fun deleteCustomPalette(id: String) = launch {
        val s = dataStore.settingsFlow.first()
        val remaining = PaletteStore.parse(s.customPalettesJson).filter { it.id != id }
        dataStore.updateCustomPalettesJson(PaletteStore.serialize(remaining))
        if (s.themeId == id) dataStore.updateThemeId(PalettePresets.DEFAULT_LIGHT_ID)
    }

    /** Reloads the current model so the engine settings above take effect. */
    fun reloadModel() = launch {
        val ready = engineController.state.value as? EngineState.Ready ?: return@launch
        val s = dataStore.settingsFlow.first()
        val draftPath = modelManager.draftForModel(ready.info.path) // used only when the model's mode is MTP
        engineController.loadModel(ready.info.path, s.toLoadConfig(), ready.info.mmprojPath, draftPath)
    }
}
