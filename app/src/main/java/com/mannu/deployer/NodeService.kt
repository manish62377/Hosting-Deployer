package com.mannu.deployer
import android.app.*
import android.content.Intent
import android.os.*
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.zip.ZipFile

class NodeService : Service() {
  private external fun startNode(js: String)
  private var started = false
  override fun onBind(i: Intent?): IBinder? = null
  override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
    if (i?.action == "STOP") { quit(); return START_NOT_STICKY }
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("s", "Server", NotificationManager.IMPORTANCE_LOW))
    startForeground(1, Notification.Builder(this, "s").setSmallIcon(R.drawable.logo).setContentTitle("Hosting Deployer service is active").build())
    if (!started) {
      started = true
      File(filesDir, "state").writeText("STARTING ${Process.myPid()}")
      Thread(null, {
        try {
          if (File(filesDir, "project/package.json").exists()) {
            unpack()
            System.loadLibrary("node"); System.loadLibrary("bridge")
            startNode(File(filesDir, "runner/main.js").path)
          } else {
            if (!Python.isStarted()) Python.start(AndroidPlatform(this))
            Python.getInstance().getModule("runner").callAttr("run", filesDir.path)
          }
        } catch (e: Throwable) {
          File(filesDir, "app.log").appendText("ERROR: $e\n")
          File(filesDir, "state").writeText("ERROR 0")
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
      for (e in z.entries()) if (!e.isDirectory && e.name.startsWith("assets/runner/")) {
        val out = File(filesDir, e.name.removePrefix("assets/")); out.parentFile?.mkdirs()
        z.getInputStream(e).use { a -> out.outputStream().use { a.copyTo(it) } }
      }
    }
    mark.writeText(stamp)
  }
  private fun quit() { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); Process.killProcess(Process.myPid()) }
}
