package com.bigmoe.onedge.ui.models

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.bigmoe.onedge.core.t
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalContext
import java.io.File
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.core.EngineState
import com.bigmoe.onedge.core.ModelFile
import com.bigmoe.onedge.core.ModelManager
import com.bigmoe.onedge.data.local.datastore.EngineSettings
import com.bigmoe.onedge.data.local.datastore.loadConfigDiffers

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelScreen(
    viewModel: ModelViewModel,
    modifier: Modifier = Modifier
) {
    val ui by viewModel.uiState.collectAsState()
    val engine by viewModel.engineState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val context = LocalContext.current
    var sharedPathAccessGranted by remember { mutableStateOf(hasSharedPathAccess(context)) }
    var showAdvancedPath by remember { mutableStateOf(false) }
    var targetIncompleteImportId by remember { mutableStateOf<String?>(null) }
    // The model whose "Delete…" asks for confirmation (with whether a copy is in the archive).
    var deleteAsk by remember { mutableStateOf<Pair<com.bigmoe.onedge.core.ModelFile, Boolean>?>(null) }
    // Folded state of the model folder's subfolders (null = open only while it holds the loaded model).
    val expandedFolders = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    var targetMtpModelPath by remember { mutableStateOf<String?>(null) }
    var targetLoraModelPath by remember { mutableStateOf<String?>(null) }
    var targetMmprojModelPath by remember { mutableStateOf<String?>(null) }

    // MANAGE_EXTERNAL_STORAGE is a special Settings grant, not a normal runtime prompt.
    // When the user returns, retry registration automatically so the path is not copied.
    val allFilesAccessLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        sharedPathAccessGranted = hasSharedPathAccess(context)
        if (sharedPathAccessGranted) {
            viewModel.registerExistingPath()
        } else {
            viewModel.showMessage("Storage access was not enabled. Try Add GGUF from storage again after granting access, or use Import GGUF file(s) (copy).")
        }
    }
    val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        sharedPathAccessGranted = granted
        if (granted) viewModel.registerExistingPath()
        else viewModel.showMessage("Storage permission was not granted. Use Import GGUF file(s) (copy), or grant access and try Add GGUF from storage again.")
    }

    // Default path: select a GGUF in Android's picker and register its real shared-storage path.
    // This avoids making a second multi-GB copy. The native engine needs a filesystem path, not content://.
    val noCopyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val path = resolveSharedStorageDocumentPath(context, uri)
            if (path == null) {
                viewModel.showMessage(
                    "This picker location does not expose a direct filesystem path. Browse to Internal storage in the picker, " +
                        "select the .gguf there, or use Import & copy for cloud/provider files."
                )
            } else if (!path.endsWith(".gguf", ignoreCase = true)) {
                viewModel.showMessage("Choose a .gguf file (model, MTP draft, or mmproj). No file was copied.")
            } else {
                viewModel.setExistingPathInput(path)
                if (!isSharedAbsolutePath(path) || sharedPathAccessGranted) {
                    viewModel.registerExistingPath()
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val appSettings = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    try {
                        allFilesAccessLauncher.launch(appSettings)
                    } catch (_: Exception) {
                        allFilesAccessLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    legacyStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                } else {
                    viewModel.registerExistingPath()
                }
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val targetId = targetIncompleteImportId
        targetIncompleteImportId = null
        if (uris.isNotEmpty()) viewModel.importModels(context.contentResolver, uris, targetId)
    }

    // A sidecar is chosen independently from ordinary models. Copy it privately so the native loader
    // receives a stable filesystem path even when the original lives behind a SAF/cloud provider URI.
    val mtpPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val modelPath = targetMtpModelPath
        targetMtpModelPath = null
        if (uri != null && modelPath != null) {
            viewModel.importAndAttachDraft(context.contentResolver, uri, modelPath)
        }
    }
    val mmprojPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val modelPath = targetMmprojModelPath
        targetMmprojModelPath = null
        if (uri != null && modelPath != null) {
            viewModel.importAndAttachMmproj(context.contentResolver, uri, modelPath)
        }
    }
    // Same for a LoRA adapter: copied into app storage, checked by its GGUF header, attached to the model.
    val loraPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val modelPath = targetLoraModelPath
        targetLoraModelPath = null
        if (uri != null && modelPath != null) {
            viewModel.importAndAttachLora(context.contentResolver, uri, modelPath)
        }
    }

    // Model folder: pick a folder in Android's picker; its real path is stored and every GGUF in it is listed.
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val path = runCatching { pathForExternalStorageDocumentId(context, DocumentsContract.getTreeDocumentId(uri)) }.getOrNull()
            if (path == null) viewModel.showMessage("This location has no direct file path. Pick a folder on Internal storage or an SD card.")
            else viewModel.setModelFolder(path)
        }
    }
    // A new archive source (USB stick, SSD, SD card): the folder picker gives the folder, a dialog asks for a name.
    var addSource by remember { mutableStateOf<Pair<String, String>?>(null) } // name to path
    val archiveFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val path = runCatching { pathForExternalStorageDocumentId(context, DocumentsContract.getTreeDocumentId(uri)) }.getOrNull()
            if (path == null) viewModel.showMessage("This location has no direct file path. Pick a folder on the USB drive, SSD or SD card itself.")
            else addSource = java.io.File(path).let { f -> (f.parentFile?.name?.let { "$it/" }.orEmpty() + f.name) } to path
        }
    }
    val folderAccessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        sharedPathAccessGranted = hasSharedPathAccess(context)
        viewModel.refresh()
    }
    // New files in the model folder show up whenever the page is opened.
    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text("MODELS", style = MaterialTheme.typography.headlineMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold)
                },
                actions = { com.bigmoe.onedge.ui.navigation.MainNavButtons(com.bigmoe.onedge.ui.navigation.TopTab.MODELS) }
            )
        },
        modifier = modifier
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                // The loaded model's own settings (Models page) changed since it was loaded: KV cache, LoRA, projector,
                // drafter (only while Guess ahead is MTP). Compared with what the load asked for, so a fallback the
                // engine had to take does not keep asking for a reload.
                val loadedInfo = (engine as? EngineState.Ready)?.info
                val addOnsChanged = loadedInfo?.let { info -> addOnsChangedFor(info, ui, settings) } == true
                // Loading, loaded and failed are shown in the model's own card below. This card is only for a state
                // no card in the list belongs to (a model whose file is no longer listed, a failure without a path).
                val enginePath = engineModelPath(engine)
                val listed = enginePath != null && ui.models.any { it.path == enginePath && !ModelManager.isProjectorName(it.name) }
                if (engine !is EngineState.Unloaded && !listed) {
                    StatusCard(
                        engine, settings, addOnsChanged, onUnload = viewModel::unload, onReload = viewModel::reloadCurrent,
                        onCancelLoad = viewModel::cancelLoad
                    )
                }
            }

            item(key = "model_folder") {
                ModelFolderCard(
                    folder = ui.modelFolder,
                    files = ui.modelFolderFiles,
                    readable = ui.modelFolderReadable,
                    needsAccess = ui.modelFolder?.let { isSharedAbsolutePath(it) } == true && !sharedPathAccessGranted,
                    onChoose = { folderPicker.launch(null) },
                    onOff = { viewModel.setModelFolder(null) },
                    onDefault = viewModel::resetModelFolder,
                    onRefresh = viewModel::refresh,
                    addFiles = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Add a single file (model, MTP drafter or mmproj)", style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                            Text(
                                "A GGUF outside the model folder is added in place: it stays where it is and nothing is copied. " +
                                    "A storage-access permission may be requested the first time.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = { noCopyPicker.launch(arrayOf("*/*")) },
                                enabled = ui.importProgress == null,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Add GGUF from storage") }
                            OutlinedButton(
                                onClick = { picker.launch(arrayOf("*/*")) },
                                enabled = ui.importProgress == null,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Import GGUF file(s) into the model folder") }
                            Text(
                                "Copies into the model folder; a file from Downloads is then removed there (moved). " +
                                    "The way for cloud or other provider files that have no direct path.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = { showAdvancedPath = !showAdvancedPath }) {
                                Text(if (showAdvancedPath) "Hide advanced path entry" else "Advanced: enter a path manually")
                            }
                            if (showAdvancedPath) {
                                Text(
                                    "Use this only if the picker cannot expose the original filesystem path. Split GGUFs must be registered from the first shard.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                                OutlinedTextField(
                                    value = ui.existingPathInput,
                                    onValueChange = viewModel::setExistingPathInput,
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text("Existing GGUF path (no copy)") },
                                    placeholder = { Text("/storage/emulated/0/Download/model-00001-of-00012.gguf") },
                                    singleLine = true
                                )
                                val needsSharedStoragePermission = isSharedAbsolutePath(ui.existingPathInput) && !sharedPathAccessGranted
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        if (!isSharedAbsolutePath(ui.existingPathInput) || sharedPathAccessGranted) {
                                            viewModel.registerExistingPath()
                                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                            val appSettings = Intent(
                                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                Uri.parse("package:${context.packageName}")
                                            )
                                            try {
                                                allFilesAccessLauncher.launch(appSettings)
                                            } catch (_: Exception) {
                                                allFilesAccessLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                            }
                                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                            legacyStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                                        } else {
                                            viewModel.registerExistingPath()
                                        }
                                    }) {
                                        Text(if (needsSharedStoragePermission) "Grant path access" else "Register path")
                                    }
                                    OutlinedButton(onClick = viewModel::refresh) { Text("Refresh") }
                                }
                                if (needsSharedStoragePermission) {
                                    Text(
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                                            "Android requires Allow access to manage all files for direct paths. Registration retries when you return."
                                        else
                                            "Allow file read access when Android asks. The file is not copied.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                            val progress = ui.importProgress
                            if (progress != null) {
                                if (progress.totalBytes > 0) {
                                    LinearProgressIndicator(
                                        progress = { (progress.copiedBytes.toFloat() / progress.totalBytes).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text(
                                        "${ModelManager.formatBytes(progress.copiedBytes)} / ${ModelManager.formatBytes(progress.totalBytes)}",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                } else {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    Text(ModelManager.formatBytes(progress.copiedBytes), style = MaterialTheme.typography.labelSmall)
                                }
                                OutlinedButton(onClick = viewModel::cancelImport) { Text("Cancel import") }
                            }
                        }
                    },
                    onGrantAccess = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            try {
                                folderAccessLauncher.launch(
                                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                                )
                            } catch (_: Exception) {
                                folderAccessLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                            }
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            legacyStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                        }
                    }
                )
            }

            ui.message?.let { msg ->
                item {
                    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(msg, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = viewModel::dismissMessage) { Text("OK") }
                        }
                    }
                }
            }

            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Load the last model on app start", modifier = Modifier.weight(1f))
                    Switch(checked = settings.autoLoadLastModel, onCheckedChange = viewModel::setAutoLoad)
                }
            }


            val projectors = ui.models.filter { ModelManager.isProjectorName(it.name) }
            val folderRoot = ui.modelFolder?.let { runCatching { java.io.File(it).canonicalPath }.getOrDefault(it) }
            fun subfolderOf(path: String) = subfolderOfIn(folderRoot, path)
            fun sameFolder(a: String, b: String) = subfolderOf(a) == subfolderOf(b)
            if (ui.incompleteImports.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Incomplete split models", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                        Text("These imports are saved privately and survive app restarts. They cannot be loaded until every shard passes validation.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(ui.incompleteImports, key = { "incomplete:${it.id}" }) { pending ->
                    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(pending.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                            Text("${pending.presentShardIndices.size}/${pending.expectedShardCount} shards imported • ${ModelManager.formatBytes(pending.totalSizeBytes)}", style = MaterialTheme.typography.bodySmall)
                            Text("Missing shard indices: " + pending.missingShardIndices.joinToString { it.toString().padStart(5, '0') }.ifBlank { "none" }, style = MaterialTheme.typography.bodySmall)
                            Text("Status: ${pending.status}", style = MaterialTheme.typography.labelMedium, color = if (pending.validationMessage != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
                            pending.validationMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        targetIncompleteImportId = pending.id
                                        picker.launch(arrayOf("*/*"))
                                    },
                                    enabled = ui.importProgress == null && pending.missingShardIndices.isNotEmpty() && pending.status != "Validation failed",
                                    modifier = Modifier.weight(1f)
                                ) { Text("Add missing files") }
                                OutlinedButton(
                                    onClick = { viewModel.removeIncompleteImport(pending.id) },
                                    enabled = ui.importProgress == null
                                ) { Text("Remove") }
                            }
                        }
                    }
                }
            }
            item(key = "remote_servers") { RemoteServersCard(viewModel) }
            item(key = "model_archive") {
                ModelArchiveCard(
                    ui = ui,
                    onAddFolder = { archiveFolderPicker.launch(null) },
                    onAddSuggestion = { addSource = it.name to it.path },
                    onRemoveSource = viewModel::removeArchiveSource,
                    onEject = { path ->
                        // A model read in place from this drive keeps files open on it: unload first.
                        if (engineModelPath(engine)?.startsWith(path.trimEnd('/') + "/") == true) viewModel.unload()
                        openVolumeSettings(context, path)
                    },
                    onRefresh = viewModel::refresh,
                    onFetch = viewModel::fetchFromArchive,
                    onUseInPlace = viewModel::useArchiveModelInPlace,
                    onCancel = viewModel::cancelImport,
                    onDownloadToModels = viewModel::moveDownloadToModels,
                    onDownloadToArchive = viewModel::moveDownloadToArchive
                )
            }

            item(key = "models_header") { SectionHeader("Models", null) }
            if (ui.models.isEmpty() && ui.incompleteImports.isEmpty()) {
                item { Text("No models yet.", color = MaterialTheme.colorScheme.secondary) }
            }
            // Subfolders of the model folder (one per model family, say) get a card of their own that folds; a model in
            // one offers only the drafters, projectors, LoRAs and engram tables of the same folder.
            val listedModels = ui.models.filterNot { ModelManager.isProjectorName(it.name) }
            val modelCard: @Composable (ModelFile) -> Unit = { model ->
                val loadedInfo = (engine as? EngineState.Ready)?.info?.takeIf { it.path == model.path }
                val addOnsChanged = loadedInfo?.let { info -> addOnsChangedFor(info, ui, settings) } == true
                ModelRow(
                    place = modelPlace(model, ui),
                    model = model,
                    isLoaded = loadedInfo != null,
                    busy = engine is EngineState.Loading,
                    engine = engine.takeIf { engineModelPath(it) == model.path },
                    addOnsChanged = addOnsChanged,
                    onUnload = viewModel::unload,
                    onReload = viewModel::reloadCurrent,
                    onCancelLoad = viewModel::cancelLoad,
                    onLoad = { viewModel.requestLoad(model.path) },
                    onDelete = { viewModel.delete(model.path) },
                    drafts = ui.drafts.filter { sameFolder(it.path, model.path) },
                    attachedDraftPath = ui.modelDrafts[model.path],
                    onAttachDraft = { viewModel.attachDraft(model.path, it) },
                    onPickDraft = {
                        targetMtpModelPath = model.path
                        mtpPicker.launch(arrayOf("application/octet-stream", "*/*"))
                    },
                    onCheckMtp = { viewModel.checkMtp(model.path) },
                    engrams = ui.engrams.filter { sameFolder(it.path, model.path) },
                    attachedEngram = ui.modelEngrams[model.path],
                    onAttachEngram = { viewModel.attachEngram(model.path, it) },
                    onCheckEngram = { viewModel.checkEngram(model.path) },
                    onSplitEngram = { viewModel.splitEngram(model.path) },
                    onRemoveMtp = { viewModel.removeMtp(model.path) },
                    onRename = { viewModel.rename(model.path, it) },
                    loras = ui.loras.filter { sameFolder(it.path, model.path) },
                    attachedLora = ui.modelLoras[model.path],
                    onAttachLora = { viewModel.attachLora(model.path, it) },
                    onPickLora = {
                        targetLoraModelPath = model.path
                        loraPicker.launch(arrayOf("application/octet-stream", "*/*"))
                    },
                    onLoraScale = { viewModel.setLoraScale(model.path, it) },
                    projectors = projectors.filter { sameFolder(it.path, model.path) },
                    attachedMmproj = ui.modelMmprojs[model.path],
                    onAttachMmproj = { viewModel.attachMmproj(model.path, it) },
                    onPickMmproj = {
                        targetMmprojModelPath = model.path
                        mmprojPicker.launch(arrayOf("application/octet-stream", "*/*"))
                    },
                    spec = ui.modelSpecs[model.path],
                    loadedSpec = loadedInfo?.let { it.requested.config?.spec ?: it.config.spec },
                    onSpec = { viewModel.setSpecForModel(model.path, it) },
                    samplingPreset = ui.modelSamplingPresets[model.path],
                    onSamplingPreset = { viewModel.setSamplingPresetForModel(model.path, it) },
                    kvType = ui.modelKvTypes[model.path] ?: ModelManager.DEFAULT_KV_CACHE_TYPE,
                    loadedKvType = (engine as? EngineState.Ready)?.info?.takeIf { it.path == model.path }?.config?.kvCacheType,
                    onKvType = { viewModel.setKvCacheType(model.path, it) },
                    nCtx = ui.modelMemoryOptions[model.path]?.nCtx,
                    loadedNCtx = loadedInfo?.nCtx,
                    onContext = { viewModel.setContextForModel(model.path, it) },
                    memoryOptions = ui.modelMemoryOptions[model.path] ?: com.bigmoe.onedge.core.ModelMemoryOptions(),
                    settings = settings,
                    memory = { kv ->
                        androidx.compose.runtime.LaunchedEffect(model.path) { viewModel.ensureEstimate(model.path) }
                        val memoryNow by com.bigmoe.onedge.core.MemoryWatch.now.collectAsState()
                        val memoryRecords by com.bigmoe.onedge.core.MemoryWatch.records.collectAsState()
                        MemorySection(
                            options = ui.modelMemoryOptions[model.path] ?: com.bigmoe.onedge.core.ModelMemoryOptions(),
                            settings = settings,
                            estimate = ui.modelEstimates[model.path],
                            record = memoryRecords[model.path],
                            now = memoryNow,
                            deviceRamBytes = viewModel.deviceRamBytes,
                            npuAvailable = viewModel.npuAvailable,
                            onNpu = { viewModel.setNpuForModel(model.path, it) },
                            onCacheMb = { viewModel.setCacheMbForModel(model.path, it) },
                            onDiscardPct = { viewModel.setDiscardPctForModel(model.path, it) },
                            leading = kv,
                            projectorBytes = ui.modelMmprojs[model.path]?.let { p -> projectors.firstOrNull { it.path == p }?.sizeBytes ?: java.io.File(p).length() }
                        )
                    },
                    archiveNote = {
                        // A local copy of an archive model (app storage or model folder) can go without losing its
                        // settings; any other model of the model folder can move out to the archive.
                        val inModelFolder = !model.inAppStorage && ui.modelFolder?.let { model.path.startsWith("$it/") } == true
                        val place = com.bigmoe.onedge.core.FetchTarget.MODEL_FOLDER
                        val entry = ui.archiveEntries.firstOrNull { it.name == model.name && place in it.copies }
                        val isCopy = (model.inAppStorage || inModelFolder) && entry != null
                        if (isCopy && entry != null) {
                            // Only a connected source proves the archive still has it; otherwise it is what the index remembers.
                            Text(
                                if (entry.reachable) "Also in the archive (${entry.sources.joinToString()})."
                                else "Listed in the archive index (${entry.sources.joinToString()}), not verified: the source is not connected.",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (entry.reachable) androidx.compose.ui.graphics.Color.Unspecified else MaterialTheme.colorScheme.error
                            )
                        }
                    },
                    actions = { FileButtons(model, ui, viewModel) { deleteAsk = it } }
                )
                        }
            val auxAll = ui.drafts + ui.loras + projectors + ui.engrams
            modelListEntries(listedModels, auxAll.mapNotNull { subfolderOf(it.path) }) { subfolderOf(it.path) }.forEach { entry ->
                when (entry) {
                    is ModelListEntry.Loose -> item(key = entry.model.path) { modelCard(entry.model) }
                    is ModelListEntry.Folder -> {
                        val folder = entry.name
                        val folderAux = auxAll.filter { subfolderOf(it.path) == folder }.distinctBy { it.path }
                        val open = expandedFolders[folder] ?: entry.models.any { m -> engineModelPath(engine) == m.path }
                        item(key = "folder:$folder") {
                            FolderHeader(folder, entry.models.size, folderAux.size, open) { expandedFolders[folder] = !open }
                        }
                        if (open) {
                            items(entry.models, key = { it.path }) { model -> modelCard(model) }
                            items(folderAux, key = { "aux:${it.path}" }) { f -> AuxFileCard(f) { FileButtons(f, ui, viewModel) { deleteAsk = it } } }
                        }
                    }
                }
            }
            // Auxiliary files below the models, each kind in its own list: attach them to a model in its card above.
            if (ui.drafts.isNotEmpty()) {
                item(key = "drafts_header") { SectionHeader("MTP drafters", "Attach one to a model above; used when Guess ahead is MTP.") }
                items(ui.drafts.filter { subfolderOf(it.path) == null }, key = { "draft:${it.path}" }) { f -> AuxFileCard(f) { FileButtons(f, ui, viewModel) { deleteAsk = it } } }
            }
            if (ui.loras.isNotEmpty()) {
                item(key = "loras_header") { SectionHeader("LoRA adapters", "Attach one to a model above; applied when that model loads.") }
                items(ui.loras.filter { subfolderOf(it.path) == null }, key = { "lora:${it.path}" }) { f -> AuxFileCard(f) { FileButtons(f, ui, viewModel) { deleteAsk = it } } }
            }
            if (projectors.isNotEmpty()) {
                item(key = "mmproj_header") { SectionHeader("Vision projectors (mmproj)", "Attach one to a model above; it loads together with that model.") }
                items(projectors.filter { subfolderOf(it.path) == null }, key = { "mmproj:${it.path}" }) { f -> AuxFileCard(f) { FileButtons(f, ui, viewModel) { deleteAsk = it } } }
            }
            val rootEngrams = ui.engrams.filter { subfolderOf(it.path) == null }
            if (rootEngrams.isNotEmpty()) {
                item(key = "engrams_header") { SectionHeader(t("Engram tables"), t("Attach one to a model above; it loads as that model's second part.")) }
                items(rootEngrams, key = { "engram:${it.path}" }) { f -> AuxFileCard(f) { FileButtons(f, ui, viewModel) { deleteAsk = it } } }
            }
            item(key = "app_storage") {
                AppStorageCard(
                    items = ui.appStorage,
                    scanning = ui.appStorageScanning,
                    onScan = viewModel::scanAppStorage,
                    onDelete = viewModel::deleteStorageItem
                )
            }
            item(key = "bottom_spacer") { androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp)) }
        }
    }

    ui.pendingLoad?.let { pending -> PendingLoadDialog(viewModel, pending) }
    val mtpStrip by viewModel.mtpStrip.collectAsState()
    mtpStrip?.let { MtpStripDialog(it, viewModel) }
    val engramSplit by viewModel.engramSplit.collectAsState()
    engramSplit?.let { EngramSplitDialog(it, viewModel) }
    addSource?.let { (initialName, path) ->
        var name by remember(path) { mutableStateOf(initialName) }
        AlertDialog(
            onDismissRequest = { addSource = null },
            title = { Text("Add archive source") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(path, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                }
            },
            confirmButton = { TextButton(onClick = { viewModel.addArchiveSource(name, path); addSource = null }) { Text("Add") } },
            dismissButton = { TextButton(onClick = { addSource = null }) { Text("Cancel") } }
        )
    }
    deleteAsk?.let { (m, inArchive) ->
        AlertDialog(
            onDismissRequest = { deleteAsk = null },
            title = { Text("Delete ${m.displayName}?") },
            text = {
                Text(
                    "The model file (all its parts, ${com.bigmoe.onedge.core.ModelManager.formatBytes(m.sizeBytes)}) is deleted from " +
                        "${java.io.File(m.path).parent}. If it is loaded it is unloaded first. Its settings are kept.\n\n" +
                        if (inArchive) "A copy is in the archive." else "It is NOT in the archive: to use it again you have to download it again."
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.deleteModelFiles(m.path); deleteAsk = null }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteAsk = null }) { Text("Cancel") } }
        )
    }
    ui.pendingArchiveMove?.let { pending ->
        AlertDialog(
            onDismissRequest = viewModel::dismissArchiveMove,
            title = { Text((if (pending.copy) "Copy " else "Move ") + "${pending.set.displayName} to") },
            text = {
                Column {
                    pending.choices.forEach { src ->
                        TextButton(onClick = { viewModel.confirmArchiveMove(src) }) { Text("${src.name}  (${src.path})") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = viewModel::dismissArchiveMove) { Text("Cancel") } }
        )
    }
    ui.pendingClearCache?.let { (path, reason) ->
        AlertDialog(
            onDismissRequest = viewModel::dismissClearCache,
            title = { Text("Clear the local copy?") },
            text = { Text("$reason\n\nIf you delete the copy in the app anyway and the archive does not have this model, it is gone.") },
            confirmButton = { TextButton(onClick = { viewModel.clearCopy(path, force = true) }) { Text("Delete anyway") } },
            dismissButton = { TextButton(onClick = viewModel::dismissClearCache) { Text("Keep") } }
        )
    }
}

/** Shown before a load only when the pre-flight checks warn about something. Shared by the Models page and the chat's model picker. */
@Composable
internal fun PendingLoadDialog(viewModel: ModelViewModel, pending: PendingLoad) {
    AlertDialog(
        onDismissRequest = viewModel::dismissPendingLoad,
        title = { Text(if (pending.advice.canLoad) "Load model?" else "Cannot load") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                pending.advice.errors.forEach { Text("• $it", color = MaterialTheme.colorScheme.error) }
                pending.advice.warnings.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                if (pending.advice.canLoad) {
                    Text(
                        "Vision projector: " + (pending.selectedProjector?.substringAfterLast('/') ?: "none (text only)"),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Loading can take a minute or more and uses a lot of memory. Keep the app open.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            if (pending.advice.canLoad) TextButton(onClick = viewModel::confirmLoad) { Text("Load") }
            else TextButton(onClick = viewModel::dismissPendingLoad) { Text("OK") }
        },
        dismissButton = {
            if (pending.advice.canLoad) TextButton(onClick = viewModel::dismissPendingLoad) { Text("Cancel") }
        }
    )
}

@Composable
private fun SectionHeader(title: String, subtitle: String?) {
    Column(Modifier.padding(top = 6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/**
 * The file's buttons, the same for models and for MTP drafters, LoRA adapters and projectors: a file in the model
 * folder or the app's storage can be copied to the archive (unless it is there already) and deleted (asks first);
 * a file used where it lies (archive, another folder) can only leave the list.
 */
@Composable
private fun FileButtons(
    model: ModelFile,
    ui: ModelsUiState,
    viewModel: ModelViewModel,
    onDeleteAsk: (Pair<ModelFile, Boolean>) -> Unit
) {
    val inModelFolder = !model.inAppStorage && ui.modelFolder?.let { model.path.startsWith("$it/") } == true
    val place = com.bigmoe.onedge.core.FetchTarget.MODEL_FOLDER
    val entry = ui.archiveEntries.firstOrNull { it.name == model.name && (model.inAppStorage || place in it.copies) }
    val isCopy = (model.inAppStorage || inModelFolder) && entry != null
    if (inModelFolder || model.inAppStorage) {
        // Copy: the file stays here (e.g. to test the same model on the phone too); delete it later if wanted.
        if (!isCopy && ui.archiveSources.isNotEmpty()) {
            com.bigmoe.onedge.ui.common.Tip("Copy the file to the archive; it stays here too") {
                OutlinedButton(onClick = { viewModel.copyModelToArchive(model.path) }, enabled = ui.importProgress == null) {
                    Text("Copy to archive")
                }
            }
        }
        com.bigmoe.onedge.ui.common.Tip("Delete the file from this device (asks first)") {
            // Same look as the other buttons; the confirmation dialog has the red button.
            OutlinedButton(onClick = { onDeleteAsk(model to isCopy) }, enabled = ui.importProgress == null) {
                Text("Delete", maxLines = 1, softWrap = false)
            }
        }
    } else {
        // A file used where it lies (archive, other folder): only the list entry goes.
        com.bigmoe.onedge.ui.common.Tip("Remove it from the list; the file stays where it is") {
            OutlinedButton(onClick = { viewModel.delete(model.path) }) { Text("Remove from list") }
        }
    }
}

/** One MTP drafter, LoRA adapter or projector file in its list, with its size and the file's buttons. */
@Composable
private fun AuxFileCard(file: ModelFile, buttons: @Composable () -> Unit) {
    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                Text(
                    "${ModelManager.formatBytes(file.sizeBytes)} • " +
                        if (file.inAppStorage) "copy in app storage" else "in ${file.path.substringBeforeLast('/')}",
                    style = MaterialTheme.typography.labelSmall
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { buttons() }
        }
    }
}

@Composable
private fun StatusCard(
    engine: EngineState,
    settings: com.bigmoe.onedge.data.local.datastore.EngineSettings,
    addOnsChanged: Boolean,
    onUnload: () -> Unit,
    onReload: () -> Unit,
    onCancelLoad: () -> Unit = {}
) {
    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (engine is EngineState.Ready) Text("Loaded: ${engine.info.name}", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            if (engine is EngineState.Loading) Text("Loading ${engine.path.substringAfterLast('/')}…")
            ModelStatusSection(engine, settings, addOnsChanged, onUnload, onReload, onCancelLoad)
        }
    }
}

/**
 * The loaded model's own options (Models page) changed since it was loaded: KV cache, LoRA, projector, guess ahead,
 * drafter (only while its guess ahead is MTP). Compared with what the load asked for, so a fallback the engine had to
 * take does not keep asking for a reload.
 */
private fun addOnsChangedFor(info: com.bigmoe.onedge.core.ModelInfo, ui: ModelsUiState, settings: EngineSettings): Boolean {
    if (com.bigmoe.onedge.core.RemoteServer.isRemotePath(info.path)) return false
    val req = info.requested
    val p = info.path
    val spec = ui.modelSpecs[p] ?: settings.spec
    val loadedSpec = req.config?.spec ?: info.config.spec
    return (ui.modelKvTypes[p] ?: ModelManager.DEFAULT_KV_CACHE_TYPE) != req.kvCacheType ||
        ui.modelLoras[p] != req.lora ||
        ui.modelMmprojs[p] != req.mmprojPath ||
        spec != loadedSpec ||
        // NPU / expert cache set on the card (Memory section) since the load.
        (ui.modelMemoryOptions[p] ?: com.bigmoe.onedge.core.ModelMemoryOptions()) != req.memory ||
        (spec == com.bigmoe.onedge.core.SpecSource.MTP && ui.modelDrafts[p] != req.draftPath)
}

/** The place a model's file is in, for its card: one of the three places of the Models page, or another folder. */
private fun modelPlace(model: ModelFile, ui: ModelsUiState): String {
    fun under(dir: String?) = dir != null && model.path.startsWith(dir.trimEnd('/') + "/")
    val copies = ui.models.count { it.name == model.name }
    val place = when {
        model.inAppStorage -> "App storage"
        under(ui.modelFolder) -> "Model folder"
        ui.archiveSources.firstOrNull { under(it.source.path) || under(it.canonicalPath) } != null ->
            "Archive (${ui.archiveSources.first { under(it.source.path) || under(it.canonicalPath) }.source.name}), used in place"
        else -> "Other folder, used in place"
    }
    return if (copies > 1) "$place • listed $copies times" else place
}

/** Which model the engine state is about (loading, loaded or failed), or null. */
private fun engineModelPath(engine: EngineState): String? = when (engine) {
    is EngineState.Loading -> engine.path
    is EngineState.Ready -> engine.info.path
    is EngineState.Failed -> engine.path
    EngineState.Unloaded -> null
}

/**
 * The engine's state for one model: a real progress bar while it loads (the step the engine reports and how far
 * it is within it), what was loaded with Reload / Unload, or why the load failed. Shown inside the model's card.
 */
@Composable
private fun ModelStatusSection(
    engine: EngineState,
    settings: com.bigmoe.onedge.data.local.datastore.EngineSettings,
    addOnsChanged: Boolean,
    onUnload: () -> Unit,
    onReload: () -> Unit,
    onCancelLoad: () -> Unit = {},
    /** False in a model's card: Unload sits in the card's header there. */
    showUnload: Boolean = true
) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (engine) {
                EngineState.Unloaded -> Text("No model loaded")
                is EngineState.Loading -> {
                    var now by remember { mutableStateOf(System.currentTimeMillis()) }
                    androidx.compose.runtime.LaunchedEffect(engine.startedAtMs) {
                        while (true) {
                            now = System.currentTimeMillis()
                            kotlinx.coroutines.delay(500)
                        }
                    }
                    val elapsed = ((now - engine.startedAtMs) / 1000).coerceAtLeast(0)
                    val step = engine.step
                    // Steps that are one call (finding the experts, the NPU) have no fraction to show: an
                    // indeterminate bar there, a real one for reading the model and the weights.
                    val measured = step == com.bigmoe.onedge.core.LoadStep.MODEL ||
                        step == com.bigmoe.onedge.core.LoadStep.DRAFT ||
                        step == com.bigmoe.onedge.core.LoadStep.WEIGHTS
                    Text(
                        step.label + (if (measured) " • ${(engine.fraction * 100).toInt()} %" else "…"),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (measured) {
                        LinearProgressIndicator(progress = { engine.fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        "%d:%02d elapsed".format(elapsed / 60, elapsed % 60) + " • steps: model, experts, weights" +
                            (if (settings.npuPrefill) ", NPU" else ""),
                        style = MaterialTheme.typography.labelSmall
                    )
                    // The engine stops at its next check: at once while it reads, after the step for the NPU.
                    var cancelling by remember(engine.startedAtMs) { mutableStateOf(false) }
                    OutlinedButton(onClick = { cancelling = true; onCancelLoad() }, enabled = !cancelling) {
                        Text(if (cancelling) "Cancelling…" else "Cancel load")
                    }
                }
                is EngineState.Failed -> {
                    Text("Load failed", color = MaterialTheme.colorScheme.error)
                    Text(engine.message, style = MaterialTheme.typography.bodySmall)
                    // A fresh process clears what a failed or earlier load may have left (NPU mappings, native state),
                    // like "Force stop". Nothing loads by itself afterwards: the user loads the model again.
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    com.bigmoe.onedge.ui.common.Tip("Ends and restarts the app, like Force stop, so the NPU is clean again. Load the model yourself afterwards.") {
                        OutlinedButton(onClick = { com.bigmoe.onedge.core.AppRestart.restart(ctx) }) {
                            Text(com.bigmoe.onedge.core.t("Restart app"))
                        }
                    }
                }
                is EngineState.Ready -> {
                    val info = engine.info
                    // What this load really runs: info.config is the configuration after every fallback (a failed drafter
                    // turns speculation off, and the engine refuses MTP on a model without a head and with no drafter).
                    Text(
                        when (info.config.spec) {
                            com.bigmoe.onedge.core.SpecSource.MTP -> info.draftModelPath?.let {
                                com.bigmoe.onedge.core.t("Guess ahead: MTP active • drafter {0}", it.substringAfterLast('/'))
                            } ?: com.bigmoe.onedge.core.t("Guess ahead: MTP active • the model's own head")
                            com.bigmoe.onedge.core.SpecSource.NGRAM -> com.bigmoe.onedge.core.t("Guess ahead: N-gram active")
                            com.bigmoe.onedge.core.SpecSource.OFF ->
                                if (info.requested.config?.spec == com.bigmoe.onedge.core.SpecSource.MTP) com.bigmoe.onedge.core.t("Guess ahead: off (MTP could not be used, see the warning)")
                                else com.bigmoe.onedge.core.t("Guess ahead: off")
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    info.engramPath?.let {
                        Text(com.bigmoe.onedge.core.t("Engram table: {0}", it.substringAfterLast('/')), style = MaterialTheme.typography.bodySmall)
                    }
                    info.lora?.let {
                        Text(
                            "LoRA adapter: ${it.path.substringAfterLast('/')} • strength " + String.format(java.util.Locale.US, "%.2f", it.scale),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    info.loadWarning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    Text(
                        if (info.mmprojPath.isNullOrBlank()) "Vision: inactive (no mmproj)"
                        else "Vision: active • ${info.mmprojPath.substringAfterLast('/')}"
                    )
                    Text(
                        "arch ${info.arch} • context ${info.nCtx} • ${info.nExpertUsed} experts/token • " +
                            "loaded in ${"%.1f".format(java.util.Locale.US, info.loadSeconds)} s",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        if (info.config.mmapBaseline) "Regular (non-MoE) model: ordinary load, no expert streaming"
                        else "Expert streaming ON • I/O–compute overlap: " + if (info.overlapActive) "active" else "not active",
                        style = MaterialTheme.typography.labelSmall
                    )
                    if (info.thinkControl == "none") {
                        Text(
                            "This model has no switch to turn thinking off.",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    // Guess ahead is compared per model (addOnsChanged), so it is left out here.
                    val settingsChanged = loadConfigDiffers(info.requested.globalConfig ?: info.requested.config ?: info.config, settings, ignoreSpec = true)
                    if (settingsChanged || addOnsChanged) {
                        Text(
                            listOfNotNull(
                                if (settingsChanged) "settings (context, sampling, cache, threads, guess ahead tuning)" else null,
                                if (addOnsChanged) "this model's NPU, expert cache, guess ahead, KV cache, LoRA, projector or drafter" else null
                            ).joinToString(" and ", prefix = "Changed since this model was loaded: ", postfix = ". They apply after a reload."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    if (settingsChanged || addOnsChanged || showUnload) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (settingsChanged || addOnsChanged) Button(onClick = onReload) { Text("Reload model") }
                        if (showUnload) OutlinedButton(onClick = onUnload) { Text("Unload") }
                    }
                }
            }
        }
}

@Composable
private fun ModelRow(
    model: ModelFile,
    isLoaded: Boolean,
    busy: Boolean,
    engine: EngineState?,          // the engine's state when it is about THIS model (loading, loaded, failed), else null
    addOnsChanged: Boolean,
    onUnload: () -> Unit,
    onReload: () -> Unit,
    onCancelLoad: () -> Unit = {},
    onLoad: () -> Unit,
    onDelete: () -> Unit,
    /** Which of the places the file is in (app storage, model folder, archive, another folder). */
    place: String = if (model.inAppStorage) "App storage" else "Registered path (no copy)",
    drafts: List<ModelFile>,
    attachedDraftPath: String?,
    onAttachDraft: (String?) -> Unit,
    onPickDraft: () -> Unit,
    onCheckMtp: () -> Unit,
    onRemoveMtp: () -> Unit,
    engrams: List<ModelFile>,
    attachedEngram: String?,
    onAttachEngram: (String?) -> Unit,
    onCheckEngram: () -> Unit,
    onSplitEngram: () -> Unit,
    onRename: (String) -> Unit,
    loras: List<ModelFile>,
    attachedLora: com.bigmoe.onedge.core.LoraChoice?,
    onAttachLora: (String?) -> Unit,
    onPickLora: () -> Unit,
    onLoraScale: (Float) -> Unit,
    projectors: List<ModelFile>,
    attachedMmproj: String?,
    onAttachMmproj: (String?) -> Unit,
    onPickMmproj: () -> Unit,
    spec: com.bigmoe.onedge.core.SpecSource?,
    loadedSpec: com.bigmoe.onedge.core.SpecSource?,
    onSpec: (com.bigmoe.onedge.core.SpecSource?) -> Unit,
    samplingPreset: com.bigmoe.onedge.core.SamplingPreset?,
    onSamplingPreset: (com.bigmoe.onedge.core.SamplingPreset?) -> Unit,
    kvType: com.bigmoe.onedge.core.KvCacheType,
    loadedKvType: com.bigmoe.onedge.core.KvCacheType?,
    onKvType: (com.bigmoe.onedge.core.KvCacheType) -> Unit,
    nCtx: Int?,
    loadedNCtx: Int?,
    onContext: (Int?) -> Unit,
    /** The card's NPU / expert cache / droppable share (null fields = the global settings). */
    memoryOptions: com.bigmoe.onedge.core.ModelMemoryOptions = com.bigmoe.onedge.core.ModelMemoryOptions(),
    settings: EngineSettings,
    /** The model's memory choices and overview (NPU, expert cache, estimate) with [kv] (the KV cache row) first;
     *  composed only while the card is open. */
    memory: @Composable (kv: @Composable () -> Unit) -> Unit = { it() },
    /** Where the model also is in the archive; shown at the end of the open card. */
    archiveNote: @Composable () -> Unit = {},
    /** The file's buttons (copy to archive, delete, remove from list), in the header next to Load / Unload. */
    actions: @Composable () -> Unit = {}
) {
    // Collapsed by default so a long list stays short; the loaded model opens. Tap the name to toggle.
    var expanded by androidx.compose.runtime.saveable.rememberSaveable(model.path) { mutableStateOf(isLoaded) }
    // The card opens by itself when its model starts loading, is loaded or fails: that is where its status is.
    val engineKind = engine?.let { it::class }
    androidx.compose.runtime.LaunchedEffect(engineKind) { if (engineKind != null) expanded = true }
    var renameDialog by remember { mutableStateOf(false) }
    var renameText by remember(model.path, model.displayName) { mutableStateOf(model.displayName) }
    val attachedName = drafts.firstOrNull { it.path == attachedDraftPath }?.name
    val effectiveSpec = spec ?: settings.spec
    // Load / Unload and the file's buttons: in the header, so they work on a closed card too.
    val headerButtons: @Composable () -> Unit = {
        when {
            // The button itself says the state: Unload while loaded, Load otherwise.
            isLoaded -> com.bigmoe.onedge.ui.common.Tip("Unload the model and free its memory") {
                OutlinedButton(onClick = onUnload) { Text("Unload") }
            }
            engine is EngineState.Loading ->
                Text("Loading…", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            else -> com.bigmoe.onedge.ui.common.Tip("Load this model") {
                OutlinedButton(onClick = onLoad, enabled = !busy) { Text("Load") }
            }
        }
        actions()
    }
    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
      androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Wide (tablet): the buttons in the title row; narrow (phone): in their own row under it.
        val wide = maxWidth >= 600.dp
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { expanded = !expanded }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (expanded) "Collapse" else "Expand",
                            modifier = Modifier.size(20.dp)
                        )
                        Text(model.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
                    }
                    // What this card sets differently from the global settings, in short, after size and place.
                    val overrides = listOfNotNull(
                        samplingPreset?.label,
                        spec?.takeIf { it != settings.spec }?.let {
                            "Guess ahead " + guessLabel(it) + if (it == com.bigmoe.onedge.core.SpecSource.MTP && attachedName != null) " + drafter" else ""
                        },
                        nCtx?.takeIf { it != settings.contextLength }?.let { "ctx $it" },
                        attachedMmproj?.let { "Vision" },
                        attachedLora?.let { "LoRA" },
                        kvType.takeIf { it != ModelManager.DEFAULT_KV_CACHE_TYPE }?.let { "KV ${it.label}" },
                        memoryOptions.npu?.takeIf { it != settings.npuPrefill }?.let { if (it) "NPU on" else "NPU off" },
                        memoryOptions.cacheMb?.let { "cache $it MiB" },
                        memoryOptions.discardPct?.takeIf { it != settings.cacheDiscardPct }?.let { if (it == 0) "droppable off" else "droppable $it%" }
                    )
                    Text(
                        androidx.compose.ui.text.buildAnnotatedString {
                            append("${ModelManager.formatBytes(model.sizeBytes)} • $place")
                            if (overrides.isNotEmpty()) {
                                append(" • ")
                                withStyle(androidx.compose.ui.text.SpanStyle(color = MaterialTheme.colorScheme.primary)) {
                                    append(overrides.joinToString(", "))
                                }
                            }
                        },
                        style = MaterialTheme.typography.labelSmall
                    )
                    // Where exactly: the folder, so two cards of the same model (a copy and the archive file, say) can be told apart.
                    Text(
                        java.io.File(model.path).parent.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2
                    )
                }
                if (wide) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { headerButtons() }
                // The display name (alias) of the model; the file is not renamed.
                com.bigmoe.onedge.ui.common.Tip("Edit the model's alias for the list") {
                    IconButton(onClick = { renameDialog = true }) {
                        Icon(Icons.Default.Edit, contentDescription = "Display name")
                    }
                }
            }
            if (!wide) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { headerButtons() }
            // Guess-ahead settings apply to every model (card above the list); only the drafter file is per model. It can
            // always be attached: with Guess ahead off it simply waits until MTP is switched on.
            if (expanded) {
                if (engine != null) {
                    ModelStatusSection(engine, settings, addOnsChanged, onUnload, onReload, onCancelLoad, showUnload = false)
                    androidx.compose.material3.HorizontalDivider()
                }
                // Side by side where there is room (tablet), one under the other on a phone.
                com.bigmoe.onedge.ui.settings.SideBySide(
                    { DecodingPresetRow(samplingPreset, onSamplingPreset) },
                    { GuessAheadRow(spec, settings.spec, loadedSpec, attachedName != null, onSpec) },
                    { ContextRow(nCtx, settings.contextLength, loadedNCtx, onContext) },
                    tiles = true
                )
                // The model's own MTP head, read once from the GGUF header (no weights) when the card opens.
                val mtpHead by androidx.compose.runtime.produceState<com.bigmoe.onedge.core.MtpStrip.Head?>(null, model.path) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.bigmoe.onedge.core.MtpStrip.head(java.io.File(model.path))
                    }
                }
                val engramInfo by androidx.compose.runtime.produceState<com.bigmoe.onedge.core.Engram.Info?>(null, model.path) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.bigmoe.onedge.core.Engram.inspect(java.io.File(model.path))
                    }
                }
                com.bigmoe.onedge.ui.settings.SideBySide(
                    { DrafterRow(settings.copy(spec = effectiveSpec), drafts, attachedName, onAttachDraft, onPickDraft, mtpHead, onCheckMtp, onRemoveMtp) },
                    { MmprojRow(projectors, attachedMmproj, isLoaded, onAttachMmproj, onPickMmproj) },
                    { EngramRow(engramInfo, engrams, attachedEngram, isLoaded, onAttachEngram, onCheckEngram, onSplitEngram) },
                    { LoraRow(loras, attachedLora, isLoaded, onAttachLora, onPickLora, onLoraScale) },
                    tiles = true,
                    // Short rows (a name and a button): three fit on a phone held sideways.
                    minColumn = 200.dp
                )
                androidx.compose.material3.HorizontalDivider()
                memory { KvCacheRow(kvType, loadedKvType, onKvType) }
                archiveNote()
            }
        }
      }
    }
    if (renameDialog) {
        AlertDialog(
            onDismissRequest = { renameDialog = false },
            title = { Text("Display name") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true, label = { Text("Display name") })
                    Text("Only how the model is shown; the file keeps its name. Leave empty to show the file name again.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { renameDialog = false; onRename(renameText) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renameDialog = false }) { Text("Cancel") } }
        )
    }
}

/**
 * Resolve only Android's real external-storage DocumentsProvider URIs to the backing file path.
 * Arbitrary cloud providers and Downloads virtual documents intentionally return null: their
 * content:// URI cannot safely be passed to the native GGUF loader as a filesystem path.
 */
private fun resolveSharedStorageDocumentPath(context: android.content.Context, uri: Uri): String? = runCatching {
    if (!DocumentsContract.isDocumentUri(context, uri) ||
        uri.authority != "com.android.externalstorage.documents") return@runCatching null
    pathForExternalStorageDocumentId(context, DocumentsContract.getDocumentId(uri))
}.getOrNull()

/**
 * "primary:Models/qwen" (a document or tree id of the external-storage provider) -> /storage/emulated/0/Models/qwen.
 * An id for the volume root ("primary:") gives the volume itself. null when there is no direct path.
 */
private fun pathForExternalStorageDocumentId(context: android.content.Context, documentId: String): String? = runCatching {
    val colon = documentId.indexOf(':')
    if (colon <= 0) return@runCatching null

    val volumeId = documentId.substring(0, colon)
    val relativePath = documentId.substring(colon + 1).replace('\\', '/')
    if (relativePath.startsWith('/') || relativePath.split('/').any { it == ".." }) return@runCatching null

    val base = if (volumeId.equals("primary", ignoreCase = true)) {
        Environment.getExternalStorageDirectory()
    } else {
        // External-volume file roots usually look like /storage/<UUID>/Android/data/<package>/files.
        context.getExternalFilesDirs(null).filterNotNull().firstNotNullOfOrNull { appDir ->
            val normalized = appDir.absolutePath.replace('\\', '/')
            val marker = "/Android/data/${context.packageName}/"
            val at = normalized.indexOf(marker)
            if (at > 0 && normalized.substring(0, at).substringAfterLast('/') == volumeId) {
                File(normalized.substring(0, at))
            } else null
        } ?: return@runCatching null
    }.canonicalFile

    val selected = (if (relativePath.isEmpty()) base else File(base, relativePath)).canonicalFile
    if (selected.path != base.path && !selected.path.startsWith(base.path + File.separator)) return@runCatching null
    selected.path
}.getOrNull()

/** Models page, top: the folder whose GGUFs are listed automatically, in place (no copy, no registering). */
@Composable
private fun ModelFolderCard(
    folder: String?,
    files: Int,
    readable: Boolean,
    needsAccess: Boolean,
    onChoose: () -> Unit,
    onOff: () -> Unit,
    onDefault: () -> Unit,
    onRefresh: () -> Unit,
    onGrantAccess: () -> Unit,
    addFiles: @Composable () -> Unit
) {
    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Model folder", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            val status = when {
                folder == null -> "Off. Pick a folder and every GGUF in it (and two levels of subfolders) shows up below, " +
                    "used in place: nothing is copied."
                needsAccess -> "$folder\nNeeds access to all files to read the folder."
                !readable -> "$folder\nThe folder does not exist or cannot be read. Create it, or pick another one."
                else -> "$folder\n$files GGUF file${if (files == 1) "" else "s"} found. New files show up when this page is opened. " +
                    "To remove one from the list, delete or move it in the folder."
            }
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (needsAccess) Button(onClick = onGrantAccess) { Text("Grant access") }
                OutlinedButton(onClick = onChoose) { Text(if (folder == null) "Choose folder" else "Change") }
                if (folder != null) {
                    TextButton(onClick = onRefresh) { Text("Refresh") }
                    TextButton(onClick = onOff) { Text("Turn off") }
                } else {
                    TextButton(onClick = onDefault) { Text("Use Internal storage/Models") }
                }
            }
            androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 6.dp))
            addFiles()
        }
    }
}

private fun hasSharedPathAccess(context: android.content.Context): Boolean = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    else -> true
}

/** Only absolute paths in Android shared/external storage need the special storage grant. */
private fun isSharedAbsolutePath(rawPath: String): Boolean {
    val path = rawPath.trim().replace('\\', '/')
    return path.startsWith("/storage/") || path == "/sdcard" || path.startsWith("/sdcard/")
}



/**
 * Opens Android's own page for the USB drive [path] lies on, the one with Unmount / Eject ("Deaktivieren" on Samsung),
 * as file managers do: the hidden DocumentsContract action DOCUMENT_ROOT_SETTINGS on the drive's root in the external
 * storage provider (root id = the volume's UUID, the folder name under /storage). Where that page is not offered,
 * the general storage settings open instead.
 */
private fun openVolumeSettings(context: android.content.Context, path: String) {
    val uuid = path.removePrefix("/storage/").substringBefore('/')
    val tries = listOf(
        // Settings' PublicVolumeSettingsActivity matches this action only with the root MIME type: without it the intent
        // resolved to nothing and the fallback (internal storage) opened.
        android.content.Intent("android.provider.action.DOCUMENT_ROOT_SETTINGS").setDataAndType(
            android.provider.DocumentsContract.buildRootUri("com.android.externalstorage.documents", uuid),
            android.provider.DocumentsContract.Root.MIME_TYPE_ITEM
        ),
        android.content.Intent(android.provider.Settings.ACTION_MEMORY_CARD_SETTINGS),
        android.content.Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
    )
    for (intent in tries) {
        val opened = runCatching {
            context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (opened) return
    }
}

/** Check / Remove MTP head: the plan (sizes, new file, free space), the copy's progress, the result. */
@Composable
private fun MtpStripDialog(state: ModelViewModel.MtpStripUi, viewModel: ModelViewModel) {
    fun gb(b: Long) = String.format(java.util.Locale.US, "%.2f GB", b / 1e9)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { viewModel.dismissMtpStrip() },
        title = { Text(t("MTP head")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val p = state.plan
                when {
                    p == null && state.error == null -> Text(t("Reading the model's header…"))
                    p != null -> {
                        Text(t("MTP layers: {0} • tensors: {1}", p.head.layers, p.head.tensors))
                        Text(t("Saved: {0} ({1} → {2})", gb(p.head.bytes), gb(p.inputBytes), gb(p.outputBytes)))
                        if (p.shards.size > 1) Text(t("{0} parts become one file.", p.shards.size))
                        Text(t("New file: {0}", p.output.name))
                        Text(
                            t("Free here: {0}", gb(p.freeBytes)) + if (p.enoughSpace) "" else " • " + t("not enough"),
                            color = if (p.enoughSpace) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
                        )
                        Text(
                            t("The model stays as it is. A separate MTP drafter can still be attached to the new file."),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (state.running) {
                    androidx.compose.material3.LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${(state.progress * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
                }
                state.result?.let { Text(t("Done: {0}", it), color = MaterialTheme.colorScheme.primary) }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val p = state.plan
            when {
                state.running -> TextButton(onClick = { viewModel.cancelMtpStrip() }) { Text(t("Cancel")) }
                p != null && p.head.present && state.result == null && state.error == null && p.enoughSpace && !p.output.exists() ->
                    TextButton(onClick = { viewModel.removeMtp(state.path) }) { Text(t("Remove MTP head")) }
                else -> TextButton(onClick = { viewModel.dismissMtpStrip() }) { Text(t("Close")) }
            }
        },
        dismissButton = {
            if (!state.running && state.result == null && state.error == null && state.plan != null)
                TextButton(onClick = { viewModel.dismissMtpStrip() }) { Text(t("Close")) }
        }
    )
}

/** Check / Split off the engram table: the two new files, their sizes, free space, the copy's progress, the result. */
@Composable
private fun EngramSplitDialog(state: ModelViewModel.EngramSplitUi, viewModel: ModelViewModel) {
    fun gb(b: Long) = String.format(java.util.Locale.US, "%.2f GB", b / 1e9)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { viewModel.dismissEngramSplit() },
        title = { Text(t("Engram table")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val p = state.plan
                when {
                    p == null && state.error == null -> Text(t("Reading the model's header…"))
                    p != null -> {
                        Text(t("Table: {0}, {1}", p.type, gb(p.tableBytes)))
                        Text(t("Model without table: {0} ({1})", p.trunk.name, gb(p.trunkBytes)))
                        Text(t("Table file: {0} ({1})", p.table.name, gb(p.tableFileBytes)))
                        if (p.shards.size > 1) Text(t("{0} parts become two files.", p.shards.size))
                        Text(
                            t("Free here: {0}", gb(p.freeBytes)) + if (p.enoughSpace) "" else " • " + t("not enough"),
                            color = if (p.enoughSpace) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
                        )
                        Text(
                            t("The model stays as it is. The table is attached to the new model; any other table file of the same model can be attached instead."),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (state.running) {
                    androidx.compose.material3.LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${(state.progress * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
                }
                state.result?.let { Text(t("Done: {0}", it), color = MaterialTheme.colorScheme.primary) }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val p = state.plan
            when {
                state.running -> TextButton(onClick = { viewModel.cancelEngramSplit() }) { Text(t("Cancel")) }
                p != null && state.result == null && state.error == null && p.enoughSpace && !p.trunk.exists() && !p.table.exists() ->
                    TextButton(onClick = { viewModel.splitEngram(state.path) }) { Text(t("Split off")) }
                else -> TextButton(onClick = { viewModel.dismissEngramSplit() }) { Text(t("Close")) }
            }
        },
        dismissButton = {
            if (!state.running && state.result == null && state.error == null && state.plan != null)
                TextButton(onClick = { viewModel.dismissEngramSplit() }) { Text(t("Close")) }
        }
    )
}

/** The subfolder of the model folder [path] lies in ("Qwen4 35B", "a/b"), or null for its top level and elsewhere. */
private fun subfolderOfIn(root: String?, path: String): String? {
    if (root == null || !path.startsWith("$root/")) return null
    return path.removePrefix("$root/").substringBeforeLast('/', "").ifEmpty { null }
}

/** A folder card: name, what it holds, folds open and shut. */
@Composable
private fun FolderHeader(folder: String, models: Int, others: Int, open: Boolean, onToggle: () -> Unit) {
    androidx.compose.material3.Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (open) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
            Column(Modifier.weight(1f)) {
                Text(folder, style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                Text(t("{0} models, {1} other files", models, others), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
    }
}
