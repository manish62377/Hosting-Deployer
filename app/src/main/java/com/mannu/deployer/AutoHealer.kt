package com.mannu.deployer

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logs terminal/build/auto-heal activity separately from the hosted server's app.log,
 * and diagnoses common failures with safe automatic retry/fix suggestions.
 */
object AutoHealer {
    private const val MAX_LOG_BYTES = 250_000L
    private const val TERMINAL_LOG = "terminal.log"
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    data class Diagnosis(
        val code: String,
        val summary: String,
        val reply: String,
        val canRetry: Boolean = false,
        val retryHint: String? = null,
        val backoffMs: Long = 1500L,
    )

    private val PY_ALIASES = mapOf(
        "cv2" to "opencv-python",
        "pil" to "pillow",
        "yaml" to "pyyaml",
        "bs4" to "beautifulsoup4",
        "dotenv" to "python-dotenv",
        "sklearn" to "scikit-learn",
        "jwt" to "pyjwt",
        "crypto" to "pycryptodome",
        "flask_cors" to "flask-cors",
        "dateutil" to "python-dateutil",
    )

    @Synchronized
    fun logTerminal(filesDir: File, tag: String, message: String) {
        try {
            val f = File(filesDir, TERMINAL_LOG)
            if (f.exists() && f.length() > MAX_LOG_BYTES) {
                val tail = runCatching { f.readLines().takeLast(200).joinToString("\n") + "\n" }.getOrDefault("")
                f.writeText("[log rotated]\n$tail")
            }
            val ts = timeFmt.format(Date())
            val lines = message.trimEnd().lines()
            val formatted = if (lines.size == 1) {
                "[$ts] [$tag] ${lines[0]}\n"
            } else {
                lines.joinToString("\n", postfix = "\n") { "[$ts] [$tag] $it" }
            }
            f.appendText(formatted)
        } catch (_: Throwable) {}
    }

    fun readTerminalLog(filesDir: File, maxLines: Int = 250): List<String> =
        runCatching { File(filesDir, TERMINAL_LOG).readLines().takeLast(maxLines) }.getOrDefault(emptyList())

    fun clearTerminalLog(filesDir: File) {
        runCatching { File(filesDir, TERMINAL_LOG).writeText("") }
    }

    fun diagnose(output: String, exitCode: Int): Diagnosis {
        val text = output.lowercase(Locale.ROOT)

        // 1. Port already in use
        if ("eaddrinuse" in text || "address already in use" in text) {
            return Diagnosis(
                code = "PORT_BUSY",
                summary = "Port 8080 pehle se use mein hai.",
                reply = "Auto-fix: Purana server process band karke retry kiya ja raha hai.",
                canRetry = true,
                retryHint = "STOP_STALE_PORT",
                backoffMs = 1000L,
            )
        }

        // 2. Node missing package
        Regex("""Cannot find module ['"]([^'"]+)['"]""").find(output)?.let { m ->
            val mod = m.groupValues[1]
            if (!mod.startsWith(".") && !mod.startsWith("/")) {
                val pkg = if (mod.startsWith("@")) {
                    mod.split("/").take(2).joinToString("/")
                } else {
                    mod.substringBefore("/")
                }
                return Diagnosis(
                    code = "NODE_MISSING_MODULE",
                    summary = "Node package '$pkg' missing hai.",
                    reply = "Auto-fix: '$pkg' install karke server dubara start karna chahiye (npm install $pkg).",
                    canRetry = true,
                    retryHint = "NPM_INSTALL:$pkg",
                    backoffMs = 1000L,
                )
            }
            return Diagnosis(
                code = "NODE_MISSING_FILE",
                summary = "Local file '$mod' repo mein nahi mili.",
                reply = "Check karein ki start script ya require path sahi hai aur file ZIP/GitHub repo mein मौजूद hai.",
                canRetry = false,
            )
        }

        // 3. Python missing module
        Regex("""ModuleNotFoundError:\s*No module named ['"]([^'"]+)['"]""").find(output)?.let { m ->
            val rawMod = m.groupValues[1].substringBefore(".")
            val pkg = PY_ALIASES[rawMod.lowercase(Locale.ROOT)] ?: rawMod
            return Diagnosis(
                code = "PY_MISSING_MODULE",
                summary = "Python module '$rawMod' missing hai.",
                reply = "Auto-fix: PyPI package '$pkg' install karke retry kiya jayega.",
                canRetry = true,
                retryHint = "PIP_INSTALL:$pkg",
                backoffMs = 1000L,
            )
        }

        // 4. npm peer dependency / lockfile mismatch
        if ("eresolve" in text || "peer dep" in text || "unable to resolve dependency tree" in text) {
            return Diagnosis(
                code = "NPM_ERESOLVE",
                summary = "npm peer dependency conflict mila.",
                reply = "Auto-fix: '--legacy-peer-deps' ke saath retry kiya ja raha hai.",
                canRetry = true,
                retryHint = "NPM_LEGACY_PEER_DEPS",
                backoffMs = 1200L,
            )
        }
        if ("npm ci" in text || "in sync with" in text || "missing:" in text && "package-lock" in text) {
            return Diagnosis(
                code = "NPM_LOCK_MISMATCH",
                summary = "package-lock.json mismatch mila.",
                reply = "Auto-fix: 'npm ci' ki jagah 'npm install --legacy-peer-deps' se retry.",
                canRetry = true,
                retryHint = "NPM_LEGACY_PEER_DEPS",
                backoffMs = 1000L,
            )
        }

        // 5. Native build / script failure
        if ("failed building wheel" in text || "no pure-python wheel" in text || "node-gyp" in text) {
            return Diagnosis(
                code = "NATIVE_BUILD_UNSUPPORTED",
                summary = "Native C/C++/Rust compilation required hai.",
                reply = "Android sandbox (targetSdk 34) mein compiler (gcc/node-gyp) available nahi hai. `--prefer-binary` ya pure-JS/pure-Python alternative use karein.",
                canRetry = false,
            )
        }

        // 6. Transient network errors
        if (listOf("etimedout", "econnreset", "enotfound", "eai_again", "socket hang up", "network is unreachable", "timed out", "http 502", "http 503", "http 504").any { it in text }) {
            return Diagnosis(
                code = "NETWORK_TRANSIENT",
                summary = "Network timeout ya temporary server error.",
                reply = "Auto-retry: Thodi der ruk kar command dubara chalayi ja rahi hai.",
                canRetry = true,
                retryHint = "RETRY_SAME",
                backoffMs = 2500L,
            )
        }

        // 7. Syntax / code errors
        if ("syntaxerror" in text || "indentationerror" in text || "referenceerror" in text) {
            val line = output.lines().firstOrNull {
                it.contains("Error", ignoreCase = true)
            }?.take(140).orEmpty()
            return Diagnosis(
                code = "CODE_ERROR",
                summary = "Code mein syntax/runtime error hai.",
                reply = "Auto-retry se yeh theek nahi hoga. Error: $line",
                canRetry = false,
            )
        }

        // 8. Permission denied / missing binary
        if ("permission denied" in text || "eacces" in text) {
            return Diagnosis(
                code = "PERMISSION_DENIED",
                summary = "Permission denied error mila.",
                reply = "Android app sandbox sirf app ke apne filesDir/cacheDir ke andar read/write allow karta hai; binaries sirf nativeLibraryDir se chal sakte hain.",
                canRetry = false,
            )
        }
        if ("not found" in text && exitCode == 127) {
            return Diagnosis(
                code = "CMD_NOT_FOUND",
                summary = "Command Android built-in shell mein available nahi hai.",
                reply = "Built-in commands: help, status, ls, pwd, cat, env, diag, clear, aur standard /system/bin/sh commands.",
                canRetry = false,
            )
        }

        // 9. Timeout
        if (exitCode == 124 || "watchdog timeout" in text) {
            return Diagnosis(
                code = "TIMEOUT",
                summary = "Command time limit par ruk gayi (possible interactive prompt ya hang).",
                reply = "Auto-reply: Command ko safely terminate kiya gaya. Interactive prompt wale commands se bachein (e.g. -y / --no-input use karein).",
                canRetry = false,
            )
        }

        // 10. Generic fallback
        val snippet = output.lines().lastOrNull { it.isNotBlank() }?.take(160).orEmpty()
        return Diagnosis(
            code = if (exitCode == 0) "OK" else "UNKNOWN_ERROR",
            summary = if (exitCode == 0) "Command successfully complete hui." else "Command exit code $exitCode ke saath fail hui.",
            reply = if (exitCode == 0) "OK" else "Detail: ${snippet.ifBlank { "No output" }}. Server Logs aur Terminal Logs dono check karein.",
            canRetry = false,
        )
    }
}
