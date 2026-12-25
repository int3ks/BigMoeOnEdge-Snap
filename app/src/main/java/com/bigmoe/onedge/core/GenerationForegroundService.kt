package com.bigmoe.onedge.core

import android.app.*
import android.content.*
import android.os.*
import androidx.core.app.NotificationCompat
import com.bigmoe.onedge.MainActivity
import com.bigmoe.onedge.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

/**
 * Foreground-service shell required while a native generation continues off-screen.
 *
 * It ends itself when the generation does, and only itself ends it: stopping a service whose start Android has queued
 * but not delivered yet (the next answer starting right after one ended) makes Android end the whole app
 * ("did not then call Service.startForeground()"). So nobody calls stopService, and [finish] stops with the newest
 * start id, which Android ignores when a newer start is waiting.
 */
class GenerationForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observeJob: Job? = null
    private var lastNotificationAt = 0L
    private var lastNotifiedTokens = -1
    private var wakeLock: PowerManager.WakeLock? = null

    private var lastStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val manager = (application as com.bigmoe.onedge.OnEdgeApplication).container.generationManager
        if (intent?.action == ACTION_STOP) {
            manager.stop()
            finish(manager) // a notification left over after the answer started the service only for this
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        startForeground(NOTIFICATION_ID, notification("Generating…", id))
        acquireWakeLock()
        if (observeJob?.isActive != true) {
            observeJob = scope.launch {
                manager.state.collectLatest { state ->
                    if (!state.active) withContext(Dispatchers.Main) { finish(manager) } else updateNotification(state)
                }
            }
        } else finish(manager) // the generation may have ended before this start arrived
        return START_NOT_STICKY
    }

    /** Main thread, like [onStartCommand], so the two never overlap. A generation that runs by now keeps the service. */
    private fun finish(manager: GenerationManager) {
        if (manager.state.value.active) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    private fun updateNotification(state: GenerationManager.State) {
        val now = System.currentTimeMillis()
        val tokenChangedEnough = state.generatedTokens >= 0 && (lastNotifiedTokens < 0 || state.generatedTokens - lastNotifiedTokens >= 16)
        if (now - lastNotificationAt < 1000L && !tokenChangedEnough) return
        lastNotificationAt = now
        lastNotifiedTokens = state.generatedTokens

        val total = state.elapsedMs / 1000
        val elapsed = when {
            total >= 3600 -> "${total / 3600}h %02dm %02ds".format((total / 60) % 60, total % 60)
            total >= 60 -> "${total / 60}m %02ds".format(total % 60)
            else -> "%.1f s".format(state.elapsedMs / 1000.0)
        }
        val progress = if (state.generatedTokens > 0) "${state.generatedTokens} tokens • " else ""
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification("$progress$elapsed", state.sessionId.orEmpty(), state.chatTitle))
    }

    private fun notification(text: String, sessionId: String, title: String = "") = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_generation)
        .setContentTitle("BigMoeOnEdge² • Generating")
        .setContentText(text)
        .setSubText(if (title.isBlank()) sessionId else "Chat: $title")
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentIntent(PendingIntent.getActivity(this, sessionId.hashCode(), Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, sessionId)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        // Stops the answer like the Stop button in the chat; the service ends itself when the generation does.
        .addAction(0, t("Stop"), PendingIntent.getService(this, 1, Intent(this, GenerationForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        .build()

    /**
     * A foreground service keeps the process alive but NOT the CPU: once the screen is off and nothing holds a wake
     * lock the device suspends and every thread, including the generation, is frozen until it wakes again. A partial
     * wake lock for the length of the generation is what makes "generation continues in the background" true.
     * The timeout is only a safety net against a lock that is never released.
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BigMoeOnEdge:generation").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MAX_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onDestroy() { observeJob?.cancel(); scope.cancel(); releaseWakeLock(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        const val ACTION_STOP = "com.bigmoe.onedge.STOP_GENERATION"
        const val CHANNEL_ID = "generation"
        const val NOTIFICATION_ID = 4107
        private const val WAKE_LOCK_MAX_MS = 6L * 60 * 60 * 1000
        fun start(context: Context, sessionId: String) {
            ensureChannel(context)
            val i = Intent(context, GenerationForegroundService::class.java).putExtra(EXTRA_SESSION_ID, sessionId)
            // Android 12+ refuses the start while the app is in the background (a queued message going out by itself):
            // the answer then runs without this notification; ModelLoadedService keeps the process up.
            runCatching { if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i) }
                .onFailure { LogFiles.note("generation service not started: ${it.message}") }
        }
        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "AI generation", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows active BigMoeOnEdge² generations"
            })
        }
    }
}
