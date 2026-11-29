package com.personalvpn.free

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.drawerlayout.widget.DrawerLayout
import androidx.appcompat.app.AppCompatActivity
import com.personalvpn.free.core.ConfigBuilder
import com.personalvpn.free.core.Core
import com.personalvpn.free.core.CoreState
import com.personalvpn.free.core.LinkParser
import com.personalvpn.free.core.Net
import com.personalvpn.free.core.Prefs
import com.personalvpn.free.core.PvVpnService
import com.personalvpn.free.core.Sources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var detailText: TextView
    private lateinit var logText: TextView
    private lateinit var countText: TextView
    private lateinit var modeHint: TextView
    private lateinit var connectBtn: TextView
    private lateinit var refreshBtn: TextView
    private lateinit var refreshSourcesBtn: TextView
    private lateinit var saveBtn: TextView
    private lateinit var selfTestBtn: TextView
    private lateinit var shareLogBtn: TextView
    private lateinit var updateText: TextView
    private lateinit var ownLinkField: EditText
    private lateinit var updateUrlField: EditText
    private lateinit var aggressiveBox: CheckBox
    private lateinit var modeFast: TextView
    private lateinit var modeStable: TextView
    private lateinit var modeEmergency: TextView
    private lateinit var stableRow: View
    private lateinit var pinSpinner: Spinner
    private lateinit var drawer: DrawerLayout
    private lateinit var menuBtn: ImageButton
    private lateinit var closeBtn: ImageButton

    private var refreshing = false
    private var candidates: List<String> = emptyList()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) PvVpnService.start(this) else toast("VPN permission denied")
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            boot()
        } catch (t: Throwable) {
            crashScreen(t)
        }
    }

    /** Shows the real error instead of vanishing, so a screenshot explains everything. */
    private fun crashScreen(t: Throwable) {
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        val text = "JungleMan hit an error\n\n" + sw.toString().take(1800)
        try { java.io.File(filesDir, "last-crash.txt").writeText(text) } catch (ignored: Throwable) {}
        val tv = TextView(this).apply {
            setText(text)
            setTextColor(0xFF2B2320.toInt())
            textSize = 10.5f
            setPadding(46, 70, 46, 46)
            setBackgroundColor(0xFFEDE5D9.toInt())
            setTextIsSelectable(true)
        }
        setContentView(android.widget.ScrollView(this).apply { setBackgroundColor(0xFFEDE5D9.toInt()); addView(tv) })
    }

    private fun boot() {
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        detailText = findViewById(R.id.detailText)
        logText = findViewById(R.id.logText)
        countText = findViewById(R.id.countText)
        modeHint = findViewById(R.id.modeHint)
        connectBtn = findViewById(R.id.connectBtn)
        refreshBtn = findViewById(R.id.refreshBtn)
        refreshSourcesBtn = findViewById(R.id.refreshSourcesBtn)
        saveBtn = findViewById(R.id.saveBtn)
        selfTestBtn = findViewById(R.id.selfTestBtn)
        shareLogBtn = findViewById(R.id.shareLogBtn)
        updateText = findViewById(R.id.updateText)
        ownLinkField = findViewById(R.id.ownLinkField)
        updateUrlField = findViewById(R.id.updateUrlField)
        aggressiveBox = findViewById(R.id.aggressiveBox)
        modeFast = findViewById(R.id.modeFast)
        modeStable = findViewById(R.id.modeStable)
        modeEmergency = findViewById(R.id.modeEmergency)
        stableRow = findViewById(R.id.stableRow)
        pinSpinner = findViewById(R.id.pinSpinner)
        drawer = findViewById(R.id.drawer)
        menuBtn = findViewById(R.id.menuBtn)
        closeBtn = findViewById(R.id.closeBtn)
        menuBtn.setOnClickListener { drawer.openDrawer(android.view.Gravity.START) }
        closeBtn.setOnClickListener { drawer.closeDrawers() }

        ownLinkField.setText(Prefs.ownLink(this))
        updateUrlField.setText(Prefs.updateUrl(this))
        aggressiveBox.isChecked = Prefs.aggressive(this)
        renderMode(Prefs.mode(this))
        loadCandidates()

        connectBtn.setOnClickListener {
            if (Core.state.value.running) PvVpnService.stop(this) else connect()
        }
        modeFast.setOnClickListener { pickMode(ConfigBuilder.MODE_FAST) }
        modeStable.setOnClickListener { pickMode(ConfigBuilder.MODE_STABLE) }
        modeEmergency.setOnClickListener { pickMode(ConfigBuilder.MODE_EMERGENCY) }
        refreshBtn.setOnClickListener { refreshFromBundle() }
        refreshSourcesBtn.setOnClickListener { refreshFromSources() }

        saveBtn.setOnClickListener {
            Prefs.setOwnLink(this, ownLinkField.text.toString())
            Prefs.setUpdateUrl(this, updateUrlField.text.toString())
            Prefs.setAggressive(this, aggressiveBox.isChecked)
            Prefs.setPinnedIndex(this, pinSpinner.selectedItemPosition.coerceAtLeast(0))
            toast("Saved")
            if (Core.state.value.running) toast("Reconnect to apply")
            drawer.closeDrawers()
        }

        selfTestBtn.setOnClickListener {
            toast("Testing — watch LOG")
            uiScope.launch {
                Core.log("self test started")
                val lines = withContext(Dispatchers.IO) { Net.selfTest() }
                lines.forEach { Core.log(it) }
                Core.log("self test finished")
            }
        }

        shareLogBtn.setOnClickListener { shareLog() }
        updateText.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(BUILD_URL)))
        }
        checkUpdate()
        askBatteryExemption()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        showCount()
    }

    // ---------------------------------------------------------------- modes
    private fun pickMode(mode: String) {
        Prefs.setMode(this, mode)
        renderMode(mode)
        if (Core.state.value.running) {
            toast("Mode changed — reconnecting")
            PvVpnService.stop(this)
            uiScope.launch {
                kotlinx.coroutines.delay(600)
                connect()
            }
        }
    }

    private fun renderMode(mode: String) {
        val fast = mode == ConfigBuilder.MODE_FAST
        val stable = mode == ConfigBuilder.MODE_STABLE
        modeFast.alpha = if (fast) 1f else 0.45f
        modeStable.alpha = if (stable) 1f else 0.45f
        modeEmergency.alpha = if (!fast && !stable) 1f else 0.45f
        stableRow.visibility = if (stable) View.VISIBLE else View.GONE
        modeHint.text = when (mode) {
            ConfigBuilder.MODE_STABLE ->
                "Locked to one server. If it drops it re-dials the same one, so your IP never changes."
            ConfigBuilder.MODE_EMERGENCY ->
                "TLS fragmentation + two-hop paths for heavy filtering. Slower, but it gets through."
            else ->
                "Picks the fastest healthy server and switches silently when one dies."
        }
        if (Core.state.value.running && Core.state.value.mode != mode) {
            connectBtn.text = "DISCONNECT"
        }
    }

    // ---------------------------------------------------------------- connect
    private fun connect() {
        if (candidates.isEmpty() && Prefs.ownLink(this).isBlank()) {
            toast("Refresh the configs first")
            return
        }
        Prefs.setPinnedIndex(this, pinSpinner.selectedItemPosition.coerceAtLeast(0))
        val prepare = VpnService.prepare(this)
        if (prepare != null) vpnPermission.launch(prepare) else PvVpnService.start(this)
    }

    // ---------------------------------------------------------------- data
    private fun loadCandidates() {
        candidates = Sources.loadLinks(filesDir)
        val labels = candidates.mapIndexed { i, link ->
            val name = LinkParser.nameOf(link)
            "${i + 1}. ${name.take(40)} [${LinkParser.protocolOf(link)}]"
        }
        if (labels.isEmpty()) {
            pinSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
                listOf("— no configs —"))
        } else {
            pinSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            pinSpinner.setSelection(Prefs.pinnedIndex(this).coerceIn(0, labels.size - 1))
        }
        showCount()
    }

    private fun refreshFromBundle() {
        val url = updateUrlField.text.toString().trim()
        if (url.isEmpty()) {
            toast("Update URL is empty — tap FULL TEST")
            return
        }
        runRefresh { Sources.fetchBest(url) { Core.log(it) } }
    }

    private fun refreshFromSources() = runRefresh {
        Sources.fetchAll { line -> Core.log(line) }
    }

    private fun runRefresh(block: suspend () -> List<String>) {
        if (refreshing) return
        refreshing = true
        refreshBtn.isEnabled = false
        refreshSourcesBtn.isEnabled = false
        uiScope.launch {
            try {
                val links = withContext(Dispatchers.IO) { block() }
                if (links.isNotEmpty()) {
                    Sources.save(filesDir, links)
                    Prefs.setLastRefresh(this@MainActivity, System.currentTimeMillis())
                    Prefs.setDnsStage(this@MainActivity, 0)   // fresh list = start from the best DNS
                    Core.log("${links.size} configs saved")
                    toast("${links.size} configs ready")
                    loadCandidates()
                } else {
                    toast("Nothing received")
                }
            } catch (e: Exception) {
                Core.log("Error: ${e.message}")
            } finally {
                refreshing = false
                refreshBtn.isEnabled = true
                refreshSourcesBtn.isEnabled = true
            }
        }
    }

    private fun showCount() {
        val n = Sources.load(filesDir).size
        val last = Prefs.lastRefresh(this)
        countText.text = if (n == 0) "No configs saved yet"
        else "$n configs saved" + if (last > 0)
            " • updated " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                .format(java.util.Date(last))
        else ""
    }

    // ---------------------------------------------------------------- ui loop
    override fun onStart() {
        super.onStart()
        collectJob = uiScope.launch { Core.state.collect { render(it) } }
    }

    override fun onStop() {
        collectJob?.cancel()
        collectJob = null
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun render(s: CoreState) {
        val online = s.running && s.message.startsWith("Online")
        statusText.text = when {
            s.busy -> "Working…"
            online -> "Online ✓"
            s.running && s.message.startsWith("No server") -> "No server"
            s.running && s.message.contains("DNS") -> "DNS problem"
            s.running -> "No traffic"
            else -> s.message
        }
        connectBtn.text = if (s.running) "DISCONNECT" else "CONNECT"

        // clay colours follow the state: amber = working, green = online, ink = idle
        statusText.setTextColor(
            when {
                s.busy -> 0xFFC7801E.toInt()
                online -> 0xFF2FA968.toInt()
                s.running -> 0xFFDB5546.toInt()
                else -> 0xFF5A4C42.toInt()
            }
        )
        connectBtn.setBackgroundResource(
            if (s.running) R.drawable.clay_btn_off else R.drawable.clay_btn_on
        )

        val sb = StringBuilder()
        if (s.running) {
            sb.append("Mode: ").append(
                when (s.mode) {
                    ConfigBuilder.MODE_STABLE -> "Stable / fixed IP"
                    ConfigBuilder.MODE_EMERGENCY -> "Emergency"
                    else -> "Fast"
                }
            ).append("\n")
            if (s.outbound.isNotEmpty()) sb.append("Route: ").append(s.outbound)
            if (s.delayMs > 0) sb.append("  (").append(s.delayMs).append("ms)")
            sb.append("\n")
            if (s.exitIp.isNotEmpty()) sb.append("Exit IP: ").append(s.exitIp).append("\n")
            sb.append("Speed: ↓").append(human(s.downSpeed)).append("/s  ↑").append(human(s.upSpeed)).append("/s\n")
            sb.append("Total: ↓").append(human(s.totalDown)).append("  ↑").append(human(s.totalUp))
            sb.append("\nLocal proxy: 127.0.0.1:").append(ConfigBuilder.MIXED_PORT)
        } else {
            sb.append(s.message)
        }
        detailText.text = sb.toString()
        logText.text = s.logs.takeLast(14).joinToString("\n")
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.0f KB", bytes / 1_000.0)
        else -> "$bytes B"
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- helpers
    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    /** Everything needed to diagnose a problem, in one shareable message. */
    private fun shareLog() {
        val s = Core.state.value
        val body = buildString {
            appendLine("JungleMan ${versionName()}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Mode ${s.mode} · ${s.message} · ${s.outbound} ${s.delayMs}ms")
            appendLine("Exit IP ${s.exitIp.ifBlank { "-" }} · DNS stage ${Prefs.dnsStage(this@MainActivity)}")
            appendLine("---")
            s.logs.forEach { appendLine(it) }
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "JungleMan log")
            putExtra(Intent.EXTRA_TEXT, body)
        }
        runCatching { startActivity(Intent.createChooser(send, "Share log")) }
    }

    /** Tells the user when a newer APK has been published, without a store. */
    private fun checkUpdate() {
        uiScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { Net.getText(VERSION_URL, 8_000) }.getOrNull()
            } ?: return@launch
            val latest = runCatching { org.json.JSONObject(raw).optString("versionName") }
                .getOrNull().orEmpty()
            val mine = versionName()
            if (latest.isNotBlank() && mine.isNotBlank() && latest != mine) {
                updateText.text = "Version $latest is out — tap to get it"
                updateText.visibility = View.VISIBLE
            }
        }
    }

    /**
     * Android kills background VPN services on aggressive battery savers
     * (Xiaomi, Samsung, Huawei...). Being exempt is the difference between
     * "reconnects in a minute" and "never drops".
     */
    private fun askBatteryExemption() {
        try {
            val pm = getSystemService(android.os.PowerManager::class.java) ?: return
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val asked = getSharedPreferences("jungleman", MODE_PRIVATE).getBoolean("asked_battery", false)
            if (asked) return
            getSharedPreferences("jungleman", MODE_PRIVATE).edit().putBoolean("asked_battery", true).apply()
            val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(android.net.Uri.parse("package:$packageName"))
            runCatching { startActivity(i) }.onFailure { toast("Battery: allow background for JungleMan") }
        } catch (t: Throwable) {
            // never let a battery dialog break the app
        }
    }

    companion object {
        private const val VERSION_URL =
            "https://raw.githubusercontent.com/biologyism/myvpn/main/version.json"
        private const val BUILD_URL =
            "https://github.com/biologyism/myvpn/actions/workflows/build-apk.yml"
    }
}
