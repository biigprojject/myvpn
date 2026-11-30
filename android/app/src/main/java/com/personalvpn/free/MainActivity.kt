package com.personalvpn.free

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.personalvpn.free.core.ConfigBuilder
import com.personalvpn.free.core.Core
import com.personalvpn.free.core.CoreState
import com.personalvpn.free.core.Endpoint
import com.personalvpn.free.core.Gate
import com.personalvpn.free.core.LinkParser
import com.personalvpn.free.core.Net
import com.personalvpn.free.core.Prefs
import com.personalvpn.free.core.PvVpnService
import com.personalvpn.free.core.Sources
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Jungle VPN — four clean tabs.
 *
 * The first screen holds four things and every one of them is wired here:
 *
 *   1. the big power button      -> powerTap()   (saves the code, checks it, connects)
 *   2. the code box + PASTE      -> pasteCode()  (clipboard -> field -> live check)
 *   3. UPDATE                    -> updateTap()  (pulls a fresh config list)
 *   4. FULL TEST                 -> fullTest()   (tests the sources, code required)
 *
 * Everything else (modes, own server, log, self test, support) lives in the
 * lives wired in MainActivity, so no control on this screen can be tapped and
 * do nothing.
 */
class MainActivity : AppCompatActivity() {

    // ---- main screen
    private lateinit var rootLayout: LinearLayout
    private lateinit var homePane: ScrollView
    private lateinit var serversPane: ScrollView
    private lateinit var logsPane: ScrollView
    private lateinit var settingsPane: ScrollView
    private lateinit var navHome: LinearLayout
    private lateinit var navServers: LinearLayout
    private lateinit var navLogs: LinearLayout
    private lateinit var navSettings: LinearLayout
    private lateinit var serversSection: LinearLayout
    private lateinit var serverList: LinearLayout
    private var serverRows = mutableListOf<View>()
    private lateinit var proChip: TextView
    private lateinit var versionText: TextView
    private lateinit var statusText: TextView
    private lateinit var statusSub: TextView
    private lateinit var dot: View
    private lateinit var halo: View
    private lateinit var stage: View
    private lateinit var connectBtn: View
    private lateinit var powerIcon: ImageView
    private lateinit var btnLabel: TextView
    private lateinit var detailText: TextView
    private lateinit var card: View
    private lateinit var inputRow: View
    private lateinit var updateUrlField: EditText
    private lateinit var pasteBtn: TextView
    private lateinit var hintText: TextView
    private lateinit var helpLink: TextView
    private lateinit var refreshBtn: TextView
    private lateinit var refreshSourcesBtn: TextView
    private lateinit var updateText: TextView
    private lateinit var countText: TextView
    private lateinit var logText: TextView

    // ---- bottom navigation
    private lateinit var langEn: TextView
    private lateinit var langFa: TextView
    private lateinit var planText: TextView
    private lateinit var modeFast: TextView
    private lateinit var modeStable: TextView
    private lateinit var modeEmergency: TextView
    private lateinit var modeHint: TextView
    private lateinit var stableRow: View
    private lateinit var pinSpinner: Spinner
    private lateinit var routeAll: TextView
    private lateinit var routeLan: TextView
    private lateinit var routeIran: TextView
    private lateinit var appsBtn: TextView
    private lateinit var themeDark: TextView
    private lateinit var themeAmoled: TextView
    private lateinit var themeLight: TextView
    private lateinit var sessionText: TextView
    private lateinit var dnsSpinner: Spinner
    private lateinit var muxBox: CheckBox
    private lateinit var scanBtn: TextView
    private lateinit var showQrBtn: TextView
    private var sessionStart = 0L

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) launchScan() else toast(getString(R.string.qr_no_camera))
        }
    private lateinit var aggressiveBox: CheckBox
    private lateinit var ownLinkField: EditText
    private lateinit var saveBtn: TextView
    private lateinit var selfTestBtn: TextView
    private lateinit var shareLogBtn: TextView
    private lateinit var supportBtn: TextView
    private lateinit var renewBtn: TextView

    private var refreshing = false
    private var flowBusy = false
    private var latestApkUrl = ""
    private var latestVersion = ""
    private var candidates: List<String> = emptyList()

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private val anims = ArrayList<android.animation.Animator>()

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) PvVpnService.start(this) else toast(getString(R.string.t_vpn_denied))
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** every string comes from values/ or values-fa/, chosen here */
    override fun attachBaseContext(newBase: Context) {
        // 3 Pro: force the chosen theme (light / dark / amoled) over the system
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            if (Prefs.theme(newBase) == "light") androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
            else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
        )
        super.attachBaseContext(Lang.wrap(newBase))
    }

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
        val text = "Jungle VPN hit an error\n\n" + sw.toString().take(1800)
        try { java.io.File(filesDir, "last-crash.txt").writeText(text) } catch (ignored: Throwable) { }
        val tv = TextView(this).apply {
            setText(text)
            setTextColor(0xFFF2FBF5.toInt())
            textSize = 10.5f
            setPadding(46, 70, 46, 46)
            setBackgroundColor(0xFF0B1D0E.toInt())
            setTextIsSelectable(true)
        }
        setContentView(android.widget.ScrollView(this).apply {
            setBackgroundColor(0xFF07130B.toInt())
            addView(tv)
        })
    }

    // ------------------------------------------------------------------ boot
    private fun boot() {
        setContentView(R.layout.activity_main)

        rootLayout = findViewById(R.id.rootLayout)
        // pure-black AMOLED option
        if (Prefs.theme(this) == "amoled") {
            val black = 0xFF000000.toInt()
            window.decorView.setBackgroundColor(black)
            rootLayout.setBackgroundColor(black)
        }
        homePane = findViewById(R.id.homePane)
        serversPane = findViewById(R.id.serversPane)
        logsPane = findViewById(R.id.logsPane)
        settingsPane = findViewById(R.id.settingsPane)
        navHome = findViewById(R.id.navHome)
        navServers = findViewById(R.id.navServers)
        navLogs = findViewById(R.id.navLogs)
        navSettings = findViewById(R.id.navSettings)
        serversSection = findViewById(R.id.serversSection)
        serverList = findViewById(R.id.serverList)
        routeAll = findViewById(R.id.routeAll)
        routeLan = findViewById(R.id.routeLan)
        routeIran = findViewById(R.id.routeIran)
        appsBtn = findViewById(R.id.appsBtn)
        themeDark = findViewById(R.id.themeDark)
        themeAmoled = findViewById(R.id.themeAmoled)
        themeLight = findViewById(R.id.themeLight)
        sessionText = findViewById(R.id.sessionText)
        dnsSpinner = findViewById(R.id.dnsSpinner)
        muxBox = findViewById(R.id.muxBox)
        scanBtn = findViewById(R.id.scanBtn)
        showQrBtn = findViewById(R.id.showQrBtn)
        proChip = findViewById(R.id.proChip)
        versionText = findViewById(R.id.versionText)
        statusText = findViewById(R.id.statusText)
        statusSub = findViewById(R.id.statusSub)
        dot = findViewById(R.id.dot)
        halo = findViewById(R.id.halo)
        stage = findViewById(R.id.stage)
        connectBtn = findViewById(R.id.connectBtn)
        powerIcon = findViewById(R.id.powerIcon)
        btnLabel = findViewById(R.id.btnLabel)
        detailText = findViewById(R.id.detailText)
        card = findViewById(R.id.card)
        inputRow = findViewById(R.id.inputRow)
        updateUrlField = findViewById(R.id.updateUrlField)
        pasteBtn = findViewById(R.id.pasteBtn)
        hintText = findViewById(R.id.hintText)
        helpLink = findViewById(R.id.helpLink)
        refreshBtn = findViewById(R.id.refreshBtn)
        refreshSourcesBtn = findViewById(R.id.refreshSourcesBtn)
        updateText = findViewById(R.id.updateText)
        countText = findViewById(R.id.countText)
        logText = findViewById(R.id.logText)

        langEn = findViewById(R.id.langEn)
        langFa = findViewById(R.id.langFa)
        planText = findViewById(R.id.planText)
        modeFast = findViewById(R.id.modeFast)
        modeStable = findViewById(R.id.modeStable)
        modeEmergency = findViewById(R.id.modeEmergency)
        modeHint = findViewById(R.id.modeHint)
        stableRow = findViewById(R.id.stableRow)
        pinSpinner = findViewById(R.id.pinSpinner)
        aggressiveBox = findViewById(R.id.aggressiveBox)
        ownLinkField = findViewById(R.id.ownLinkField)
        saveBtn = findViewById(R.id.saveBtn)
        selfTestBtn = findViewById(R.id.selfTestBtn)
        shareLogBtn = findViewById(R.id.shareLogBtn)
        supportBtn = findViewById(R.id.supportBtn)
        renewBtn = findViewById(R.id.renewBtn)

        // ---- restore saved state into the fields
        ownLinkField.setText(Prefs.ownLink(this))
        updateUrlField.setText(Prefs.subKey(this))
        if (Prefs.updateUrl(this).contains("://")) {
            Prefs.setUpdateUrl(this, "")
            Core.log("old list URL removed from settings")
        }
        aggressiveBox.isChecked = Prefs.aggressive(this)
        renderMode(Prefs.mode(this))
        // An app update starts from a clean slate: configs from the previous
        // version are deleted and the code must be confirmed online once again.
        // This closes the "upgrade with an old public list still on the phone" hole.
        val vc = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionCode
        }.getOrDefault(0)
        if (vc != 0 && Prefs.seenVersion(this) != vc) {
            if (Prefs.seenVersion(this) != 0) {
                Gate.forget(this, Prefs.subKey(this))
                Core.log("app updated to vc$vc — old list wiped, code checked again")
            }
            Prefs.setSeenVersion(this, vc)
        }
        loadCandidates()
        versionText.text = getString(R.string.brand_ops, versionName())
        renderPlan()
        if (Prefs.freeMode(this)) {
            // hide everything about subscriptions — this is the free era
            findViewById<View>(R.id.card).visibility = View.GONE
            findViewById<View>(R.id.refreshSourcesBtn).visibility = View.GONE
            findViewById<View>(R.id.proChip).visibility = View.GONE
            findViewById<View>(R.id.planCard).visibility = View.GONE
            findViewById<View>(R.id.renewBtn).visibility = View.GONE
            findViewById<View>(R.id.supportBtn).visibility = View.GONE
        } else {
            serversSection.visibility = View.GONE
        }

        // ---- every control on the screen
        proChip.setOnClickListener { selectTab("settings") }
        planText.setOnClickListener { selectTab("settings") }
        navHome.setOnClickListener { selectTab("home") }
        navServers.setOnClickListener { selectTab("servers") }
        navLogs.setOnClickListener { selectTab("logs") }
        navSettings.setOnClickListener { selectTab("settings") }
        selectTab("home")

        connectBtn.setOnClickListener { powerTap() }
        connectBtn.setOnTouchListener { v, e ->
            if (e.action == android.view.MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.965f).scaleY(0.965f).setDuration(90).start()
            } else if (e.action == android.view.MotionEvent.ACTION_UP ||
                e.action == android.view.MotionEvent.ACTION_CANCEL
            ) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(130)
                    .setInterpolator(OvershootInterpolator(2f)).start()
            }
            false
        }
        pasteBtn.setOnClickListener { pasteCode() }
        helpLink.setOnClickListener { openBot() }
        saveBtn.setOnClickListener { saveAndCheck() }
        refreshBtn.setOnClickListener { updateTap() }
        refreshSourcesBtn.setOnClickListener { fullTest() }
        updateText.setOnClickListener { startUpdate() }
        selfTestBtn.setOnClickListener { selfTest() }
        shareLogBtn.setOnClickListener { shareLog() }
        supportBtn.setOnClickListener { openBot() }
        renewBtn.setOnClickListener { openBot() }

        langEn.setOnClickListener { switchLanguage(Lang.EN) }
        langFa.setOnClickListener { switchLanguage(Lang.FA) }
        paintLanguage()

        modeFast.setOnClickListener { pickMode(ConfigBuilder.MODE_FAST) }
        modeStable.setOnClickListener { pickMode(ConfigBuilder.MODE_STABLE) }
        modeEmergency.setOnClickListener { pickMode(ConfigBuilder.MODE_EMERGENCY) }

        // 3 Pro: routing, per-app proxy, AMOLED, and a tap-to-pick server list
        routeAll.setOnClickListener { pickRouting("all") }
        routeLan.setOnClickListener { pickRouting("bypasslan") }
        routeIran.setOnClickListener { pickRouting("bypassiran") }
        paintRouting()
        appsBtn.setOnClickListener { showAppsDialog() }
        themeDark.setOnClickListener { pickTheme("dark") }
        themeAmoled.setOnClickListener { pickTheme("amoled") }
        themeLight.setOnClickListener { pickTheme("light") }
        paintTheme()
        muxBox.isChecked = Prefs.mux(this)
        muxBox.setOnCheckedChangeListener { _, v ->
            Prefs.setMux(this, v)
            applyAndReconnect()
        }
        setupDnsSpinner()
        scanBtn.setOnClickListener { startQrScan() }
        showQrBtn.setOnClickListener { showMyQr() }
        detailText.setOnClickListener { showServerPicker() }

        updateUrlField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                saveAndCheck()
                true
            } else {
                false
            }
        }

        startJungle()
        checkUpdate()
        askBatteryExemption()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        val code = Prefs.subKey(this)
        if (code.isBlank()) {
            Core.log("waiting for your code — paste it, then tap the big button")
        } else {
            recheckPlan()
        }
        render(Core.state.value)
        // 3 Pro: a deep link (jungleman:// / vless:// …) imports on launch
        intent?.dataString?.let { handleImported(it) }
    }

    // -------------------------------------------------------------- language
    private fun switchLanguage(tag: String) {
        if (Lang.current(this) == tag) {
            return
        }
        Lang.save(this, tag)
        Core.log("language -> " + tag)
        recreate()      // attachBaseContext re-reads the choice and rebuilds every string
    }

    private fun paintLanguage() {
        val fa = Lang.current(this) == Lang.FA
        fun chip(v: TextView, on: Boolean) {
            v.setBackgroundResource(if (on) R.drawable.jg_chip_on else R.drawable.jg_chip)
            v.setTextColor(if (on) col(R.color.lime) else col(R.color.jsoft))
        }
        chip(langEn, !fa)
        chip(langFa, fa)
    }

    // ------------------------------------------------- bottom navigation
    /** HOME / SERVERS / LOGS / SETTINGS — switching never loses state because
     *  each pane is a real view, just hidden, not destroyed. */
    private fun selectTab(tab: String) {
        homePane.visibility = if (tab == "home") View.VISIBLE else View.GONE
        serversPane.visibility = if (tab == "servers") View.VISIBLE else View.GONE
        logsPane.visibility = if (tab == "logs") View.VISIBLE else View.GONE
        settingsPane.visibility = if (tab == "settings") View.VISIBLE else View.GONE
        val lime = col(R.color.lime)
        val dim = col(R.color.jsoft)
        fun paint(navId: Int, iconId: Int, labelId: Int, on: Boolean) {
            findViewById<ImageView>(iconId).setColorFilter(if (on) lime else dim)
            findViewById<TextView>(labelId).setTextColor(if (on) lime else dim)
            findViewById<LinearLayout>(navId).alpha = if (on) 1f else 0.72f
        }
        paint(R.id.navHome, R.id.navHomeIcon, R.id.navHomeLabel, tab == "home")
        paint(R.id.navServers, R.id.navServersIcon, R.id.navServersLabel, tab == "servers")
        paint(R.id.navLogs, R.id.navLogsIcon, R.id.navLogsLabel, tab == "logs")
        paint(R.id.navSettings, R.id.navSettingsIcon, R.id.navSettingsLabel, tab == "settings")
    }

    // --------------------------------------------------------------- visuals
    private fun startJungle() {
        // three ripples breathing out of the power button
        listOf(R.id.ripple1, R.id.ripple2, R.id.ripple3).forEachIndexed { i, id ->
            val v = findViewById<View>(id)
            val a = ObjectAnimator.ofPropertyValuesHolder(
                v,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 0.82f, 1.16f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.82f, 1.16f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.55f, 0f)
            )
            a.duration = 2800
            a.startDelay = i * 930L
            a.repeatCount = ValueAnimator.INFINITE
            a.interpolator = LinearInterpolator()
            a.start()
            anims.add(a)
        }

        // the dashed orbit turns once every 32 s
        findViewById<View>(R.id.orbit)?.let { v ->
            val a = ObjectAnimator.ofFloat(v, View.ROTATION, 0f, 360f)
            a.duration = 32_000
            a.repeatCount = ValueAnimator.INFINITE
            a.interpolator = LinearInterpolator()
            a.start()
            anims.add(a)
        }

        // the glow behind the button breathes
        val h = ObjectAnimator.ofFloat(halo, View.ALPHA, 0.45f, 0.85f)
        h.duration = 3400
        h.repeatCount = ValueAnimator.INFINITE
        h.repeatMode = ValueAnimator.REVERSE
        h.interpolator = AccelerateDecelerateInterpolator()
        h.start()
        anims.add(h)

        // the code card slides in once, so the screen never feels static
        card.alpha = 0f
        card.translationY = 36f
        card.animate().alpha(1f).translationY(0f).setDuration(520).setStartDelay(120).start()
    }

    private fun pulse(v: View) {
        v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(110).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(160)
                .setInterpolator(OvershootInterpolator(2f)).start()
        }.start()
    }

    /** The code box turns red and shakes — the clearest way to say "this is wrong". */
    private fun flashInput(message: String) {
        hintText.text = message
        hintText.setTextColor(col(R.color.jred))
        inputRow.setBackgroundResource(R.drawable.jg_input_err)
        val x = inputRow.translationX
        inputRow.animate().translationX(x + 12f).setDuration(55).withEndAction {
            inputRow.animate().translationX(x - 12f).setDuration(55).withEndAction {
                inputRow.animate().translationX(x).setDuration(55).start()
            }.start()
        }.start()
        inputRow.postDelayed({
            if (inputRow.isAttachedToWindow) {
                inputRow.setBackgroundResource(R.drawable.jg_input)
                hintText.setTextColor(col(R.color.jdim))
                hintText.text = getString(R.string.card_hint)
            }
        }, 1600)
        toast(message)
    }

    // ----------------------------------------------------------------- modes
    private fun pickMode(mode: String) {
        Prefs.setMode(this, mode)
        renderMode(mode)
        if (Core.state.value.running) {
            toast(getString(R.string.t_mode_changed))
            PvVpnService.stop(this)
            uiScope.launch {
                delay(600)
                connect()
            }
        }
    }

    private fun renderMode(mode: String) {
        val fast = mode == ConfigBuilder.MODE_FAST
        val stable = mode == ConfigBuilder.MODE_STABLE
        fun chip(v: TextView, on: Boolean) {
            v.setBackgroundResource(if (on) R.drawable.jg_chip_on else R.drawable.jg_chip)
            v.setTextColor(if (on) col(R.color.lime) else col(R.color.jsoft))
        }
        chip(modeFast, fast)
        chip(modeStable, stable)
        chip(modeEmergency, !fast && !stable)
        stableRow.visibility = if (stable) View.VISIBLE else View.GONE
        modeHint.text = getString(
            when (mode) {
                ConfigBuilder.MODE_STABLE -> R.string.hint_stable
                ConfigBuilder.MODE_EMERGENCY -> R.string.hint_emergency
                else -> R.string.hint_fast
            }
        )
    }

    // ------------------------------------------------------- 3 Pro controls
    private fun pickRouting(r: String) {
        Prefs.setRouting(this, r)
        paintRouting()
        applyAndReconnect()
    }

    private fun paintRouting() {
        val r = Prefs.routing(this)
        fun chip(v: TextView, on: Boolean) {
            v.setBackgroundResource(if (on) R.drawable.jg_chip_on else R.drawable.jg_chip)
            v.setTextColor(if (on) col(R.color.lime) else col(R.color.jsoft))
        }
        chip(routeAll, r == "all")
        chip(routeLan, r == "bypasslan")
        chip(routeIran, r == "bypassiran")
    }

    /** changing routing / apps / server only takes effect on a fresh tunnel */
    private fun applyAndReconnect() {
        if (Core.state.value.running) {
            toast(getString(R.string.t_mode_changed))
            PvVpnService.stop(this)
            uiScope.launch {
                delay(600)
                connect()
            }
        }
    }

    /** Hiddify-style server list: tap the stats line, pick Auto or one server. */
    private fun showServerPicker() {
        if (candidates.isEmpty()) {
            toast(getString(R.string.configs_none))
            return
        }
        val labels = ArrayList<String>()
        labels.add(getString(R.string.auto_best))
        candidates.forEach { link ->
            labels.add("${LinkParser.nameOf(link).take(34)}  ·  ${LinkParser.protocolOf(link)}")
        }
        val checked = if (Prefs.mode(this) == ConfigBuilder.MODE_STABLE) Prefs.pinnedIndex(this) + 1 else 0
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.server_picker)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                d.dismiss()
                if (which == 0) {
                    Prefs.setMode(this, ConfigBuilder.MODE_FAST)
                    renderMode(ConfigBuilder.MODE_FAST)
                } else {
                    Prefs.setMode(this, ConfigBuilder.MODE_STABLE)
                    Prefs.setPinnedIndex(this, which - 1)
                    renderMode(ConfigBuilder.MODE_STABLE)
                    loadCandidates()
                }
                applyAndReconnect()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Hiddify-style per-app proxy: off / only-these / except-these. */
    private fun showAppsDialog() {
        val pm = packageManager
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pkgs = pm.queryIntentActivities(launch, 0)
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName }
            .sorted()
        if (pkgs.isEmpty()) {
            toast(getString(R.string.apps_none))
            return
        }
        val labels = pkgs.map {
            runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrDefault(it)
        }
        val modes = arrayOf(getString(R.string.apps_off), getString(R.string.apps_allow), getString(R.string.apps_deny))
        val cur = when (Prefs.appsMode(this)) { "allow" -> 1; "deny" -> 2; else -> 0 }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.apps_title)
            .setSingleChoiceItems(modes, cur) { d, which ->
                d.dismiss()
                val mode = when (which) { 1 -> "allow"; 2 -> "deny"; else -> "off" }
                Prefs.setAppsMode(this, mode)
                if (mode == "off") {
                    applyAndReconnect()
                    return@setSingleChoiceItems
                }
                val selected = Prefs.apps(this).toSet()
                val checked = BooleanArray(pkgs.size) { pkgs[it] in selected }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.apps_choose)
                    .setMultiChoiceItems(labels.toTypedArray(), checked) { _, i, v -> checked[i] = v }
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        Prefs.setApps(this, pkgs.filterIndexed { i, _ -> checked[i] })
                        applyAndReconnect()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .show()
    }

    // ---------------------------------------------------- 3 Pro: theme / dns
    private fun pickTheme(t: String) {
        Prefs.setTheme(this, t)
        recreate()      // attachBaseContext re-applies the night mode
    }

    private fun paintTheme() {
        val t = Prefs.theme(this)
        fun chip(v: TextView, on: Boolean) {
            v.setBackgroundResource(if (on) R.drawable.jg_chip_on else R.drawable.jg_chip)
            v.setTextColor(if (on) col(R.color.lime) else col(R.color.jsoft))
        }
        chip(themeDark, t == "dark")
        chip(themeAmoled, t == "amoled")
        chip(themeLight, t == "light")
    }

    private fun setupDnsSpinner() {
        val opts = listOf("cf", "google", "quad9", "local")
        val labels = listOf("Cloudflare (1.1.1.1)", "Google (8.8.8.8)", "Quad9 (9.9.9.9)", "Local (phone)")
        dnsSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        dnsSpinner.setSelection(opts.indexOf(Prefs.dnsServer(this)).coerceAtLeast(0))
        dnsSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val want = opts[pos]
                if (want != Prefs.dnsServer(this@MainActivity)) {
                    Prefs.setDnsServer(this@MainActivity, want)
                    applyAndReconnect()
                }
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
    }

    // ---------------------------------------------------- 3 Pro: QR + import
    private fun startQrScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchScan()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private var scanCamera: android.hardware.Camera? = null

    /** live camera preview decoded frame-by-frame with zxing (no extra app needed) */
    private fun launchScan() {
        val surface = android.view.SurfaceView(this)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.qr_prompt)
            .setView(surface)
            .setOnDismissListener { stopScan() }
            .show()
        surface.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(h: android.view.SurfaceHolder) {
                try {
                    @Suppress("DEPRECATION")
                    val cam = android.hardware.Camera.open()
                    scanCamera = cam
                    cam.setPreviewDisplay(h)
                    cam.setDisplayOrientation(90)
                    cam.setPreviewCallback { data, camera ->
                        val size = camera.parameters.previewSize ?: return@setPreviewCallback
                        val src = com.google.zxing.PlanarYUVLuminanceSource(
                            data, size.width, size.height, 0, 0, size.width, size.height, false)
                        val bmp = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(src))
                        val res = runCatching {
                            com.google.zxing.qrcode.QRCodeReader().decode(bmp)
                        }.getOrNull()
                        if (res != null && res.text.isNotBlank()) {
                            dialog.dismiss()
                            handleImported(res.text)
                        }
                    }
                    cam.startPreview()
                } catch (e: Exception) {
                    toast(getString(R.string.qr_no_camera))
                    dialog.dismiss()
                }
            }
            override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: android.view.SurfaceHolder) { stopScan() }
        })
    }

    private fun stopScan() {
        runCatching {
            scanCamera?.setPreviewCallback(null)
            scanCamera?.stopPreview()
            scanCamera?.release()
        }
        scanCamera = null
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.dataString?.let { handleImported(it) }
    }

    /** a scanned / deep-linked / pasted payload: a code, or one own-server link */
    private fun handleImported(raw: String) {
        val text = raw.trim()
        if (looksLikeCode(text)) {
            updateUrlField.setText(normalizeCode(text))
            saveCode()
            startFlow(Prefs.subKey(this), connectAfter = false)
            toast(getString(R.string.import_code))
            return
        }
        if (text.contains("://")) {
            Prefs.setOwnLink(this, text)
            ownLinkField.setText(text)
            toast(getString(R.string.import_link))
            return
        }
        toast(getString(R.string.import_bad))
    }

    /** show the customer's own code as a QR, so another phone can scan it */
    private fun showMyQr() {
        val code = Prefs.subKey(this)
        if (code.isBlank()) {
            toast(getString(R.string.e_need_code))
            return
        }
        val matrix = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 512, 512)
        val bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.RGB_565)
        for (x in 0 until 512) for (y in 0 until 512) {
            bmp.setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        }
        val iv = ImageView(this).apply {
            setImageBitmap(bmp)
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(40, 40, 40, 40)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.qr_title)
            .setView(iv)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun humanSize(b: Long): String {
        val mb = b / 1048576.0
        return if (mb < 1024) String.format("%.1f MB", mb) else String.format("%.2f GB", mb / 1024)
    }

    /** FREE FLOW: no code, no gate — fetch the curated list if we have none, then connect. */
    private fun powerTapFree() {
        val s = Core.state.value
        if (s.running) {
            PvVpnService.stop(this)
            return
        }
        if (s.busy || flowBusy) {
            toast(getString(R.string.t_busy_connecting))
            return
        }
        flowBusy = true
        btnLabel.text = getString(R.string.btn_checking)
        statusSub.text = getString(R.string.sub_checking)
        uiScope.launch {
            try {
                val have = candidates.isNotEmpty()
                if (have) {
                    connect()
                } else {
                    toast(getString(R.string.t_fetching))
                    fetchFreeList { ok -> if (ok) connect() }
                }
            } finally {
                flowBusy = false
                render(Core.state.value)
            }
        }
    }

    /** the curated elite list — served by the bot's Worker at /free, no code needed */
    private fun fetchFreeList(done: (Boolean) -> Unit = {}) {
        val bases = Endpoint.load(this)
        if (bases.isEmpty()) {
            toast(getString(R.string.e_not_configured))
            Core.log("endpoint.txt is empty — nothing to fetch")
            done(false)
            return
        }
        Prefs.setListCode(this, "free")
        runRefresh({
            var links = emptyList<String>()
            for (base in bases) {
                links = Sources.fetchLocked(Endpoint.free(base)) { Core.log(it) }
                if (links.isNotEmpty()) {
                    Core.log("free list from $base")
                    break
                }
                Core.log("no free list from $base — trying the next address")
            }
            links
        }, done)
    }

    /** 5 servers, 5 countries — the rows on the home screen. */
    private fun paintServerList() {
        serverList.removeAllViews()
        serverRows = mutableListOf()
        val mode = Prefs.mode(this)
        val pin = Prefs.pinnedIndex(this)

        fun row(flagAndText: String, selected: Boolean, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = flagAndText
                textSize = 12f
                setTextColor(col(if (selected) R.color.lime else R.color.jwhite))
                setTypeface(typeface, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                background = getDrawable(if (selected) R.drawable.jg_chip_on else R.drawable.jg_quote)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                foreground = getDrawable(android.R.drawable.list_selector_background)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
                setOnClickListener { onClick() }
            }
            serverList.addView(tv)
            serverRows.add(tv)
        }

        // AUTO — the smart switch (urltest) always first
        row(getString(R.string.srv_auto), mode == ConfigBuilder.MODE_FAST) {
            Prefs.setMode(this, ConfigBuilder.MODE_FAST)
            renderMode(ConfigBuilder.MODE_FAST)
            paintServerList()
            Core.log("server mode -> auto (fastest)")
        }

        if (candidates.isEmpty()) {
            val tv = TextView(this).apply {
                text = getString(R.string.configs_none)
                textSize = 11f
                setTextColor(col(R.color.jdim))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            serverList.addView(tv)
            return
        }

        val flags = mapOf(
            "US" to "🇺🇸", "KR" to "🇰🇷", "AE" to "🇦🇪", "DE" to "🇩🇪", "FI" to "🇫🇮"
        )
        val names = mapOf(
            "US" to getString(R.string.country_US), "KR" to getString(R.string.country_KR),
            "AE" to getString(R.string.country_AE), "DE" to getString(R.string.country_DE),
            "FI" to getString(R.string.country_FI)
        )
        candidates.forEachIndexed { i, link ->
            val name = LinkParser.nameOf(link).trim()
            val cc = name.takeWhile { it != ' ' }.uppercase().let { if (it.length == 2) it else "" }
            val flag = flags[cc] ?: "🌐"
            val label = names[cc] ?: cc.ifEmpty { name.take(24) }
            val speed = name.substringAfter("·", "").trim()
            val selected = mode == ConfigBuilder.MODE_STABLE && pin == i
            val suffix = if (speed.isNotBlank()) "  ·  $speed" else ""
            row("$flag  $label$suffix", selected) {
                Prefs.setMode(this, ConfigBuilder.MODE_STABLE)
                Prefs.setPinnedIndex(this, i)
                renderMode(ConfigBuilder.MODE_STABLE)
                paintServerList()
                Core.log("server pinned -> ${cc.ifEmpty { "#${i + 1}" }}")
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // --------------------------------------------------------------- the flow
    /** The big button: save what is typed, verify it with the seller, then connect. */
    private fun powerTap() {
        // free era: no code, no gate — straight to the curated 5
        if (Prefs.freeMode(this)) { powerTapFree(); return }
        val s = Core.state.value
        if (s.running) {
            PvVpnService.stop(this)
            return
        }
        if (s.busy || flowBusy) {
            toast(getString(R.string.t_busy_connecting))
            return
        }
        val typed = updateUrlField.text.toString().trim()
        var code = Prefs.subKey(this)
        if (typed.isNotBlank()) {
            if (typed.contains("://")) {
                flashInput(getString(R.string.e_link))
                return
            }
            if (!looksLikeCode(typed)) {
                flashInput(getString(R.string.e_not_code))
                return
            }
            val n = normalizeCode(typed)
            if (n != code) {
                Prefs.setSub(this, n, Prefs.subExp(this))
                Prefs.setUpdateUrl(this, "")
                updateUrlField.setText(n)
                Core.log("code saved: $n")
                code = n
            }
        }
        if (code.isBlank()) {
            flashInput(getString(R.string.e_need_code))
            updateUrlField.requestFocus()
            return
        }
        startFlow(code, connectAfter = true)
    }

    /**
     * True only for text that really is a subscription code: JM-XXXX-XXXX-XXXX
     * (or the old JM-XXXX-XXXX), using the code alphabet (no 0/O/1/I).
     * Random clipboard text — a link, a phone number, a sentence — must NEVER
     * be turned into a fake "code" and saved over the customer's real one.
     */
    private fun looksLikeCode(s: String): Boolean {
        val n = normalizeCode(s)
        // full alnum alphabet: legacy / hand-typed codes may contain 0 and 1.
        // What must NEVER pass is a link, a sentence, a phone number, etc.
        return n.matches(Regex("JM-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}")) ||
            n.matches(Regex("JM-[A-Z0-9]{4}-[A-Z0-9]{4}"))
    }

    /** PASTE: clipboard -> field -> live check, in one tap. */
    private fun pasteCode() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip
        val raw = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }.trim()

        if (raw.isBlank()) {
            flashInput(getString(R.string.e_clip_empty))
            return
        }
        if (raw.contains("://")) {
            flashInput(getString(R.string.e_link))
            return
        }
        // HARD RULE: only a real JM code may enter the box. Anything else in
        // the clipboard is rejected here — the saved code stays untouched.
        if (!looksLikeCode(raw)) {
            flashInput(getString(R.string.e_not_code))
            return
        }
        val code = normalizeCode(raw)
        updateUrlField.setText(code)
        updateUrlField.setSelection(code.length)
        pasteBtn.text = getString(R.string.pasted)
        pasteBtn.postDelayed(
            { if (pasteBtn.isAttachedToWindow) pasteBtn.text = getString(R.string.paste) },
            1300
        )
        Core.log("code pasted: $code")
        saveCode()                       // store it silently
        startFlow(code, connectAfter = false)
    }

    /** SAVE: store the typed code, verify it with the seller, then check for an update. */
    private fun saveAndCheck() {
        if (!saveCode()) return
        startFlow(Prefs.subKey(this), connectAfter = false)
    }

    private fun saveCode(): Boolean {
        val typed = updateUrlField.text.toString().trim()
        if (typed.contains("://")) {
            flashInput(getString(R.string.e_link))
            return false
        }
        // only a real JM-shaped code may be saved — random text can never
        // overwrite the customer's working code (the old bug)
        if (!looksLikeCode(typed)) {
            flashInput(getString(R.string.e_enter_code))
            updateUrlField.requestFocus()
            return false
        }
        val code = normalizeCode(typed)
        if (code != Prefs.subKey(this)) {
            // a different code must not inherit the previous code's configs
            Gate.forget(this, code)
            candidates = emptyList()
            Core.log("code changed — old list wiped")
        }
        Prefs.setSub(this, code, Prefs.subExp(this))
        Prefs.setUpdateUrl(this, "")
        Prefs.setOwnLink(this, ownLinkField.text.toString())
        Prefs.setAggressive(this, aggressiveBox.isChecked)
        Prefs.setPinnedIndex(this, pinSpinner.selectedItemPosition.coerceAtLeast(0))
        if (updateUrlField.text.toString() != code) updateUrlField.setText(code)
        Core.log("saved · code $code")
        toast(getString(R.string.t_saved))
        renderPlan()
        return true
    }

    /**
     * One place for "check this code, then maybe connect".
     * ok        -> pull a fresh list if we have none, then connect
     * offline   -> connect anyway with the configs already on the phone
     * revoked / expired / no endpoint -> say it clearly and stay off
     */
    private fun startFlow(code: String, connectAfter: Boolean) {
        if (flowBusy) return
        flowBusy = true
        btnLabel.text = getString(R.string.btn_checking)
        statusSub.text = getString(R.string.sub_checking)
        uiScope.launch {
            try {
                val verdict = withContext(Dispatchers.IO) {
                    runCatching { checkCode(code) }.getOrNull()
                }
                Core.log("code $code → ${verdict ?: "could not check (offline)"}")
                Prefs.setPlanState(this@MainActivity, verdict ?: "offline")
                renderPlan()

                when (verdict) {
                    "noendpoint" -> flashInput(getString(R.string.e_no_endpoint))
                    "revoked" -> flashInput(getString(R.string.e_revoked))
                    "expired" -> flashInput(getString(R.string.e_expired))
                    "unknown" -> flashInput(getString(R.string.e_code_unknown))
                    "badjson" -> flashInput(getString(R.string.e_server_odd, lastServerReason))
                    "ok" -> {
                        val haveList = candidates.isNotEmpty() ||
                            Prefs.ownLink(this@MainActivity).isNotBlank()
                        if (connectAfter) {
                            if (haveList) {
                                connect()
                            } else {
                                toast(getString(R.string.t_fetching))
                                fetchLockedList { ok -> if (ok) connect() }
                            }
                        } else {
                            toast(getString(R.string.t_code_ok))
                            if (!haveList) fetchLockedList()
                        }
                    }
                    else -> {
                        // offline: a code that was ALREADY confirmed online may keep
                        // working for a few days (Gate decides). A code that was never
                        // confirmed gets nothing — that is the paid lock.
                        val allowed = Gate.canStart(this@MainActivity)
                        if (connectAfter && allowed) {
                            Core.log("offline — last real check is still inside the grace window")
                            connect()
                        } else if (connectAfter) {
                            flashInput(getString(R.string.e_offline_lock, lastServerReason))
                        } else {
                            toast(getString(R.string.e_server_reason, lastServerReason))
                        }
                    }
                }
            } finally {
                flowBusy = false
                render(Core.state.value)
            }
        }
    }

    private fun connect() {
        // ONE gate for every way into the tunnel (button, tile, service)
        when (Gate.state(this)) {
            Gate.NO_CODE -> {
                flashInput(getString(R.string.e_need_code))
                return
            }
            Gate.REVOKED -> {
                toast(getString(R.string.e_revoked))
                Core.log("code revoked — refusing to connect")
                return
            }
            Gate.EXPIRED -> {
                toast(getString(R.string.e_expired))
                Core.log("plan expired — not connecting")
                return
            }
            Gate.NEVER_VERIFIED -> {
                flashInput(getString(R.string.e_verify_needed))
                Core.log("code never confirmed by the server — the lock stays closed")
                return
            }
            Gate.STALE -> {
                flashInput(getString(R.string.e_verify_stale))
                Core.log("last server check is older than 3 days — asking for internet")
                return
            }
            Gate.NO_LIST -> {
                toast(getString(R.string.e_update_first))
                return
            }
        }
        Prefs.setPinnedIndex(this, pinSpinner.selectedItemPosition.coerceAtLeast(0))
        val prepare = VpnService.prepare(this)
        if (prepare != null) vpnPermission.launch(prepare) else PvVpnService.start(this)
    }

    /** UPDATE: a new code in the box wins; otherwise just pull a fresh list. */
    private fun updateTap() {
        if (refreshing) {
            toast(getString(R.string.t_busy_update))
            return
        }
        pulse(refreshBtn)
        val typed = updateUrlField.text.toString().trim()
        val stored = Prefs.subKey(this)
        if (typed.isNotBlank() && normalizeCode(typed) != stored) {
            saveAndCheck()
            return
        }
        if (stored.isBlank()) {
            flashInput(getString(R.string.e_need_code_update))
            return
        }
        fetchLockedList()
    }

    /** FULL TEST: the third-party sources, still closed to anyone without a live code. */
    private fun fullTest() {
        val code = Prefs.subKey(this)
        if (code.isBlank()) {
            flashInput(getString(R.string.e_need_code_test))
            return
        }
        if (refreshing) {
            toast(getString(R.string.t_busy_test))
            return
        }
        pulse(refreshSourcesBtn)
        uiScope.launch {
            val verdict = withContext(Dispatchers.IO) {
                runCatching { checkCode(code) }.getOrNull()
            }
            if (verdict != "ok") {
                toast(
                    when (verdict) {
                        "expired" -> getString(R.string.e_expired)
                        "revoked" -> getString(R.string.e_revoked)
                        else -> getString(R.string.t_offline_test)
                    }
                )
                Core.log("public sources closed — code $verdict")
                return@launch
            }
            // there are no public sources any more: FULL TEST re-downloads YOUR
            // list and then probes the whole chain, line by line, into the log
            runRefresh(
                {
                    var links = emptyList<String>()
                    for (base in Endpoint.load(this@MainActivity)) {
                        links = Sources.fetchLocked(Endpoint.sub(base, code)) { Core.log(it) }
                        if (links.isNotEmpty()) break
                    }
                    links
                },
                done = { ok ->
                    uiScope.launch {
                        val lines = withContext(Dispatchers.IO) { Net.selfTest() }
                        lines.forEach { Core.log(it) }
                        toast(getString(if (ok) R.string.t_test_done else R.string.t_nothing))
                    }
                }
            )
        }
    }

    private fun selfTest() {
        toast(getString(R.string.t_selftest))
        uiScope.launch {
            Core.log("self test started")
            val lines = withContext(Dispatchers.IO) { Net.selfTest() }
            lines.forEach { Core.log(it) }
            Core.log("self test finished")
        }
    }

    // ------------------------------------------------------------------ data
    private fun loadCandidates() {
        candidates = Sources.loadLinks(filesDir)
        val labels = candidates.mapIndexed { i, link ->
            val name = LinkParser.nameOf(link)
            "${i + 1}. ${name.take(40)} [${LinkParser.protocolOf(link)}]"
        }
        if (labels.isEmpty()) {
            pinSpinner.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_item, listOf("— no configs —")
            )
        } else {
            pinSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            pinSpinner.setSelection(Prefs.pinnedIndex(this).coerceIn(0, labels.size - 1))
        }
        showCount()
        paintServerList()
    }

    /** Only a stored code can pull a list, and it comes from the seller's Worker. */
    private fun fetchLockedList(done: (Boolean) -> Unit = {}) {
        if (Prefs.freeMode(this)) { fetchFreeList(done); return }
        val code = Prefs.subKey(this)
        if (code.isBlank()) {
            Core.log("no code — refusing to download a list")
            done(false)
            return
        }
        val bases = Endpoint.load(this)
        if (bases.isEmpty()) {
            toast(getString(R.string.e_not_configured))
            Core.log("endpoint.txt is empty — nothing to fetch")
            done(false)
            return
        }
        Prefs.setListCode(this, code)
        runRefresh({
            var links = emptyList<String>()
            for (base in bases) {
                links = Sources.fetchLocked(Endpoint.sub(base, code)) { Core.log(it) }
                if (links.isNotEmpty()) {
                    Core.log("list from $base")
                    break
                }
                Core.log("no list from $base — trying the next address")
            }
            links
        }, done)
    }

    private fun runRefresh(block: () -> List<String>, done: (Boolean) -> Unit = {}) {
        if (refreshing) {
            done(false)
            return
        }
        refreshing = true
        refreshBtn.isEnabled = false
        refreshSourcesBtn.isEnabled = false
        uiScope.launch {
            var ok = false
            try {
                val links = withContext(Dispatchers.IO) { block() }
                if (links.isNotEmpty()) {
                    Sources.save(filesDir, links)
                    Prefs.setLastRefresh(this@MainActivity, System.currentTimeMillis())
                    Prefs.setDnsStage(this@MainActivity, 0)
                    Core.log("${links.size} configs saved")
                    toast(getString(R.string.t_configs_ready, links.size))
                    loadCandidates()
                    ok = true
                } else {
                    toast(getString(R.string.t_nothing))
                }
            } catch (e: Exception) {
                Core.log("Error: ${e.message}")
            } finally {
                refreshing = false
                refreshBtn.isEnabled = true
                refreshSourcesBtn.isEnabled = true
            }
            done(ok)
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

    /** last thing the server said (or why it could not answer) — shown to the seller */
    private var lastServerReason = ""

    /**
     * Asks the seller's Worker about one code. Tries every address in
     * endpoint.txt in order (a backup domain costs nothing) and remembers the
     * real reason when it fails, so the screen never just says "no internet".
     *
     * Answers: ok / expired / revoked / unknown / offline / noendpoint / badjson
     */
    private fun checkCode(code: String): String {
        val bases = Endpoint.load(this)
        if (bases.isEmpty()) {
            lastServerReason = "endpoint.txt"
            return "noendpoint"
        }
        lastServerReason = ""
        var answered = false
        for (base in bases) {
            try {
                val raw = Net.getText(Endpoint.check(base, code), 12_000)
                answered = true
                val o = org.json.JSONObject(raw)
                val state = o.optString("state")
                val exp = o.optString("exp")
                if (exp.isNotBlank()) Prefs.setSub(this, code, exp)
                when (state) {
                    "ok" -> {
                        Prefs.setVerifiedAt(this, System.currentTimeMillis())
                        Prefs.setListCode(this, code)
                        Core.log("server ok · $base · exp=$exp")
                        return if (exp.isNotBlank() && daysLeft() < 0) "expired" else "ok"
                    }
                    "expired" -> {
                        Core.log("server says expired · $base")
                        return "expired"
                    }
                    "revoked" -> {
                        Core.log("server says revoked · $base")
                        return "revoked"
                    }
                    "unknown" -> {
                        Core.log("server does not know this code · $base")
                        lastServerReason = "unknown"
                        return "unknown"
                    }
                    else -> {
                        lastServerReason = "badjson"
                        Core.log("unexpected answer · $base · ${raw.take(120)}")
                    }
                }
            } catch (e: Exception) {
                lastServerReason = (e.message ?: e.javaClass.simpleName).take(40)
                Core.log("server failed · $base · ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return if (answered) "badjson" else "offline"
    }

    /** Re-checks the code on start; a revoked code is caught within seconds. */
    private fun recheckPlan() {
        if (Prefs.freeMode(this)) return
        val code = Prefs.subKey(this)
        if (code.isBlank()) return
        uiScope.launch {
            val verdict = withContext(Dispatchers.IO) {
                runCatching { checkCode(code) }.getOrNull()
            }
            if (verdict != null) {
                Prefs.setPlanState(this@MainActivity, verdict)
                renderPlan()
                if (verdict == "revoked" || verdict == "expired") {
                    Core.log("plan $code → $verdict — disconnecting")
                    if (Core.state.value.running) PvVpnService.stop(this@MainActivity)
                }
            }
        }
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

    private fun renderPlan() {
        val code = Prefs.subKey(this)
        val state = Prefs.planState(this)
        val left = daysLeft()
        planText.text = when {
            code.isBlank() -> getString(R.string.plan_none)
            state == "revoked" -> getString(R.string.plan_revoked, code)
            state == "expired" || left < 0 -> getString(R.string.plan_expired, code)
            state == "ok" ->
                if (left != Long.MAX_VALUE) getString(R.string.plan_ok_days, code, left.toInt())
                else getString(R.string.plan_ok_forever, code)
            else -> getString(R.string.plan_unknown, code)
        }
        proChip.text = when {
            code.isBlank() -> getString(R.string.chip_no_code)
            state == "revoked" -> getString(R.string.chip_blocked)
            state == "expired" || left < 0 -> getString(R.string.chip_expired)
            else -> getString(R.string.chip_pro)
        }
    }

    private fun showCount() {
        val n = Sources.load(filesDir).size
        val last = Prefs.lastRefresh(this)
        countText.text = if (n == 0) {
            getString(R.string.configs_none)
        } else if (last > 0) {
            getString(
                R.string.configs_count,
                n,
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                    .format(java.util.Date(last))
            )
        } else {
            getString(R.string.configs_count_plain, n)
        }
    }

    // ---------------------------------------------------------------- ui loop
    override fun onStart() {
        super.onStart()
        collectJob = uiScope.launch { Core.state.collect { render(it) } }
    }

    /**
     * Coming back to the app must ALWAYS show the saved code — never whatever
     * happens to sit in the clipboard or was left half-typed in the box.
     * A different, fully-typed NEW code is kept (the customer may be switching
     * codes on purpose); anything else is reset to the stored one.
     */
    override fun onResume() {
        super.onResume()
        val saved = Prefs.subKey(this)
        val shown = updateUrlField.text.toString().trim()
        if (saved.isNotBlank() && shown != saved && !looksLikeCode(shown)) {
            updateUrlField.setText(saved)
            Core.log("code box restored to the saved code on resume")
        }
    }

    override fun onStop() {
        collectJob?.cancel()
        collectJob = null
        super.onStop()
    }

    override fun onDestroy() {
        anims.forEach { runCatching { it.cancel() } }
        anims.clear()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun render(s: CoreState) {
        val online = s.running && s.message.startsWith("Online")
        val busy = s.busy || flowBusy

        statusText.text = getString(
            when {
                busy -> R.string.st_connecting
                online -> R.string.st_connected
                s.running -> R.string.st_limited
                else -> R.string.st_disconnected
            }
        )
        statusSub.text = getString(
            when {
                busy -> R.string.sub_secure
                online -> R.string.sub_protected
                s.running -> R.string.sub_no_traffic
                else -> R.string.sub_tap
            }
        )
        btnLabel.text = getString(
            when {
                busy -> R.string.btn_connecting
                s.running -> R.string.btn_disconnect
                else -> R.string.btn_connect
            }
        )
        dot.setBackgroundResource(
            when {
                online -> R.drawable.jg_dot_on
                s.running || busy -> R.drawable.jg_dot_busy
                else -> R.drawable.jg_dot_off
            }
        )
        connectBtn.setBackgroundResource(
            when {
                s.running -> R.drawable.jg_power_on
                busy -> R.drawable.jg_power_busy
                else -> R.drawable.jg_power_off
            }
        )
        btnLabel.setBackgroundResource(
            when {
                s.running -> R.drawable.jg_btnlabel_on
                busy -> R.drawable.jg_btnlabel_busy
                else -> R.drawable.jg_btnlabel_off
            }
        )
        btnLabel.setTextColor(
            if (s.running || busy) col(R.color.jink) else col(R.color.jwhite)
        )
        halo.setBackgroundResource(
            if (s.running) R.drawable.jg_halo_on else R.drawable.jg_halo_off
        )
        powerIcon.alpha = if (s.running) 1f else 0.92f
        val want = if (s.running) 1.03f else 1f
        if (stage.scaleX != want) {
            stage.animate().scaleX(want).scaleY(want).setDuration(260)
                .setInterpolator(AccelerateDecelerateInterpolator()).start()
        }

        detailText.text = if (s.running) {
            val modeLine = getString(
                when (s.mode) {
                    ConfigBuilder.MODE_STABLE -> R.string.mode_stable_line
                    ConfigBuilder.MODE_EMERGENCY -> R.string.mode_emergency_line
                    else -> R.string.mode_fast_line
                }
            )
            val head = when {
                s.outbound.isEmpty() -> modeLine
                s.delayMs > 0 ->
                    getString(R.string.line_route_ms, modeLine, s.outbound, s.delayMs.toInt())
                else -> getString(R.string.line_route, modeLine, s.outbound)
            }
            val tail = if (s.exitIp.isNotEmpty()) {
                getString(R.string.line_speed, s.exitIp, human(s.downSpeed), human(s.upSpeed))
            } else {
                getString(R.string.line_speed_no_ip, human(s.downSpeed), human(s.upSpeed))
            }
            "$head\n$tail"
        } else {
            s.message
        }
        // 3 Pro: live session card — duration + total traffic this session
        if (s.running && sessionStart == 0L) sessionStart = System.currentTimeMillis()
        if (!s.running) sessionStart = 0L
        sessionText.text = if (s.running && sessionStart > 0) {
            val secs = (System.currentTimeMillis() - sessionStart) / 1000
            val mm = secs / 60
            val ss = secs % 60
            getString(R.string.session_line, mm, ss, humanSize(s.totalDown), humanSize(s.totalUp))
        } else {
            getString(R.string.session_idle)
        }
        logText.text = s.logs.takeLast(16).joinToString("\n")
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.0f KB", bytes / 1_000.0)
        else -> "$bytes B"
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    /** theme-aware colour (light / dark / amoled) */
    private fun col(id: Int): Int = androidx.core.content.ContextCompat.getColor(this, id)

    // --------------------------------------------------------------- helpers
    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    /**
     * Support / renew / "How to get?" all open the seller's bot. The handle is
     * asked from the Worker (/info) once and then remembered, so changing the
     * bot name never needs a new APK.
     */
    private fun openBot() {
        // 1) a handle baked into the APK (assets/bot.txt) — always works, even
        //    with no internet at all, and the seller can edit it in 10 seconds
        val baked = bakedBot()
        if (baked.isNotBlank()) {
            PriBotsave(baked)
            openUrl("https://t.me/$baked")
            return
        }
        val cached = Prefs.botHandle(this)
        val weekAgo = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        // a cached handle is good for a week; after that the Worker is asked
        // again, so renaming the bot never leaves a dead button on the phone
        if (cached.isNotBlank() && Prefs.botHandleAt(this) > weekAgo) {
            openUrl("https://t.me/$cached")
            return
        }
        toast(getString(R.string.t_bot_lookup))
        uiScope.launch {
            val handle = withContext(Dispatchers.IO) {
                runCatching {
                    val bases = Endpoint.load(this@MainActivity)
                    var handle = ""
                    for (base in bases) {
                        handle = runCatching {
                            val o = org.json.JSONObject(Net.getText(Endpoint.info(base), 10_000))
                            o.optString("bot").removePrefix("@").trim()
                        }.getOrNull().orEmpty()
                        if (handle.isNotBlank()) break
                    }
                    handle
                }.getOrNull().orEmpty()
            }
            if (handle.isBlank()) {
                // offline: the old cached handle still beats doing nothing
                if (cached.isNotBlank()) {
                    openUrl("https://t.me/$cached")
                } else {
                    toast(getString(R.string.e_bot_unknown))
                    Core.log("could not read the bot handle from /info")
                }
                return@launch
            }
            Prefs.setBotHandle(this@MainActivity, handle)
            openUrl("https://t.me/$handle")
        }
    }

    /** @MyBot from assets/bot.txt — empty file means "ask the Worker instead" */
    private fun bakedBot(): String = try {
        assets.open("bot.txt").bufferedReader().use { r -> r.readText() }
            .lineSequence().map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            ?.removePrefix("https://t.me/")?.removePrefix("@")?.trim()
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_]{4,32}")) }
            ?: ""
    } catch (e: Exception) {
        ""
    }

    private fun PriBotsave(handle: String) = Prefs.setBotHandle(this, handle)

    private fun openUrl(u: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)))
        }.onFailure {
            toast(getString(R.string.e_no_browser))
            Core.log("open failed: ${it.javaClass.simpleName}")
        }
    }

    /** Everything needed to diagnose a problem, in one shareable message. */
    private fun shareLog() {
        val s = Core.state.value
        val body = buildString {
            appendLine("Jungle VPN ${versionName()}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Code ${Prefs.subKey(this@MainActivity)} · plan ${Prefs.planState(this@MainActivity)}")
            appendLine("Mode ${s.mode} · ${s.message} · ${s.outbound} ${s.delayMs}ms")
            appendLine("Exit IP ${s.exitIp.ifBlank { "-" }} · DNS stage ${Prefs.dnsStage(this@MainActivity)}")
            appendLine("---")
            s.logs.forEach { appendLine(it) }
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.share_log_subject))
            putExtra(Intent.EXTRA_TEXT, body)
        }
        runCatching { startActivity(Intent.createChooser(send, getString(R.string.share_log_title))) }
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
            toast(getString(R.string.t_battery))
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
            updateText.text = getString(R.string.update_ready, version)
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
            openUrl(BUILD_URL)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            toast(getString(R.string.t_allow_install))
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
        toast(getString(R.string.t_downloading, latestVersion))
        Core.log("downloading update $latestVersion")
        val target = java.io.File(getExternalFilesDir(null), "jungleman-update.apk")
        runCatching { if (target.exists()) target.delete() }
        try {
            val dm = getSystemService(android.app.DownloadManager::class.java)
            val req = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setTitle(getString(R.string.dl_title, latestVersion))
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
                        toast(getString(R.string.t_dl_failed))
                        openUrl(url)
                        return@launch
                    }
                }
                toast(getString(R.string.t_dl_slow))
            }
        } catch (t: Throwable) {
            toast(getString(R.string.t_dl_nostart))
            openUrl(url)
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
            toast(getString(R.string.t_open_file, file.name))
            Core.log("installer failed: ${t.javaClass.simpleName}")
        }
    }

    companion object {
        private const val RELEASES_API =
            "https://api.github.com/repos/biologyism/myvpn/releases/latest"
        private const val BUILD_URL =
            "https://github.com/biologyism/myvpn/actions/workflows/build-apk.yml"
    }
}
