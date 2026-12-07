package com.bigmoe.onedge.core

import android.content.Context
import android.content.Intent

/**
 * "Restart app" after a failed load: a fresh process is what "Force stop" gives — NPU (FastRPC) mappings and native
 * state of the old process are gone. No model is loaded afterwards; the user loads it again.
 */
object AppRestart {
    fun restart(context: Context) {
        val app = context.applicationContext
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return
        // A new task for the launcher activity; the system starts a new process for it once this one is gone.
        app.startActivity(Intent.makeRestartActivityTask(launch.component))
        Runtime.getRuntime().exit(0)
    }
}
