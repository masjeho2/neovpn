package com.neovpn.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.neovpn.R
import java.io.File

class ConnectionLogActivity : AppCompatActivity() {

    private lateinit var tvLog: TextView
    private lateinit var scrollView: ScrollView
    private val handler = Handler(Looper.getMainLooper())
    private val logBuilder = StringBuilder()
    private var updateRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_connection_log)

        tvLog = findViewById(R.id.tvLog)
        scrollView = findViewById(R.id.scrollView)

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

        addLog("=== NeoVPN Connection Log ===")
        addLog("")
        readXrayLogs()

        findViewById<android.widget.ImageButton>(R.id.btnRefresh).setOnClickListener {
            logBuilder.clear()
            tvLog.text = ""
            addLog("=== NeoVPN Connection Log ===")
            addLog("")
            readXrayLogs()
        }

        findViewById<android.widget.ImageButton>(R.id.btnClear).setOnClickListener {
            clearXrayLogs()
            logBuilder.clear()
            tvLog.text = ""
            addLog("=== NeoVPN Connection Log ===")
            addLog("")
            addLog("Log cleared")
        }
    }

    /** Baca maksimal 64 KB terakhir per file (log besar bisa OOM di HP lama). */
    private fun tail(file: File, maxBytes: Int = 64 * 1024): String {
        if (!file.exists() || file.length() == 0L) return ""
        java.io.RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val start = if (len > maxBytes) len - maxBytes else 0L
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            val text = String(buf, Charsets.UTF_8)
            return if (start > 0) "...(dipotong)...\n" + text.substringAfter('\n', text) else text
        }
    }

    private fun readXrayLogs() {
        Thread {
            val sb = StringBuilder()
            try {
                val dir = com.neovpn.handler.V2rayConfigManager.logDir(this)
                val errorText = tail(File(dir, "xray_error.log"))
                val accessText = tail(File(dir, "xray_access.log"))
                if (errorText.isNotBlank()) sb.appendLine("=== Error Log ===").appendLine(errorText)
                if (accessText.isNotBlank()) sb.appendLine("=== Access Log ===").appendLine(accessText)
                if (sb.isEmpty()) {
                    sb.appendLine("No xray logs found").appendLine()
                    sb.appendLine("Tips:").appendLine("1. Connect VPN first").appendLine("2. Logs will appear here")
                }
            } catch (e: Throwable) {
                sb.appendLine("Error reading logs: ${e.message}")
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) addLog(sb.toString())
            }
        }.start()
    }

    private fun clearXrayLogs() {
        try {
            val dir = com.neovpn.handler.V2rayConfigManager.logDir(this)
            File(dir, "xray_access.log").takeIf { it.exists() }?.writeText("")
            File(dir, "xray_error.log").takeIf { it.exists() }?.writeText("")
        } catch (e: Exception) {
            // Ignore
        }
    }

    private fun addLog(message: String) {
        logBuilder.appendLine(message)
        tvLog.text = logBuilder.toString()
        scrollView.post {
            scrollView.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        updateRunnable?.let { handler.removeCallbacks(it) }
    }
}
