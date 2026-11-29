package com.personalvpn.free

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.personalvpn.free.core.ConfigBuilder
import com.personalvpn.free.core.Core
import com.personalvpn.free.core.CoreState
import com.personalvpn.free.core.LinkParser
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
    private lateinit var connectBtn: Button
    private lateinit var refreshBtn: Button
    private lateinit var refreshSourcesBtn: Button
    private lateinit var saveBtn: Button
    private lateinit var ownLinkField: EditText
    private lateinit var updateUrlField: EditText
    private lateinit var aggressiveBox: CheckBox
    private lateinit var modeFast: Button
    private lateinit var modeStable: Button
    private lateinit var modeEmergency: Button
    private lateinit var stableRow: View
    private lateinit var pinSpinner: Spinner

    private var refreshing = false
    private var candidates: List<String> = emptyList()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) PvVpnService.start(this) else toast("بدون مجوز VPN نمی‌شود وصل شد")
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        ownLinkField = findViewById(R.id.ownLinkField)
        updateUrlField = findViewById(R.id.updateUrlField)
        aggressiveBox = findViewById(R.id.aggressiveBox)
        modeFast = findViewById(R.id.modeFast)
        modeStable = findViewById(R.id.modeStable)
        modeEmergency = findViewById(R.id.modeEmergency)
        stableRow = findViewById(R.id.stableRow)
        pinSpinner = findViewById(R.id.pinSpinner)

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
            toast("ذخیره شد")
            if (Core.state.value.running) toast("برای اعمال، قطع و وصل کن")
        }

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
            toast("حالت عوض شد — اتصال دوباره برقرار می‌شود")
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
                "روی یک سرور قفل می‌شوی؛ اگر قطع شود به همان برمی‌گردد و آی‌پی‌ات عوض نمی‌شود."
            ConfigBuilder.MODE_EMERGENCY ->
                "فرگمنت TLS + مسیرهای دوپله‌ای برای فیلترینگ شدید. کندتر است ولی باز می‌شود."
            else ->
                "سریع‌ترین سرور سالم به‌صورت خودکار انتخاب می‌شود و با هر قطعی بی‌صدا عوض می‌شود."
        }
        if (Core.state.value.running && Core.state.value.mode != mode) {
            connectBtn.text = "قطع اتصال"
        }
    }

    // ---------------------------------------------------------------- connect
    private fun connect() {
        if (candidates.isEmpty() && Prefs.ownLink(this).isBlank()) {
            toast("اول کانفیگ‌ها را به‌روزرسانی کن")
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
                listOf("— هیچ کانفیگی نیست —"))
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
            toast("آدرس به‌روزرسانی خالی است؛ «تست کامل» را بزن")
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
                    Core.log("${links.size} کانفیگ ذخیره شد")
                    toast("${links.size} کانفیگ آماده است")
                    loadCandidates()
                } else {
                    toast("چیزی دریافت نشد")
                }
            } catch (e: Exception) {
                Core.log("خطا: ${e.message}")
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
        countText.text = if (n == 0) "هنوز کانفیگی ذخیره نشده"
        else "$n کانفیگ ذخیره‌شده" + if (last > 0)
            " • آخرین به‌روزرسانی " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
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
        statusText.text = when {
            s.busy -> "در حال اتصال…"
            s.running -> "متصل ✓"
            else -> s.message
        }
        connectBtn.text = if (s.running) "قطع اتصال" else "اتصال"

        val sb = StringBuilder()
        if (s.running) {
            sb.append("حالت: ").append(
                when (s.mode) {
                    ConfigBuilder.MODE_STABLE -> "امن / آی‌پی ثابت"
                    ConfigBuilder.MODE_EMERGENCY -> "اضطراری"
                    else -> "سریع"
                }
            ).append("\n")
            if (s.outbound.isNotEmpty()) sb.append("مسیر: ").append(s.outbound)
            if (s.delayMs > 0) sb.append("  (").append(s.delayMs).append("ms)")
            sb.append("\n")
            if (s.exitIp.isNotEmpty()) sb.append("آی‌پی خروجی: ").append(s.exitIp).append("\n")
            sb.append("سرعت: ↓").append(human(s.downSpeed)).append("/s  ↑").append(human(s.upSpeed)).append("/s\n")
            sb.append("مجموع: ↓").append(human(s.totalDown)).append("  ↑").append(human(s.totalUp))
            sb.append("\nپروکسی محلی: 127.0.0.1:").append(ConfigBuilder.MIXED_PORT)
        } else {
            sb.append(s.message)
        }
        detailText.text = sb.toString()
        logText.text = s.logs.takeLast(8).joinToString("\n")
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.0f KB", bytes / 1_000.0)
        else -> "$bytes B"
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
