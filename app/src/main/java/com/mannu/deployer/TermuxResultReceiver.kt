package com.mannu.deployer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives bounded RUN_COMMAND results; only compact status is persisted for the UI. */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (exit, stdout, stderr) = TermuxBridge.readResult(intent)
        val prefs = context.getSharedPreferences("termux_engine", Context.MODE_PRIVATE)
        val marker = Regex("HD_STATUS\\|([A-Z_]+)\\|([^\\r\\n]*)").findAll(stdout).lastOrNull()
        val markerStatus = marker?.groupValues?.getOrNull(1)
        val markerValue = marker?.groupValues?.getOrNull(2).orEmpty()
        val status = when {
            markerStatus == "READY" && exit == 0 -> "READY"
            markerStatus == "STOPPED" -> "STOPPED"
            markerStatus == "ERROR" || exit != 0 -> "ERROR"
            else -> "STOPPED"
        }
        val compact = when {
            status == "READY" -> "Server ready"
            status == "ERROR" -> (markerValue.ifBlank { stderr.ifBlank { stdout } }).take(180)
            status == "STOPPED" -> "Stopped"
            else -> "Finished"
        }
        prefs.edit()
            .putString("status", status)
            .putString("message", compact)
            .putString("url", if (status == "READY") markerValue else prefs.getString("url", ""))
            .putInt("exit", exit)
            .apply()
    }
}
