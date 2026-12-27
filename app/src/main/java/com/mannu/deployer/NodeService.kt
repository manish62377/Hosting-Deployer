package com.mannu.deployer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.zip.ZipFile

class NodeService : Service() {
    private external fun startNode(js: String)
    private var started = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == "STOP") {
            AutoHealer.logTerminal(filesDir, "SERVICE", "Stop requested — shutting down server.")
            File(filesDir, "state").writeText("STOPPED 0")
            quit()
            return START_NOT_STICKY
        }

        val autoRetry = i?.getBooleanExtra("auto_retry", true) ?: true
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("s", "Server", NotificationManager.IMPORTANCE_LOW))
        startForeground(
            1,
            Notification.Builder(this, "s")
                .setSmallIcon(R.drawable.logo)
                .setContentTitle("Hosting Deployer active")
                .setContentText("http://127.0.0.1:8080")
                .build(),
        )

        if (!started) {
            started = true
            File(filesDir, "state").writeText("STARTING ${Process.myPid()}")
            File(filesDir, "auto_retry").writeText(if (autoRetry) "1" else "0")
            AutoHealer.logTerminal(filesDir, "SERVICE", "Starting built-in engine (PID ${Process.myPid()}, autoRetry=$autoRetry)")

            Thread(null, {
                try {
                    if (File(filesDir, "project/package.json").exists()) {
                        unpack()
                        System.loadLibrary("node")
                        System.loadLibrary("bridge")
                        // Node runs single-session build + auto-retry + start; if npm exit triggers process restart,
                        // MainActivity also sees RETRY/BUILT cleanly.
                        startNode(File(filesDir, "runner/main.js").path)
                    } else {
                        if (!Python.isStarted()) Python.start(AndroidPlatform(this))
                        Python.getInstance().getModule("runner").callAttr("run", filesDir.path)
                    }
                } catch (e: Throwable) {
                    val msg = e.message ?: e.javaClass.simpleName
                    File(filesDir, "app.log").appendText("ERROR: $msg\n")
                    AutoHealer.logTerminal(filesDir, "ERROR", "Service crash: $msg")
                    val diag = AutoHealer.diagnose(msg, 1)
                    AutoHealer.logTerminal(filesDir, "DIAG:${diag.code}", diag.summary)
                    AutoHealer.logTerminal(filesDir, "REPLY", diag.reply)
                    File(filesDir, "state").writeText("ERROR 0")
                }

                // After Node exits during npm build/retry/auto-heal, re-launch cleanly inside the same app
                val st = runCatching { File(filesDir, "state").readText().split(" ")[0] }.getOrDefault("")
                if (st == "BUILT" || st == "RETRY") {
                    AutoHealer.logTerminal(filesDir, "SERVICE", "Restarting engine automatically (state=$st)...")
                    val again = Intent(applicationContext, NodeService::class.java)
                        .putExtra("auto_retry", autoRetry)
                    runCatching { startForegroundService(again) }
                    runCatching { Thread.sleep(300) }
                }
                quit()
            }, "node", 4L shl 20).start()
        }
        return START_NOT_STICKY
    }

    private fun unpack() {
        val mark = File(filesDir, "runnerStamp")
        val stamp = packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
        if (mark.exists() && mark.readText() == stamp) return
        ZipFile(applicationInfo.sourceDir).use { z ->
            for (e in z.entries()) {
                if (!e.isDirectory && e.name.startsWith("assets/runner/")) {
                    val out = File(filesDir, e.name.removePrefix("assets/"))
                    out.parentFile?.mkdirs()
                    z.getInputStream(e).use { a -> out.outputStream().use { a.copyTo(it) } }
                }
            }
        }
        mark.writeText(stamp)
    }

    private fun quit() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        Process.killProcess(Process.myPid())
    }
}
