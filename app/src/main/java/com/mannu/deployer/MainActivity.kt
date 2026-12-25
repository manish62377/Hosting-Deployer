package com.mannu.deployer
import android.app.Activity
import android.content.*
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.*
import android.view.*
import android.widget.*
import java.io.File
import java.io.InputStream
import java.net.*
import java.util.zip.ZipInputStream

private const val URL8080 = "http://localhost:8080"

class MainActivity : Activity() {
  private val ui = Handler(Looper.getMainLooper())
  private val p by lazy { getSharedPreferences("p", 0) }
  private val light by lazy { p.getBoolean("light", false) }
  private val fg get() = if (light) Color.BLACK else Color.WHITE
  private val bg get() = if (light) Color.WHITE else Color.BLACK
  private lateinit var badge: TextView; private lateinit var power: Switch
  private lateinit var preview: TextView; private lateinit var logs: TextView
  private lateinit var logScroll: ScrollView; private lateinit var result: TextView
  private var syncing = false; private var asked = 0L

  private fun file(n: String) = File(filesDir, n)
  private fun text(s: String, size: Float = 15f) = TextView(this).apply { text = s; textSize = size; setTextColor(fg); setPadding(0, 12, 0, 12) }
  private fun button(s: String, f: () -> Unit) = Button(this).apply { text = s; setOnClickListener { f() } }
  private fun input(hint: String) = EditText(this).apply { this.hint = hint; setSingleLine(); setTextColor(fg); setHintTextColor(Color.GRAY) }
  private fun page(vararg v: View) = LinearLayout(this).apply { orientation = 1; setPadding(32, 24, 32, 24); v.forEach { addView(it) } }
  private fun scroll(v: View) = ScrollView(this).apply { addView(v) }
  private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
  private fun copy(s: String) { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("t", s)) }
  private fun browse(u: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } }

  private fun start() {
    if (!file("project").isDirectory) return toast("Load a project in the Deploy tab first")
    asked = SystemClock.elapsedRealtime()
    startForegroundService(Intent(this, NodeService::class.java))
  }
  private fun stop() {
    asked = 0; file("state").writeText("STOPPED 0")
    startService(Intent(this, NodeService::class.java).setAction("STOP"))
  }

  // Status सिर्फ़ ज़िंदा process और खुले port से तय होता है
  private fun status(): String {
    val s = runCatching { file("state").readText().split(" ") }.getOrDefault(listOf("STOPPED", "0"))
    val alive = s[1] != "0" && File("/proc/${s[1]}").exists()
    if (s[0] == "ERROR") return "Error"
    if (s[0] == "BUILT") return "Built"
    if (!alive) return "Stopped"
    val open = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", 8080), 300) } }.isSuccess
    return if (open && s[0] == "STARTING") "Running" else "Building"
  }

  private val poll = object : Runnable {
    override fun run() {
      Thread {
        val s = status()
        val l = runCatching { file("app.log").readLines().takeLast(200) }.getOrDefault(emptyList())
        runOnUiThread {
          if (s == "Built" && asked > 0) start()
          badge.text = "● $s"
          badge.setTextColor(Color.parseColor(when (s) { "Running" -> "#16A34A"; "Building" -> "#D97706"; "Error" -> "#DC2626"; else -> "#808080" }))
          syncing = true; power.isChecked = s == "Running" || s == "Building"; syncing = false
          preview.text = l.takeLast(4).joinToString("\n")
          val all = l.joinToString("\n")
          if (logs.text.toString() != all) { logs.text = all; logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) } }
        }
      }.start()
      ui.postDelayed(this, 1500)
    }
  }

  private fun unzip(src: InputStream) {
    val tmp = file("incoming"); tmp.deleteRecursively(); tmp.mkdirs()
    ZipInputStream(src).use { z ->
      while (true) {
        val e = z.nextEntry ?: break
        val out = File(tmp, e.name)
        require(out.canonicalPath.startsWith(tmp.canonicalPath + "/")) { "Unsafe ZIP" }
        if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) } }
      }
    }
    val kids = tmp.listFiles().orEmpty()
    val root = if (kids.size == 1 && kids[0].isDirectory) kids[0] else tmp
    val node = File(root, "package.json").exists()
    val py = File(root, "requirements.txt").exists() || File(root, "pyproject.toml").exists() ||
      root.listFiles().orEmpty().any { it.name.endsWith(".py") }
    require(node || py) { "No Node.js or Python project found in the repository root" }
    file("project").deleteRecursively(); file("pydeps").deleteRecursively(); file("installed").delete()
    require(root.renameTo(file("project"))) { "Could not save project" }
    tmp.deleteRecursively()
    runOnUiThread { result.text = if (node) "Node.js project ready. Turn power on in Home." else "Python project ready. Turn power on in Home." }
  }
  private fun load(open: () -> InputStream) {
    stop(); result.text = "Loading..."
    Thread { runCatching { unzip(open()) }.onFailure { runOnUiThread { result.text = "Error: ${it.message}" } } }.start()
  }
  // Accepts owner/repo or any GitHub repository link, including /tree/branch
  private fun parse(s: String) = Regex("""(?:(?:https?://)?(?:www\.)?github\.com/|git@github\.com:)?([\w-]+)/([\w.-]+?)(?:\.git)?(?:/tree/([^?#]+?))?(?:/(?:blob|issues|pulls|releases|actions)[^?#]*)?/?(?:[?#].*)?""")
    .matchEntire(s.trim())?.destructured
  private fun download(link: String): InputStream {
    val (owner, name, ref) = parse(link)!!
    var c = URL("https://api.github.com/repos/$owner/$name/zipball" + if (ref.isEmpty()) "" else "/$ref").openConnection() as HttpURLConnection
    c.instanceFollowRedirects = false
    p.getString("token", "")!!.let { if (it.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $it") }
    // The token is not sent to the redirect target
    if (c.responseCode in 300..399) c = URL(c.getHeaderField("Location")).openConnection() as HttpURLConnection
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
    window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bg))
    window.statusBarColor = bg; window.navigationBarColor = bg
    if (light) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
    badge = text("● Stopped", 20f); preview = text("", 11f); logs = text("", 11f)
    preview.typeface = Typeface.MONOSPACE; logs.typeface = Typeface.MONOSPACE; logs.setTextIsSelectable(true)
    power = Switch(this).apply { text = "Power"; textSize = 18f; setTextColor(fg)
      setOnCheckedChangeListener { _, on -> if (!syncing) { if (on) start() else stop() } } }
    logScroll = scroll(logs); result = text("")
    val repo = input("https://github.com/owner/repo")
    val cloud = input("Your deployer repo: owner/repo-deployer").apply { setText(p.getString("cloud", "")) }
    val token = input("GitHub token (private repos only)").apply { inputType = 129; setText(p.getString("token", "")) }
    val home = scroll(page(badge, power, text(URL8080, 20f), button("Copy URL") { copy(URL8080) },
      button("Open in Browser") { browse(URL8080) },
      button("Restart") { stop(); ui.postDelayed({ start() }, 800) }, text("Recent logs"), preview))
    val logPage = page(button("Copy logs") { copy(logs.text.toString()) }, button("Clear logs") { file("app.log").writeText("") }, logScroll)
    val deploy = scroll(page(repo, button("Load from GitHub") {
        val r = repo.text.toString(); if (parse(r) != null) load { download(r) } else toast("Enter a GitHub repository link")
      }, button("Upload ZIP") { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("application/zip"), 1) }, result,
      text("Cloud deploy (Node.js or Python)"), cloud, button("Open deploy request on GitHub") {
        val c = slug(cloud.text.toString()); val r = slug(repo.text.toString())
        if (c != null && r != null) { p.edit().putString("cloud", c).apply(); browse("https://github.com/$c/issues/new?title=" + Uri.encode("deploy: $r")) }
        else toast("Fill both repository fields")
      }))
    val settings = scroll(page(text("Theme"),
      button(if (light) "Use Pure AMOLED Black" else "Use Pure White") { p.edit().putBoolean("light", !light).apply(); recreate() },
      text("GitHub token"), token, button("Save token") { p.edit().putString("token", token.text.toString().trim()).apply(); toast("Saved") },
      text("Stored unencrypted in app storage. Projects you run can read it, so run only code you trust.", 12f),
      text("About\nHosting Deployer v" + packageManager.getPackageInfo(packageName, 0).versionName + "\nDeveloped by Mannu")))
    val pages = listOf(home, logPage, deploy, settings)
    val body = FrameLayout(this).apply { pages.forEach { addView(it) } }
    fun select(n: Int) { pages.forEachIndexed { i, v -> v.visibility = if (i == n) View.VISIBLE else View.GONE }; p.edit().putInt("tab", n).apply() }
    val nav = LinearLayout(this).apply {
      listOf("Home", "Logs", "Deploy", "Settings").forEachIndexed { i, n -> addView(button(n) { select(i) }.apply { isAllCaps = false }, LinearLayout.LayoutParams(0, -2, 1f)) }
    }
    val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL
      addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.logo) }, 120, 120); addView(text("Hosting Deployer", 20f)) }
    setContentView(LinearLayout(this).apply { orientation = 1; fitsSystemWindows = true
      addView(header); addView(body, LinearLayout.LayoutParams(-1, 0, 1f)); addView(nav) })
    select(p.getInt("tab", 0))
  }
  override fun onResume() { super.onResume(); ui.post(poll) }
  override fun onPause() { super.onPause(); ui.removeCallbacks(poll) }
}
