package com.mannu.deployer

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Independent opt-in screen. Existing MainActivity and NodeService are intentionally untouched. */
class TermuxEngineActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("termux_engine", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var repo: EditText
    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var url: TextView

    private fun label(value: String, size: Float = 15f) = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.WHITE); setPadding(0, 12, 0, 12)
    }
    private fun button(value: String, action: () -> Unit) = Button(this).apply { text = value; setOnClickListener { action() } }
    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()
    private fun showResult(accepted: Boolean, message: String) {
        status.text = if (accepted) "● Submitted" else "● Error"
        details.text = message
        if (!accepted) toast(message)
    }

    private fun refresh() {
        val s = prefs.getString("status", "IDLE") ?: "IDLE"
        val m = prefs.getString("message", "Termux engine idle") ?: "Termux engine idle"
        val u = prefs.getString("url", "") ?: ""
        val exit = prefs.getInt("exit", -1)
        status.text = when (s) { "READY" -> "● READY"; "ERROR" -> "● ERROR"; "RUNNING" -> "● RUNNING"; else -> "● $s" }
        details.text = "$m\nExit code: $exit"
        url.text = if (s == "READY" && u.isNotBlank()) u else "Localhost URL will appear when ready"
    }

    private val poll = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1200) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        repo = EditText(this).apply {
            hint = "https://github.com/owner/repository"
            setSingleLine(true); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setText(prefs.getString("repo", ""))
        }
        status = label("● IDLE", 20f)
        details = label("Termux engine is optional and separate from the built-in runtime")
        url = label("Localhost URL will appear when ready", 14f)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 28, 32, 24); setBackgroundColor(Color.BLACK)
            addView(label("Termux Engine", 24f))
            addView(label("Independent engine · Existing Node/Python runtime unchanged", 12f))
            addView(label("GitHub repository")); addView(repo)
            addView(button("Clone, install dependencies & start server") {
                val link = repo.text.toString().trim()
                prefs.edit().putString("repo", link).putString("status", "RUNNING").putString("message", "Command submitted to Termux").putInt("exit", -1).apply()
                val result = TermuxBridge.startRepository(this@TermuxEngineActivity, link)
                showResult(result.accepted, result.message)
            })
            addView(button("Stop Termux server") {
                val result = TermuxBridge.stopServer(this@TermuxEngineActivity)
                showResult(result.accepted, result.message)
            })
            addView(status); addView(details); addView(url)
            addView(button("Open localhost in browser") {
                val target = prefs.getString("url", "") ?: ""
                if (target.startsWith("http://127.0.0.1:") || target.startsWith("http://localhost:")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                } else toast("Server is not ready yet")
            })
            addView(button("Termux setup instructions") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent")))
            })
            addView(label("Required: Termux installed; allow-external-apps=true in ~/.termux/termux.properties; grant Hosting Deployer the Run commands in Termux permission in Android App Info. Use a trusted repository only.", 12f))
            addView(label("This screen does not display build logs. It reports compact state and exit code only.", 12f))
        }
        setContentView(root, ViewGroup.LayoutParams(-1, -1))
        refresh()
    }

    override fun onResume() { super.onResume(); handler.post(poll) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(poll) }
}
