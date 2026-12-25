package com.mannu.deployer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.concurrent.atomic.AtomicInteger

/** Sends commands to Termux using its documented RUN_COMMAND API. */
object TermuxBridge {
    const val TERMUX_PACKAGE = "com.termux"
    private const val ACTION_RUN = "com.termux.RUN_COMMAND"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val PATH = "com.termux.RUN_COMMAND_PATH"
    private const val ARGS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val STDIN = "com.termux.RUN_COMMAND_STDIN"
    private const val WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val PENDING = "com.termux.RUN_COMMAND_PENDING_INTENT"
    private const val RESULT_BUNDLE = "result"
    private const val BUNDLE_STDOUT = "stdout"
    private const val BUNDLE_STDERR = "stderr"
    private const val BUNDLE_EXIT = "exitCode"
    private val ids = AtomicInteger(4100)

    data class DispatchResult(val accepted: Boolean, val message: String)

    fun isInstalled(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }
        true
    } catch (_: Exception) { false }

    fun startRepository(context: Context, repositoryUrl: String): DispatchResult {
        val url = repositoryUrl.trim()
        if (!url.matches(Regex("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:\\.git)?/?"))) {
            return DispatchResult(false, "Use a public HTTPS GitHub repository URL")
        }
        val script = context.assets.open("termux/bootstrap_repo.sh").bufferedReader().use { it.readText() }
        return dispatch(context, script, arrayOf("-s", "--", url), "Clone and build repository")
    }

    fun stopServer(context: Context): DispatchResult {
        val script = context.assets.open("termux/bootstrap_repo.sh").bufferedReader().use { it.readText() }
        return dispatch(context, script, arrayOf("-s", "--", "--stop"), "Stop Termux project server")
    }

    private fun dispatch(context: Context, stdin: String, args: Array<String>, label: String): DispatchResult {
        if (!isInstalled(context)) return DispatchResult(false, "Termux is not installed")
        val id = ids.incrementAndGet()
        val callback = Intent(context, TermuxResultReceiver::class.java).apply { action = "com.mannu.deployer.TERMUX_RESULT"; putExtra("execution_id", id) }
        val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pending = PendingIntent.getBroadcast(context, id, callback, flags)
        val intent = Intent(ACTION_RUN).apply {
            setClassName(TERMUX_PACKAGE, SERVICE)
            putExtra(PATH, "/data/data/com.termux/files/usr/bin/bash")
            putExtra(ARGS, args)
            putExtra(STDIN, stdin)
            putExtra(WORKDIR, "/data/data/com.termux/files/home")
            putExtra(BACKGROUND, true)
            putExtra(PENDING, pending)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", label)
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Hosting Deployer optional Termux engine")
        }
        return try {
            context.startService(intent)
            DispatchResult(true, "Command sent to Termux")
        } catch (e: Exception) {
            pending.cancel()
            DispatchResult(false, "Could not start Termux: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    internal fun readResult(intent: Intent): Triple<Int, String, String> {
        val bundle = intent.getBundleExtra(RESULT_BUNDLE)
        if (bundle == null) return Triple(-1, "Termux returned no result bundle", "")
        val exit = bundle.getInt(BUNDLE_EXIT, -1)
        val stdout = bundle.getString(BUNDLE_STDOUT, "").orEmpty().takeLast(1200)
        val stderr = bundle.getString(BUNDLE_STDERR, "").orEmpty().takeLast(800)
        return Triple(exit, stdout, stderr)
    }
}
