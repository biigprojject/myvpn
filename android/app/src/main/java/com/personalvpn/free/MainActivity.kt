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
import kotlinx.coroutines.delay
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
    /** filled by checkUpdate(): where the newest APK can be downloaded */
    private var latestApkUrl = ""
    private var latestVersion = ""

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
            applyPlanFromUrl(updateUrlField.text.toString())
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
        updateText.setOnClickListener { startUpdate() }
        checkUpdate()
        askBatteryExemption()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        showCount()

        run {
            val left = daysLeft()
            if (left != Long.MAX_VALUE) {
                Core.log(if (left < 0) "plan ended — contact the seller"
                         else "plan active · $left days left")
            }
        }

        // Nothing is fetched automatically any more: a fresh install has no
        // free list on purpose, the customer must paste the code they were given.
        if (Prefs.subKey(this).isBlank()) {
            Core.log("waiting for your subscription code — ☰ → paste it → SAVE")
        } else {
            recheckPlan()
        }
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
        val code = Prefs.subKey(this)
        if (code.isBlank()) {
            toast("Enter the code your seller sent you (menu ☰)")
            Core.log("no subscription code — open the menu and paste it")
            return
        }
        val state = Prefs.planState(this).ifBlank { "unknown" }
        if (state == "revoked") {
            toast("This code is not active — contact the seller")
            Core.log("code $code revoked — refusing to connect")
            return
        }
        if (daysLeft() < 0 || state == "expired") {
            toast("Subscription ended — contact the seller")
            Core.log("plan expired (${Prefs.subKey(this)}) — not connecting")
            return
        }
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

    /**
     * A customer link looks like
     *   .../data/best.txt#k=ali-3f9c&e=2027-02-27
     * GitHub ignores everything after "#", the app reads it as the plan:
     * k = customer key, e = last valid day.  A link without it (the seller's
     * own) stays unlimited.
     */
    private fun applyPlanFromUrl(url: String) {
        val frag = url.substringAfter('#', "")
        if (frag.isBlank()) return
        var key = ""
        var exp = ""
        for (part in frag.split('&')) {
            val kv = part.split('=', limit = 2)
            if (kv.size != 2) continue
            when (kv[0].trim().lowercase()) {
                "k", "key" -> key = kv[1].trim()
                "e", "exp" -> exp = kv[1].trim()
            }
        }
        if (key.isBlank() && exp.isBlank()) return
        Prefs.setSub(this, key, exp)
        val left = daysLeft()
        Core.log(
            "plan ${if (key.isBlank()) "(no key)" else key} · " +
                if (exp.isBlank()) "no expiry" else "expires $exp · $left days left"
        )
        if (left < 0) toast("Subscription ended — contact the seller")
    }

    /** Days until the plan ends; Long.MAX_VALUE when there is none. */
    private fun daysLeft(): Long {
        val exp = Prefs.subExp(this)
        if (exp.isBlank()) return Long.MAX_VALUE
        return try {
            val f = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("UTC")
            val d = f.parse(exp) ?: return Long.MAX_VALUE
            ((d.time - System.currentTimeMillis()) / 86_400_000L) + 1
        } catch (t: Throwable) {
            Long.MAX_VALUE
        }
    }

    /**
     * The update box accepts two things:
     *   a short code   JM-7F3A-2C91   (what the seller sends; nothing in it
     *                                  points at GitHub)
     *   a full link    https://...#k=CODE&e=2027-03-01
     * Nothing is pre-filled: without one of these the app will not connect.
     */
    private fun refreshFromBundle() {
        val typed = updateUrlField.text.toString().trim()
        if (typed.isEmpty()) {
            toast("Enter the code your seller sent you")
            Core.log("no code yet — nothing is pre-filled on purpose")
            return
        }
        if (typed.contains("://")) {
            applyPlanFromUrl(typed)
            Prefs.setUpdateUrl(this, typed)
            runRefresh { Sources.fetchBest(typed) { Core.log(it) } }
            return
        }
        val code = normalizeCode(typed)
        Prefs.setSub(this, code, Prefs.subExp(this))
        Prefs.setUpdateUrl(this, code)
        updateUrlField.setText(code)
        Core.log("checking code $code …")
        uiScope.launch {
            val verdict = withContext(Dispatchers.IO) { runCatching { checkCode(code) }.getOrNull() }
            Core.log("code $code → ${verdict ?: "could not check (offline)"}")
            Prefs.setPlanState(this@MainActivity, verdict ?: "offline")
            if (verdict == "revoked" || verdict == "expired") {
                toast(
                    if (verdict == "revoked") "This code is not active — contact the seller"
                    else "Subscription ended — contact the seller"
                )
                return@launch
            }
            runRefresh { Sources.fetchBest(PvVpnService.DEFAULT_LIST_URL) { Core.log(it) } }
        }
    }

    /** JM-7f3a2c91 / jm 7F3A 2C91  ->  JM-7F3A-2C91 */
    private fun normalizeCode(input: String): String {
        val raw = input.uppercase().replace(Regex("[^A-Z0-9]"), "")
        val body = if (raw.startsWith("JM")) raw.substring(2) else raw
        return when {
            body.length >= 12 -> "JM-${body.substring(0, 4)}-${body.substring(4, 8)}-${body.substring(8, 12)}"
            body.length == 8 -> "JM-${body.substring(0, 4)}-${body.substring(4)}"
            raw.isNotEmpty() -> raw
            else -> input.trim().uppercase()
        }
    }

    /**
     * Asks the seller's published list about one code.
     * ok / revoked / expired / nokeys
     */
    private fun checkCode(code: String): String {
        val raw = Net.getText(PvVpnService.KEYS_URL, 12_000)
        val o = org.json.JSONObject(raw)
        if (!o.optBoolean("keys_enforced", false)) return "nokeys"
        val arr = o.optJSONArray("keys") ?: return "nokeys"
        // the published list holds SHA-256 hashes, never the codes themselves,
        // so a public repository cannot be scraped for working codes
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalizeCode(code).toByteArray())
            .joinToString("") { "%02x".format(it) }
        for (i in 0 until arr.length()) {
            val k = arr.optJSONObject(i) ?: continue
            val hit = k.optString("h").equals(digest, true) ||
                k.optString("k").equals(code, true)
            if (!hit) continue
            if (!k.optBoolean("active", true)) return "revoked"
            val exp = k.optString("exp")
            if (exp.isNotBlank()) {
                Prefs.setSub(this, code, exp)
                if (daysLeft() < 0) return "expired"
            }
            return "ok"
        }
        return "revoked"      // a code the seller never issued
    }

    /** Re-checks the code on start; a revoked code is caught within seconds. */
    private fun recheckPlan() {
        val code = Prefs.subKey(this)
        if (code.isBlank()) return
        uiScope.launch {
            val verdict = withContext(Dispatchers.IO) { runCatching { checkCode(code) }.getOrNull() }
            if (verdict != null) {
                Prefs.setPlanState(this@MainActivity, verdict)
                if (verdict == "revoked" || verdict == "expired") {
                    Core.log("plan $code → $verdict — disconnecting")
                    if (Core.state.value.running) PvVpnService.stop(this@MainActivity)
                }
            }
        }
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

    // ------------------------------------------------------------ self update
    /**
     * Updates without a store and without asking the customer to uninstall:
     * GitHub Releases holds the newest APK, the app compares versions, downloads
     * it and hands it to the system installer.  Because every build is signed
     * with the same key, Android replaces the old copy and keeps all settings.
     */
    private fun checkUpdate() {
        uiScope.launch {
            val rel = withContext(Dispatchers.IO) {
                runCatching { fetchLatestRelease() }.getOrNull()
            } ?: return@launch
            val (url, version) = rel
            if (url.isBlank() || version.isBlank()) return@launch
            if (!isNewer(version, versionName())) return@launch
            latestApkUrl = url
            latestVersion = version
            updateText.text = "Version $version is ready — tap to update"
            updateText.visibility = View.VISIBLE
            Core.log("update available: $version (you have ${versionName()})")
        }
    }

    private fun fetchLatestRelease(): Pair<String, String> {
        val raw = Net.getText(RELEASES_API, 10_000)
        val o = org.json.JSONObject(raw)
        val tag = o.optString("tag_name").removePrefix("v").removePrefix("V")
        var url = ""
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (a.optString("name").endsWith(".apk", true)) {
                    url = a.optString("browser_download_url")
                    break
                }
            }
        }
        return url to tag
    }

    /** 2.10 > 2.9 — plain string compare would get this wrong. */
    private fun isNewer(remote: String, mine: String): Boolean {
        fun parts(v: String) = v.split('.', '-', ' ').mapNotNull { it.toIntOrNull() }
        val a = parts(remote)
        val b = parts(mine)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun startUpdate() {
        val url = latestApkUrl
        if (url.isBlank()) {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(BUILD_URL)))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            toast("Allow JungleMan to install updates, then tap again")
            runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            }
            return
        }
        toast("Downloading $latestVersion…")
        Core.log("downloading update $latestVersion")
        val target = java.io.File(getExternalFilesDir(null), "jungleman-update.apk")
        runCatching { if (target.exists()) target.delete() }
        try {
            val dm = getSystemService(android.app.DownloadManager::class.java)
            val req = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setTitle("JungleMan $latestVersion")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(
                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationUri(android.net.Uri.fromFile(target))
            val id = dm.enqueue(req)
            uiScope.launch {
                var waited = 0
                while (waited < 600) {
                    delay(1_000)
                    waited++
                    val c = dm.query(android.app.DownloadManager.Query().setFilterById(id)) ?: break
                    var status = -1
                    c.use { cur ->
                        if (cur.moveToFirst()) {
                            status = cur.getInt(
                                cur.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS)
                            )
                        }
                    }
                    if (status == android.app.DownloadManager.STATUS_SUCCESSFUL) {
                        openInstaller(target)
                        return@launch
                    }
                    if (status == android.app.DownloadManager.STATUS_FAILED) {
                        toast("Download failed — opening the browser")
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                        return@launch
                    }
                }
                toast("Download is taking long — open the notification")
            }
        } catch (t: Throwable) {
            toast("Could not start the download — opening the browser")
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        }
    }

    private fun openInstaller(file: java.io.File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "com.personalvpn.free.files", file
            )
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            Core.log("installer opened — tap Update")
        } catch (t: Throwable) {
            toast("Open the file from Files: ${file.name}")
            Core.log("installer failed: ${t.javaClass.simpleName}")
        }
    }

    companion object {
        private const val VERSION_URL =
            "https://raw.githubusercontent.com/biologyism/myvpn/main/version.json"
        private const val RELEASES_API =
            "https://api.github.com/repos/biologyism/myvpn/releases/latest"
        private const val BUILD_URL =
            "https://github.com/biologyism/myvpn/actions/workflows/build-apk.yml"
    }
}
