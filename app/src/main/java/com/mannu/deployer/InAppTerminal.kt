package com.mannu.deployer

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * In-app Linux/POSIX shell runner inside Hosting Deployer itself — no external Termux app needed.
 * Logs every command, stdout/stderr, auto-diagnosis, retry, and auto-reply into terminal.log.
 */
object InAppTerminal {
    private const val DEFAULT_TIMEOUT_SEC = 120L
    private const val MAX_RETRIES = 2
    private val activeProcess = AtomicReference<Process?>(null)

    fun stopCurrent(filesDir: File) {
        activeProcess.getAndSet(null)?.let { proc ->
            runCatching { proc.destroyForcibly() }
            AutoHealer.logTerminal(filesDir, "TERM", "Running command stopped by user.")
        }
    }

    fun runCommand(
        context: Context,
        rawCommand: String,
        autoRetry: Boolean = true,
        onDone: ((Int, String) -> Unit)? = null,
    ) {
        val filesDir = context.filesDir
        val cmd = rawCommand.trim()
        if (cmd.isEmpty()) return

        Thread {
            val handled = handleBuiltin(filesDir, cmd)
            if (handled != null) {
                AutoHealer.logTerminal(filesDir, "CMD", "$ $cmd")
                AutoHealer.logTerminal(filesDir, "OUT", handled)
                onDone?.invoke(0, handled)
                return@Thread
            }

            var attempt = 0
            var lastExit = -1
            var lastOutput = ""
            while (attempt <= (if (autoRetry) MAX_RETRIES else 0)) {
                attempt++
                val tag = if (attempt == 1) "CMD" else "RETRY#$attempt"
                AutoHealer.logTerminal(filesDir, tag, "$ $cmd")
                val (exit, output) = execShell(context, cmd)
                lastExit = exit
                lastOutput = output

                if (output.isNotBlank()) {
                    AutoHealer.logTerminal(filesDir, "OUT", output.takeLast(4000))
                }

                if (exit == 0) {
                    AutoHealer.logTerminal(filesDir, "OK", "exit=0")
                    break
                }

                val diag = AutoHealer.diagnose(output, exit)
                AutoHealer.logTerminal(filesDir, "DIAG:${diag.code}", diag.summary)
                AutoHealer.logTerminal(filesDir, "REPLY", diag.reply)

                if (autoRetry && diag.canRetry && attempt <= MAX_RETRIES) {
                    Thread.sleep(diag.backoffMs * attempt)
                    continue
                }
                break
            }
            onDone?.invoke(lastExit, lastOutput)
        }.start()
    }

    private fun handleBuiltin(filesDir: File, cmd: String): String? {
        val lower = cmd.lowercase()
        return when {
            lower == "help" -> buildString {
                appendLine("Hosting Deployer Built-in Linux Terminal (no external Termux required)")
                appendLine("Commands:")
                appendLine("  status        - show server state, PID, port 8080")
                appendLine("  diag          - diagnose last error in app.log / terminal.log")
                appendLine("  logs          - tail last 30 lines of server app.log")
                appendLine("  clear         - clear terminal.log")
                appendLine("  ls / pwd / cat / env / df / ps / uname -a (Android POSIX shell)")
            }.trimEnd()
            lower == "clear" -> {
                AutoHealer.clearTerminalLog(filesDir)
                "Terminal logs cleared."
            }
            lower == "status" -> {
                val st = runCatching { File(filesDir, "state").readText().trim() }.getOrDefault("STOPPED 0")
                val hasProject = File(filesDir, "project").isDirectory
                val hasPkg = File(filesDir, "project/package.json").exists()
                val hasPy = File(filesDir, "project/requirements.txt").exists() ||
                    File(filesDir, "project/pyproject.toml").exists()
                val engine = when {
                    hasPkg -> "Node.js 18 + npm"
                    hasPy -> "Python 3.11 (Chaquopy)"
                    hasProject -> "Generic/Python"
                    else -> "No project loaded"
                }
                "State: $st | Engine: $engine | Port: 8080 | Dir: ${filesDir.path}"
            }
            lower == "logs" -> {
                val tail = runCatching { File(filesDir, "app.log").readLines().takeLast(30).joinToString("\n") }
                    .getOrDefault("(no app.log yet)")
                tail.ifBlank { "(app.log is empty)" }
            }
            lower == "diag" -> {
                val appTail = runCatching { File(filesDir, "app.log").readLines().takeLast(60).joinToString("\n") }
                    .getOrDefault("")
                val termTail = AutoHealer.readTerminalLog(filesDir, 40).joinToString("\n")
                val d = AutoHealer.diagnose("$appTail\n$termTail", if ("ERROR" in appTail) 1 else 0)
                "[${d.code}] ${d.summary}\n${d.reply}"
            }
            else -> null
        }
    }

    private fun execShell(context: Context, command: String): Pair<Int, String> {
        val filesDir = context.filesDir
        val projectDir = File(filesDir, "project")
        val workDir = if (projectDir.isDirectory) projectDir else filesDir
        val output = StringBuilder()

        return try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", command)
                .directory(workDir)
                .redirectErrorStream(true)
            pb.environment().apply {
                put("HOME", filesDir.path)
                put("TMPDIR", context.cacheDir.path)
                put("PORT", "8080")
                put("HOST", "127.0.0.1")
                put("CI", "1")
                put("GIT_TERMINAL_PROMPT", "0")
                put("PIP_NO_INPUT", "1")
                put("npm_config_yes", "true")
                put("TERM", "xterm-256color")
                put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir ?: "")
            }

            val proc = pb.start()
            activeProcess.set(proc)
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val readThread = Thread {
                try {
                    var line = reader.readLine()
                    while (line != null) {
                        synchronized(output) {
                            if (output.length < 16_000) output.appendLine(line)
                        }
                        line = reader.readLine()
                    }
                } catch (_: Throwable) {}
            }
            readThread.start()

            val finished = proc.waitFor(DEFAULT_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                readThread.join(1000)
                synchronized(output) { output.appendLine("[watchdog timeout after ${DEFAULT_TIMEOUT_SEC}s]") }
                return 124 to output.toString().trim()
            }
            readThread.join(1500)
            proc.exitValue() to output.toString().trim()
        } catch (e: Throwable) {
            -1 to "Shell execution error: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            activeProcess.set(null)
        }
    }
}
