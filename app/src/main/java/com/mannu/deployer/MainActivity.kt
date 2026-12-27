package com.mannu.deployer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.zip.ZipInputStream

private const val URL8080 = "http://localhost:8080"

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val p by lazy { getSharedPreferences("p", 0) }
    private val light by lazy { p.getBoolean("light", false) }
    private val fg get() = if (light) Color.BLACK else Color.WHITE
    private val bg get() = if (light) Color.WHITE else Color.BLACK
    private val subFg get() = if (light) Color.DKGRAY else Color.LTGRAY

    private lateinit var badge: TextView
    private lateinit var power: Switch
    private lateinit var autoRetrySwitch: Switch
    private lateinit var serverPreview: TextView
    private lateinit var termPreview: TextView
    private lateinit var serverLogs: TextView
    private lateinit var termLogs: TextView
    private lateinit var termOutput: TextView
    private lateinit var serverLogScroll: ScrollView
    private lateinit var termLogScroll: ScrollView
    private lateinit var termOutputScroll: ScrollView
    private lateinit var result: TextView

    private var logMode = 0 // 0 = Server Logs, 1 = Terminal Logs
    private var syncing = false
    private var asked = 0L

    private fun file(n: String) = File(filesDir, n)
    private fun autoRetry() = p.getBoolean("auto_retry", true)
    private fun text(s: String, size: Float = 14f, color: Int = fg) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); setPadding(0, 8, 0, 8)
    }
    private fun mono(s: String = "", size: Float = 11f) = TextView(this).apply {
        text = s; textSize = size; setTextColor(fg); typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
        setPadding(0, 6, 0, 6)
    }
    private fun button(s: String, f: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; setOnClickListener { f() }
    }
    private fun input(hint: String) = EditText(this).apply {
        this.hint = hint; setSingleLine(); setTextColor(fg); setHintTextColor(Color.GRAY)
    }
    private fun page(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(28, 20, 28, 20); v.forEach { addView(it) }
    }
    private fun scroll(v: View) = ScrollView(this).apply { addView(v) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun copy(s: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("t", s))
        toast("Copied")
    }
    private fun browse(u: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } }

    private fun start() {
        if (!file("project").isDirectory) return toast("Load a GitHub repo or ZIP in Deploy tab first")
        asked = SystemClock.elapsedRealtime()
        file("npm_retry").delete()
        file("auto_install_pkg").delete()
        startForegroundService(Intent(this, NodeService::class.java).putExtra("auto_retry", autoRetry()))
    }

    private fun stop() {
        asked = 0
        file("state").writeText("STOPPED 0")
        InAppTerminal.stopCurrent(filesDir)
        startService(Intent(this, NodeService::class.java).setAction("STOP"))
    }

    private fun status(): String {
        val s = runCatching { file("state").readText().trim().split(" ") }.getOrDefault(listOf("STOPPED", "0"))
        val code = s.getOrElse(0) { "STOPPED" }
        val pid = s.getOrElse(1) { "0" }
        val alive = pid != "0" && File("/proc/$pid").exists()
        if (code == "ERROR") return "Error"
        if (code == "BUILT") return "Built"
        if (code == "RETRY") return "Retrying"
        if (!alive) return "Stopped"
        val open = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", 8080), 300) } }.isSuccess
        return if (open && code == "STARTING") "Running" else "Building"
    }

    private val poll = object : Runnable {
        override fun run() {
            Thread {
                val s = status()
                val sLines = runCatching { file("app.log").readLines().takeLast(220) }.getOrDefault(emptyList())
                val tLines = AutoHealer.readTerminalLog(filesDir, 220)
                runOnUiThread {
                    if (s == "Built" && asked > 0) {
                        // NodeService auto-restarts itself; fallback trigger only if user just hit Start
                        startForegroundService(Intent(this@MainActivity, NodeService::class.java).putExtra("auto_retry", autoRetry()))
                    }
                    badge.text = "● $s"
                    badge.setTextColor(
                        Color.parseColor(
                            when (s) {
                                "Running" -> "#16A34A"
                                "Building", "Built", "Retrying" -> "#D97706"
                                "Error" -> "#DC2626"
                                else -> "#808080"
                            },
                        ),
                    )
                    syncing = true
                    power.isChecked = s in listOf("Running", "Building", "Built", "Retrying")
                    syncing = false

                    serverPreview.text = sLines.takeLast(4).joinToString("\n").ifBlank { "(no server logs yet)" }
                    termPreview.text = tLines.takeLast(4).joinToString("\n").ifBlank { "(no terminal logs yet)" }

                    val sAll = sLines.joinToString("\n").ifBlank { "(server log is empty)" }
                    if (serverLogs.text.toString() != sAll) {
                        serverLogs.text = sAll
                        serverLogScroll.post { serverLogScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                    val tAll = tLines.joinToString("\n").ifBlank { "(terminal log is empty)" }
                    if (termLogs.text.toString() != tAll) {
                        termLogs.text = tAll
                        termLogScroll.post { termLogScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                    if (termOutput.text.toString() != tAll) {
                        termOutput.text = tAll
                        termOutputScroll.post { termOutputScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                }
            }.start()
            ui.postDelayed(this, 1200)
        }
    }

    private fun unzip(src: InputStream) {
        val tmp = file("incoming"); tmp.deleteRecursively(); tmp.mkdirs()
        AutoHealer.logTerminal(filesDir, "DEPLOY", "Extracting repository archive...")
        ZipInputStream(src).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val out = File(tmp, e.name)
                require(out.canonicalPath.startsWith(tmp.canonicalPath + "/")) { "Unsafe ZIP" }
                if (e.isDirectory) out.mkdirs()
                else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) } }
            }
        }
        val kids = tmp.listFiles().orEmpty()
        val root = if (kids.size == 1 && kids[0].isDirectory) kids[0] else tmp
        val node = File(root, "package.json").exists()
        val py = File(root, "requirements.txt").exists() ||
            File(root, "pyproject.toml").exists() ||
            root.listFiles().orEmpty().any { it.name.endsWith(".py") }
        require(node || py) { "No Node.js or Python project found in repository root" }
        file("project").deleteRecursively()
        file("pydeps").deleteRecursively()
        file("installed").delete()
        file("npm_retry").delete()
        file("auto_install_pkg").delete()
        require(root.renameTo(file("project"))) { "Could not save project" }
        tmp.deleteRecursively()
        val msg = if (node) "Node.js project ready (built-in engine). Turn Power ON in Home."
        else "Python project ready (built-in engine). Turn Power ON in Home."
        AutoHealer.logTerminal(filesDir, "DEPLOY", msg)
        runOnUiThread { result.text = msg }
    }

    private fun load(open: () -> InputStream) {
        stop()
        result.text = "Loading..."
        Thread {
            runCatching { unzip(open()) }.onFailure { err ->
                val msg = "Error: ${err.message}"
                AutoHealer.logTerminal(filesDir, "DIAG:DEPLOY_ERROR", msg)
                AutoHealer.logTerminal(filesDir, "REPLY", "Check repository URL, internet connection, or ZIP contents.")
                runOnUiThread { result.text = msg }
            }
        }.start()
    }

    private fun parse(s: String) =
        Regex("""(?:(?:https?://)?(?:www\.)?github\.com/|git@github\.com:)?([\w-]+)/([\w.-]+?)(?:\.git)?(?:/tree/([^?#]+?))?(?:/(?:blob|issues|pulls|releases|actions)[^?#]*)?/?(?:[?#].*)?""")
            .matchEntire(s.trim())?.destructured

    private fun download(link: String): InputStream {
        val (owner, name, ref) = parse(link)!!
        AutoHealer.logTerminal(filesDir, "DEPLOY", "Fetching GitHub repo: $owner/$name" + if (ref.isEmpty()) "" else " @$ref")
        var c = URL("https://api.github.com/repos/$owner/$name/zipball" + if (ref.isEmpty()) "" else "/$ref")
            .openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15000
        c.readTimeout = 30000
        p.getString("token", "")!!.let { if (it.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $it") }
        if (c.responseCode in 300..399) {
            c = URL(c.getHeaderField("Location")).openConnection() as HttpURLConnection
        }
        require(c.responseCode == 200) { "GitHub HTTP ${c.responseCode}" }
        return c.inputStream
    }

    private fun slug(s: String) = parse(s)?.let { (o, n, _) -> "$o/$n" }

    override fun onActivityResult(q: Int, r: Int, d: Intent?) {
        val u = d?.data ?: return
        load { contentResolver.openInputStream(u)!! }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.setBackgroundDrawable(ColorDrawable(bg))
        window.statusBarColor = bg
        window.navigationBarColor = bg
        if (light) {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }

        badge = text("● Stopped", 20f)
        serverPreview = mono("(no server logs yet)", 11f)
        termPreview = mono("(no terminal logs yet)", 11f)
        serverLogs = mono("")
        termLogs = mono("")
        termOutput = mono("")
        serverLogScroll = scroll(serverLogs)
        termLogScroll = scroll(termLogs)
        termOutputScroll = scroll(termOutput)
        result = text("")

        power = Switch(this).apply {
            text = "Server Power"
            textSize = 18f
            setTextColor(fg)
            setOnCheckedChangeListener { _, on -> if (!syncing) { if (on) start() else stop() } }
        }
        autoRetrySwitch = Switch(this).apply {
            text = "Auto-Retry & Auto-Fix"
            isChecked = autoRetry()
            setTextColor(fg)
            setOnCheckedChangeListener { _, on ->
                p.edit().putBoolean("auto_retry", on).apply()
                file("auto_retry").writeText(if (on) "1" else "0")
                AutoHealer.logTerminal(filesDir, "CONFIG", "Auto-Retry & Auto-Fix set to $on")
            }
        }

        // --- TAB 1: HOME ---
        val home = scroll(
            page(
                badge,
                power,
                text(URL8080, 19f),
                text("Single merged app · Built-in Node.js 18 + Python 3.11 + Linux Shell", 12f, subFg),
                LinearLayout(this).apply {
                    addView(button("Copy URL") { copy(URL8080) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(button("Open") { browse(URL8080) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(button("Restart") { stop(); ui.postDelayed({ start() }, 800) }, LinearLayout.LayoutParams(0, -2, 1f))
                },
                text("Recent Server Logs (app.log)", 13f, subFg),
                serverPreview,
                text("Recent Terminal & Auto-Fix Logs (terminal.log)", 13f, subFg),
                termPreview,
            ),
        )

        // --- TAB 2: DEPLOY ---
        val repo = input("https://github.com/owner/repo")
        val cloud = input("Your deployer repo: owner/repo-deployer").apply { setText(p.getString("cloud", "")) }
        val deploy = scroll(
            page(
                text("Load Public/Private GitHub Repository", 15f),
                repo,
                button("Load from GitHub & Prepare") {
                    val r = repo.text.toString()
                    if (parse(r) != null) load { download(r) } else toast("Enter a valid GitHub repository link")
                },
                button("Upload ZIP") { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("application/zip"), 1) },
                result,
                text("Cloud deploy (optional GitHub Actions)", 13f, subFg),
                cloud,
                button("Open deploy request on GitHub") {
                    val c = slug(cloud.text.toString())
                    val r = slug(repo.text.toString())
                    if (c != null && r != null) {
                        p.edit().putString("cloud", c).apply()
                        browse("https://github.com/$c/issues/new?title=" + Uri.encode("deploy: $r"))
                    } else toast("Fill both repository fields")
                },
            ),
        )

        // --- TAB 3: SEPARATE LOGS (Server vs Terminal) ---
        val serverLogPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                LinearLayout(this@MainActivity).apply {
                    addView(button("Copy Server Logs") { copy(serverLogs.text.toString()) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(button("Clear Server Logs") { file("app.log").writeText("") }, LinearLayout.LayoutParams(0, -2, 1f))
                },
            )
            addView(serverLogScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val termLogPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                LinearLayout(this@MainActivity).apply {
                    addView(button("Copy Terminal Logs") { copy(termLogs.text.toString()) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(button("Clear Terminal Logs") { AutoHealer.clearTerminalLog(filesDir) }, LinearLayout.LayoutParams(0, -2, 1f))
                },
            )
            addView(termLogScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val logsStack = FrameLayout(this).apply {
            addView(serverLogPane)
            addView(termLogPane)
        }
        fun selectLogMode(m: Int) {
            logMode = m
            serverLogPane.visibility = if (m == 0) View.VISIBLE else View.GONE
            termLogPane.visibility = if (m == 1) View.VISIBLE else View.GONE
        }
        val logsPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 12)
            addView(
                LinearLayout(this@MainActivity).apply {
                    addView(button("Server Logs") { selectLogMode(0) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(button("Terminal Logs") { selectLogMode(1) }, LinearLayout.LayoutParams(0, -2, 1f))
                },
            )
            addView(logsStack, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        selectLogMode(0)

        // --- TAB 4: BUILT-IN TERMINAL (NO EXTERNAL TERMUX NEEDED) ---
        val cmdInput = input("Enter shell command (e.g. ls, status, diag, env)")
        val quickRow = HorizontalScrollView(this).apply {
            addView(
                LinearLayout(this@MainActivity).apply {
                    listOf("status", "diag", "ls -la", "logs", "pwd", "uname -a", "help", "clear").forEach { c ->
                        addView(button(c) { InAppTerminal.runCommand(this@MainActivity, c, autoRetry()) })
                    }
                },
            )
        }
        val terminalPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 12)
            addView(text("Built-in Linux Terminal (auto-retry + auto-diagnosis)", 13f, subFg))
            addView(quickRow)
            addView(
                LinearLayout(this@MainActivity).apply {
                    addView(cmdInput, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(
                        button("Run") {
                            val c = cmdInput.text.toString().trim()
                            if (c.isNotEmpty()) {
                                cmdInput.setText("")
                                InAppTerminal.runCommand(this@MainActivity, c, autoRetry())
                            }
                        },
                    )
                    addView(button("Stop") { InAppTerminal.stopCurrent(filesDir) })
                },
            )
            addView(termOutputScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        // --- TAB 5: SETTINGS ---
        val token = input("GitHub token (private repos only)").apply {
            inputType = 129
            setText(p.getString("token", ""))
        }
        val settings = scroll(
            page(
                text("Automation", 15f),
                autoRetrySwitch,
                text("Theme", 15f),
                button(if (light) "Use Pure AMOLED Black" else "Use Pure White") {
                    p.edit().putBoolean("light", !light).apply(); recreate()
                },
                text("GitHub token", 15f),
                token,
                button("Save token") {
                    p.edit().putString("token", token.text.toString().trim()).apply(); toast("Saved")
                },
                text("Stored unencrypted in app storage. Run only code you trust.", 12f, subFg),
                text(
                    "About\nHosting Deployer v" +
                        packageManager.getPackageInfo(packageName, 0).versionName +
                        "\nSingle-app merged Node.js 18 + Python 3.11 + built-in POSIX shell.\nNo external Termux app required.",
                    13f,
                    subFg,
                ),
            ),
        )

        val pages = listOf(home, deploy, logsPage, terminalPage, settings)
        val body = FrameLayout(this).apply { pages.forEach { addView(it) } }
        fun select(n: Int) {
            pages.forEachIndexed { i, v -> v.visibility = if (i == n) View.VISIBLE else View.GONE }
            p.edit().putInt("tab", n).apply()
        }
        val nav = LinearLayout(this).apply {
            listOf("Home", "Deploy", "Logs", "Term", "Set").forEachIndexed { i, n ->
                addView(button(n) { select(i) }, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.logo) }, 104, 104)
            addView(text("Hosting Deployer", 19f))
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                fitsSystemWindows = true
                addView(header)
                addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(nav)
            },
        )
        select(p.getInt("tab", 0))
    }

    override fun onResume() {
        super.onResume()
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
    }
}
