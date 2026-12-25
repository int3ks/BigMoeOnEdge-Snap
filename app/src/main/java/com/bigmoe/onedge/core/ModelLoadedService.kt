package com.bigmoe.onedge.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.bigmoe.onedge.MainActivity
import com.bigmoe.onedge.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A foreground service for as long as a model is loaded: a permanent notification shows the model and the app's
 * memory (resident + in zram) and has an Unload button. Being a foreground service also raises the process's
 * priority, so Android ends the app (and with it the loaded model) much later when it is in the background.
 * It holds no wake lock: an idle model needs no CPU; a running answer has GenerationForegroundService for that.
 * Started by [follow] from the engine state; it ends itself when no model is loaded any more, never by stopService
 * (see [GenerationForegroundService]: a load that fails at once would end the app).
 */
class ModelLoadedService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ticker: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private var lastStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val engine = (application as com.bigmoe.onedge.OnEdgeApplication).container.engineController
        if (intent?.action == ACTION_UNLOAD) {
            scope.launch { runCatching { engine.unload() } }
            finish(engine) // a notification left over without a model started the service only for this
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, build(engine.state.value))
        if (ticker?.isActive != true) ticker = scope.launch {
            engine.state.collectLatest { s ->
                while (holdsModel(s)) { // until the next state cancels this block
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, build(s))
                    delay(5000)
                }
                withContext(Dispatchers.Main) { finish(engine) }
            }
        } else finish(engine) // the model may be gone again before this start arrived
        return START_NOT_STICKY
    }

    /** Main thread, like [onStartCommand]. A model that is loading or loaded by now keeps the service. */
    private fun finish(engine: EngineController) {
        if (holdsModel(engine.state.value)) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun build(s: EngineState): Notification {
        ensureChannel(this)
        val name = when (s) {
            is EngineState.Ready -> s.info.name
            is EngineState.Loading -> java.io.File(s.path).name
            else -> ""
        }
        val rss = MemoryWatch.appRssMb()
        val swap = MemoryWatch.ownSwapMb()
        val free = MemoryWatch.now.value?.freeMb ?: -1L
        val mem = buildList {
            if (rss >= 0) add("App ${rss} MiB in RAM")
            if (swap > 0) add("$swap MiB in zram")
            if (free >= 0) add("$free MiB free")
        }.joinToString(" · ")
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val unload = PendingIntent.getService(this, 1, Intent(this, ModelLoadedService::class.java).setAction(ACTION_UNLOAD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_generation)
            .setContentTitle(if (s is EngineState.Loading) t("Loading model") else t("Model loaded"))
            .setContentText(name)
            .setSubText(mem)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (mem.isBlank()) name else "$name\n$mem"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(0, t("Unload"), unload)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "model_loaded"
        const val NOTIFICATION_ID = 4108
        const val ACTION_UNLOAD = "com.bigmoe.onedge.UNLOAD_MODEL"

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Loaded model", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows the loaded model and the app's memory while a model is loaded"
                setShowBadge(false)
            })
        }

        private fun holdsModel(s: EngineState) = s is EngineState.Ready || s is EngineState.Loading

        /**
         * Starts the service when a model starts loading or is ready; it stops itself when none is. Starting a foreground
         * service from the background can be refused (Android 12+); the next state change in the foreground retries.
         */
        fun follow(context: Context, state: kotlinx.coroutines.flow.StateFlow<EngineState>, scope: CoroutineScope) {
            val app = context.applicationContext
            scope.launch {
                var on = false
                state.collect { s ->
                    val want = holdsModel(s)
                    if (want && !on) {
                        on = runCatching {
                            ensureChannel(app)
                            val i = Intent(app, ModelLoadedService::class.java)
                            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
                        }.isSuccess
                    } else if (!want) on = false // the service sees the same state and ends itself
                }
            }
        }
    }
}
