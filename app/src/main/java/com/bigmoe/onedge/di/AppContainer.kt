package com.bigmoe.onedge.di

import android.app.ActivityManager
import android.content.Context
import androidx.room.Room
import com.bigmoe.onedge.attachments.AttachmentManager
import com.bigmoe.onedge.core.AgentController
import com.bigmoe.onedge.core.EngineController
import com.bigmoe.onedge.core.EngineNativeBridge
import com.bigmoe.onedge.core.ModelManager
import com.bigmoe.onedge.core.NativeEngineBackend
import com.bigmoe.onedge.data.local.AppDatabase
import com.bigmoe.onedge.data.local.datastore.EngineSettingsDataStore
import com.bigmoe.onedge.data.local.datastore.ChatComposerDataStore
import com.bigmoe.onedge.data.repository.ArtifactRepository
import com.bigmoe.onedge.data.repository.ChatRepository
import com.bigmoe.onedge.tools.AndroidDeviceInfo
import com.bigmoe.onedge.tools.ToolManager
import com.bigmoe.onedge.tools.JavaScriptRunner
import com.bigmoe.onedge.tools.WebViewJavaScriptRunner
import com.bigmoe.onedge.tools.registerCodeTools
import com.bigmoe.onedge.tools.registerFileTools
import com.bigmoe.onedge.tools.registerUtilityTools
import com.bigmoe.onedge.tools.registerWebPageTools
import com.bigmoe.onedge.tools.WebSearchTool
import com.bigmoe.onedge.tools.ImageSearchTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.bigmoe.onedge.workspace.Workspace
import java.io.File

class AppContainer(private val context: Context) {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Performance log: loads, answers and crashes into the database (core/PerfLog.kt). */
    fun startPerfLog() {
        com.bigmoe.onedge.core.PerfLog.start(context, database.perfEventDao(), engineController.state, appScope)
        com.bigmoe.onedge.core.AutoCores.start(context, appScope, settingsDataStore.settingsFlow)
        com.bigmoe.onedge.core.CacheGrow.start(engineController, appScope, settingsDataStore.settingsFlow)
    }

    /** True once when an old v1 database is detected before Room's intentional destructive upgrade. */
    private var roomUpgradeNoticePending: Boolean = detectRoomV1Upgrade()

    fun consumeRoomUpgradeNotice(): Boolean {
        if (!roomUpgradeNoticePending) return false
        roomUpgradeNoticePending = false
        return true
    }

    private fun detectRoomV1Upgrade(): Boolean {
        val dbFile = context.getDatabasePath("onedge_database.db")
        if (!dbFile.isFile) return false
        return runCatching {
            android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            ).use { it.version == 1 }
        }.getOrDefault(false)
    }

    val database: AppDatabase by lazy {
        Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "onedge_database.db")
            // v1 -> v2 used a destructive development migration. v2 -> v3 is a real additive migration
            // for generation/model metadata so existing v2 chats remain intact.
            .addMigrations(
                com.bigmoe.onedge.data.local.MIGRATION_2_3,
                com.bigmoe.onedge.data.local.MIGRATION_3_4,
                com.bigmoe.onedge.data.local.MIGRATION_4_5,
                com.bigmoe.onedge.data.local.MIGRATION_5_6,
                com.bigmoe.onedge.data.local.MIGRATION_6_7
            )
            .fallbackToDestructiveMigration()
            .build()
    }

    val settingsDataStore: EngineSettingsDataStore by lazy {
        EngineSettingsDataStore(context.applicationContext)
    }

    val chatComposerDataStore: ChatComposerDataStore by lazy {
        ChatComposerDataStore(context.applicationContext)
    }

    val chatRepository: ChatRepository by lazy {
        ChatRepository(
            sessionDao = database.chatSessionDao(),
            messageDao = database.chatMessageDao(),
            attachmentDao = database.attachmentDao(),
            artifactDao = database.artifactDao(),
            workspaceRoot = { workspace.rootDir }
        )
    }

    /** Loads libonedge-engine.so on first use (lazily, so a missing library cannot crash app start). */
    val engineController: EngineController by lazy {
        EngineController(
            backendProvider = { NativeEngineBackend(EngineNativeBridge()) },
            loraProvider = { path -> modelManager.loraForModel(path) },
            kvCacheTypeProvider = { path -> modelManager.kvCacheTypeForModel(path) },
            specProvider = { path -> modelManager.specForModel(path) },
            memoryOptionsProvider = { path -> modelManager.memoryOptionsForModel(path) },
            samplingPresetProvider = { path -> modelManager.samplingPresetForModel(path) },
            kvSnapshotStore = com.bigmoe.onedge.core.KvSnapshotStore(File(context.applicationContext.filesDir, "kv-snapshots")),
            kvSnapshotsEnabled = { settingsDataStore.settingsFlow.first().kvSnapshots },
            remoteServerProvider = { path -> remoteServerStore.byPath(path) }
        )
    }

    /** Server models (OpenAI-compatible API); app-private file, synced only to the user's own OneDrive. */
    val remoteServerStore: com.bigmoe.onedge.core.RemoteServerStore by lazy {
        com.bigmoe.onedge.core.RemoteServerStore(File(context.applicationContext.filesDir, "remote_servers.json"))
    }

    /** Chats as files in <workspace>/chats (the source; the DB is the index) and the OneDrive sync of them. */
    val chatSync: com.bigmoe.onedge.sync.ChatSync by lazy {
        com.bigmoe.onedge.sync.ChatSync(
            context = context.applicationContext,
            sessionDao = database.chatSessionDao(),
            messageDao = database.chatMessageDao(),
            attachmentDao = database.attachmentDao(),
            artifactDao = database.artifactDao(),
            remoteServers = remoteServerStore,
            workspaceRoot = { workspace.rootDir },
            composer = chatComposerDataStore
        )
    }

    /** Called once from Application.onCreate: sync at start and a few seconds after chats change. */
    fun startChatSync() = chatSync.start(appScope)

    @Volatile
    private var archive: com.bigmoe.onedge.core.ModelArchive? = null

    val modelManager: ModelManager by lazy {
        ModelManager(
            File(context.applicationContext.filesDir, "models"),
            defaultModelFolder = File(android.os.Environment.getExternalStorageDirectory(), "Models")
        ).also { manager ->
            // Created with the manager: it tells the manager which attachments to keep for models that are only in
            // the archive right now, and that has to hold from the first model listing on.
            archive = com.bigmoe.onedge.core.ModelArchive(
                cacheDir = File(context.applicationContext.filesDir, "models"),
                modelManager = manager,
                downloadsDir = {
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                },
                removableRoots = {
                    val storage = context.applicationContext.getSystemService(android.os.storage.StorageManager::class.java)
                    storage?.storageVolumes.orEmpty()
                        .filter { it.isRemovable && it.state == android.os.Environment.MEDIA_MOUNTED }
                        .mapNotNull { volume ->
                            val dir = if (android.os.Build.VERSION.SDK_INT >= 30) volume.directory else null
                            dir?.let { (runCatching { volume.getDescription(context.applicationContext) }.getOrNull() ?: "") to it }
                        }
                }
            )
        }
    }

    /** What uses the app's own storage (Models page, bottom). */
    val appStorageReport: com.bigmoe.onedge.core.AppStorageReport by lazy {
        com.bigmoe.onedge.core.AppStorageReport(context.applicationContext)
    }

    /** The external model archive and the cache it fills (Models page). */
    val modelArchive: com.bigmoe.onedge.core.ModelArchive
        get() {
            modelManager
            return checkNotNull(archive)
        }

    /** Private (`<app files>/workspace`) or shared (`<internal storage>/BigMoe/workspace`), see [workspaceSwitcher]. */
    val workspaceLocation: com.bigmoe.onedge.core.WorkspaceLocation by lazy {
        com.bigmoe.onedge.core.WorkspaceLocation(context.applicationContext)
    }

    /** The sandbox every file tool, attachment and artifact lives in; its root is picked once at start. */
    val workspace: Workspace by lazy { Workspace(workspaceLocation.startupRoot()) }

    /** Settings → Workspace: moves the files between private and shared storage and repoints [workspace]. */
    val workspaceSwitcher: com.bigmoe.onedge.core.WorkspaceSwitcher by lazy {
        com.bigmoe.onedge.core.WorkspaceSwitcher(workspace, workspaceLocation)
    }

    val artifactRepository: ArtifactRepository by lazy { ArtifactRepository(database.artifactDao()) }

    val attachmentManager: AttachmentManager by lazy { AttachmentManager(workspace) }

    /** The offline, no-network WebView sandbox behind the run_javascript tool and the viewer's Run button. */
    val javaScriptRunner: JavaScriptRunner by lazy { WebViewJavaScriptRunner(context.applicationContext) }

    /**
     * To add a tool: implement com.bigmoe.onedge.tools.Tool and register it here. The prompt, the call parsing,
     * the approval dialog and the "running" label need no other change (pick its category and, if it should be
     * switchable, add its name to the matching *_TOOL_NAMES set).
     */
    val toolManager: ToolManager by lazy {
        ToolManager().apply {
            registerTool(WebSearchTool())
            registerTool(ImageSearchTool())
            registerWebPageTools(this)
            registerFileTools(this, workspace, artifactRepository)
            registerTool(com.bigmoe.onedge.tools.RequestToolsTool(this) { questionHandler })
            registerCodeTools(this, workspace, javaScriptRunner)
            registerUtilityTools(this, AndroidDeviceInfo(context.applicationContext))
            registerTool(com.bigmoe.onedge.tools.WikiSearchTool(com.bigmoe.onedge.tools.WikiIndex.shared(context)))
            registerTool(com.bigmoe.onedge.tools.AskUserTool { questionHandler })
            registerTool(com.bigmoe.onedge.tools.AppHelpTool(com.bigmoe.onedge.tools.HelpIndex { context.applicationContext.assets.open("help/help.json") }))
            registerTool(
                com.bigmoe.onedge.tools.RunShellTool(termuxBridge, workspace, {
                    workspace.rootDir.takeIf { workspaceLocation.isShared(it) }
                }, registry = artifactRepository)
            )
        }
    }

    /** run_shell's way into the separately installed Termux app (RUN_COMMAND intent). */
    val termuxBridge: com.bigmoe.onedge.termux.TermuxBridge by lazy {
        com.bigmoe.onedge.termux.TermuxBridge(context.applicationContext)
    }

    val agentController: AgentController by lazy {
        AgentController(engineController = engineController, toolManager = toolManager)
    }

    val generationManager: com.bigmoe.onedge.core.GenerationManager by lazy {
        com.bigmoe.onedge.core.GenerationManager(context.applicationContext, chatRepository, agentController, engineController, toolManager)
    }

    /** RAM Android reports as available right now, in MiB. */
    fun availRamMb(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem / (1024L * 1024L)
    }

    fun totalRamBytes(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    val deviceTuneStore: com.bigmoe.onedge.data.local.DeviceTuneStore by lazy {
        com.bigmoe.onedge.data.local.DeviceTuneStore(File(context.applicationContext.filesDir, "device-tune"))
    }

    val contentResolver: android.content.ContentResolver get() = context.applicationContext.contentResolver

    val apiServerController: com.bigmoe.onedge.server.ApiServerController by lazy {
        com.bigmoe.onedge.server.ApiServerController(context.applicationContext, settingsDataStore)
    }

    /** adb test hook, see [com.bigmoe.onedge.server.ApiServerIntentHook]. No-op unless the intent carries its extras. */
    /** The app leaves the foreground: keep the running chat's context for a restart (no-op when unchanged or generating). */
    fun saveKvSnapshot() {
        appScope.launch(Dispatchers.IO) { runCatching { engineController.saveSnapshotNow() } }
    }

    fun handleApiServerIntent(intent: android.content.Intent?) {
        // MainActivity is exported, so any app could send these extras (set the key, switch authentication off...).
        // The hook therefore exists in debuggable builds only.
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        if (intent?.hasExtra(com.bigmoe.onedge.server.ApiServerIntentHook.EXTRA_ACTION) != true) return
        appScope.launch { com.bigmoe.onedge.server.ApiServerIntentHook.handle(intent, apiServerController, settingsDataStore) }
    }

    /** The notification's Stop button: persist "off" in the app-wide scope (the service's own scope dies with the service). */
    fun disableApiServer() {
        appScope.launch { apiServerController.setEnabled(false) }
    }

    /** Called once from Application.onCreate: brings the local API server back if it was left enabled. */
    fun startApiServerIfEnabled() {
        appScope.launch { apiServerController.startIfEnabled() }
    }

    /** Called once from Application.onCreate: keeps the engine on the CPU cores chosen in Settings (or the default). */
    fun followCpuCoreSetting() {
        appScope.launch {
            var applied = 0L to 0L
            settingsDataStore.settingsFlow.collect { s ->
                val masks = com.bigmoe.onedge.core.CpuTopology.effective(s.cpuMask) to
                    com.bigmoe.onedge.core.CpuTopology.effective(s.cpuMaskPrefill)
                if (masks != applied) {
                    engineController.setCpuMasks(masks.first, masks.second)
                    applied = masks
                }
            }
        }
    }

    /** Called once from Application.onCreate: every model that finishes loading moves to the top of the model list. */
    fun trackModelUse() {
        appScope.launch {
            engineController.state.collect { s ->
                if (s is com.bigmoe.onedge.core.EngineState.Ready) runCatching { modelManager.markUsed(s.info.path) }
            }
        }
    }

    /** Called once from Application.onCreate: honours "load the last model on app start". */
    fun autoLoadLastModelIfEnabled() {
        appScope.launch {
            val s = settingsDataStore.settingsFlow.first()
            // "Restart app and load again" (a failed load): that model, even with autoload off.
            val afterRestart = com.bigmoe.onedge.core.AppRestart.takePendingLoad(context)?.takeIf { File(it).isFile }
            if (afterRestart != null) {
                engineController.setCpuMasks(
                    com.bigmoe.onedge.core.CpuTopology.effective(s.cpuMask),
                    com.bigmoe.onedge.core.CpuTopology.effective(s.cpuMaskPrefill)
                )
                val projector = modelManager.mmprojForModel(afterRestart)
                engineController.loadModel(afterRestart, s.toLoadConfig(), projector, modelManager.draftForModel(afterRestart))
                return@launch
            }
            if (s.autoLoadLastModel && com.bigmoe.onedge.core.RemoteServer.isRemotePath(s.lastModelPath)) {
                engineController.loadModel(s.lastModelPath, s.toLoadConfig())
                return@launch
            }
            if (s.autoLoadLastModel && s.lastModelPath.isNotBlank() && File(s.lastModelPath).isFile) {
                // Before the load, so its threads start on those cores.
                engineController.setCpuMasks(
                    com.bigmoe.onedge.core.CpuTopology.effective(s.cpuMask),
                    com.bigmoe.onedge.core.CpuTopology.effective(s.cpuMaskPrefill)
                )
                val projector = modelManager.mmprojForModel(s.lastModelPath)
                    ?: s.lastMmprojPath.takeIf { it.isNotBlank() && File(it).isFile }
                // Passed whenever attached: the engine controller uses it only when the mode for this model is MTP.
                val draftPath = modelManager.draftForModel(s.lastModelPath)
                engineController.loadModel(s.lastModelPath, s.toLoadConfig(), projector, draftPath)
            }
        }
    }
}
