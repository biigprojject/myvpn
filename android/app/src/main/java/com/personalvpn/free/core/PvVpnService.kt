package com.personalvpn.free.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.util.Log
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetAddress

class PvVpnService : VpnService(), CommandServerHandler {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var platform: BoxPlatform
    private var server: CommandServer? = null
    private var client: CommandClient? = null
    private var loopJob: Job? = null
    private var starting = false
    private var tunPfd: android.os.ParcelFileDescriptor? = null
    private var dnsRuntime: MasterDnsRuntime? = null
    @Volatile private var dnsActive = false

    @Volatile private var startingSecond = false
    @Volatile private var stopping = false
    @Volatile private var mode: String = ConfigBuilder.MODE_FAST
    @Volatile private var mainSelected: String = ""
    @Volatile private var autoSelected: String = ""
    @Volatile private var ownDelay: Int = 0
    @Volatile private var currentDelay: Long = 0L
    @Volatile private var scanning = false
    @Volatile private var dnsStage = 0
    @Volatile private var currentTags: List<String> = emptyList()
    @Volatile private var currentHash: Int = 0
    private val delays = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // fast: skip the servers that just failed
    private val excluded = mutableSetOf<Int>()

    /** when the last server scan started; keeps the watchdog from spinning */
    @Volatile private var lastScanAt = 0L

    /** the server we are deliberately staying on, and since when */
    @Volatile private var pinnedTag = ""
    @Volatile private var pinnedAt = 0L

    /** one list download at a time */
    @Volatile private var refreshing = false
    @Volatile private var lastRefreshAttemptAt = 0L
    private lateinit var recovery: RecoveryPolicy
    private var pendingTag = ""
    private var windowStart = 0
    private var availableCount = 0
    // emergency: rotate the order on every retry
    private var emergencyShift = 0
    private var pinnedIndex = 0

    override fun onCreate() {
        super.onCreate()
        recovery = RecoveryPolicy(Prefs.dnsServer(this))
        platform = BoxPlatform(this).apply {
            protector = { fd -> protect(fd) }
            tunOpener = { options -> makeTun(options) }
            underlyingSetter = { net -> runCatching { setUnderlyingNetworks(if (net == null) null else arrayOf(net)) } }
        }
        runCatching {
            Libbox.setup(
                SetupOptions().apply {
                    basePath = filesDir.absolutePath
                    workingPath = filesDir.absolutePath
                    tempPath = cacheDir.absolutePath
                    fixAndroidStack = true
                    debug = false
                    logMaxLines = 300
                    appVersion = "2.0"
                }
            )
            Core.log("sing-box core ${Libbox.version()} ready")
        }.onFailure { Core.log("core setup failed: ${it.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopping = true
            scope.launch { teardown(); stopSelf() }
            return START_NOT_STICKY
        }
        alive = true
        startForeground(NOTIF_ID, buildNotification("Connecting…"))
        if (!starting && server == null) {
            starting = true
            stopping = false
            Core.update { it.copy(busy = true, message = "Connecting…") }
            scope.launch { startCore() }
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- core start
    private suspend fun startCore() {
        try {
            mode = Prefs.mode(this)
            pinnedIndex = Prefs.pinnedIndex(this)
            val aggressive = Prefs.aggressive(this)
            val own = Prefs.ownLink(this).ifBlank { null }
            val dnsProfile = own?.let { DnsTunnelProfileParser.parse(it) }
            if (own != null && listOf("masterdns://", "cottendns://", "soar://").any { own.startsWith(it, true) }) {
                check(dnsProfile != null) { "Invalid DNS tunnel profile" }
                check(dnsProfile.engine == "masterdns") { "This DNS tunnel engine is not installed" }
            }
            val imported = Subs.links(this)
            // paid/bought configs first — trusted, usually the fastest —
            // then whatever the free list holds; never a refresh can remove them
            val all = (imported + Sources.loadLinks(filesDir)).distinct()
            if (imported.isNotEmpty()) Core.log("imported configs in play: ${imported.size}")

            availableCount = all.size
            val picked = when (mode) {
                ConfigBuilder.MODE_STABLE -> listOfNotNull(all.getOrNull(pinnedIndex))
                else -> rotate(all, windowStart)
            }.take(40)

            if (own == null && picked.isEmpty()) {
                Core.update { it.copy(busy = false, message = "No configs — tap UPDATE") }
                stopSelf()
                return
            }

            Core.update { it.copy(mode = mode) }
            Core.log("mode $mode — ${picked.size} options${if (own != null) " + own server" else ""}")
            // Automatic resolver changes stay inside the encrypted tunnel.
            dnsStage = 0
            val config = if (dnsProfile != null && dnsProfile.engine == "masterdns") {
                val candidates = assets.open("dns/mci-resolvers.txt").bufferedReader().use { it.readText() }
                val runtime = MasterDnsRuntime(this)
                dnsRuntime = runtime
                runtime.start(dnsProfile, candidates)
                dnsActive = true
                Core.log("DNS tunnel starting — checking resolver candidates")
                ConfigBuilder.buildMasterDns(Prefs.routing(this), Prefs.appsMode(this), Prefs.apps(this), recovery.resolver)
            } else {
                dnsActive = false
                ConfigBuilder.build(
                    mode, own, picked, pinnedIndex, aggressive, dnsStage,
                    Prefs.routing(this), Prefs.appsMode(this), Prefs.apps(this),
                    recovery.resolver, Prefs.mux(this)
                )
            }

            val routeTag = org.json.JSONObject(config).getJSONObject("route").optString("final")
            check(routeTag != "direct") { "No usable proxy configuration" }
            val s = Libbox.newCommandServer(this, platform)
            s.start()
            server = s
            s.startOrReloadService(config, OverrideOptions())
            attachStatus()
            currentTags = candidateTags(config)
            if (pendingTag in currentTags) {
                val target = pendingTag
                client?.let { runCatching { it.selectOutbound(ConfigBuilder.TAG_MAIN, target) } }
            }
            pendingTag = ""
            starting = false
            Core.update { it.copy(running = true, busy = true, message = "Checking the tunnel…") }
            updateNotification("Checking…")
            currentHash = picked.joinToString("\n").hashCode()
            delays.clear()
            startWatchdog()
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            Core.log("Connect failed: ${e.message}")
            Core.update { it.copy(running = false, busy = false, message = "Failed: ${e.message}") }
            teardown()
        }
    }

    /** reloads the core with the current settings (used by failover) */
    private fun reloadCore() {
        if (startingSecond || stopping) return
        startingSecond = true
        if (pendingTag.isBlank()) {
            val selected = if (mainSelected == ConfigBuilder.TAG_AUTO) autoSelected else mainSelected
            if (selected in currentTags) pendingTag = selected
        }
        scope.launch {
            try {
                runCatching { client?.disconnect() }
                client = null
                mainSelected = ""
                autoSelected = ""
                loopJob?.cancel()
                loopJob = null
                runCatching { server?.closeService() }
                runCatching { server?.close() }
                server = null
                runCatching { dnsRuntime?.close() }
                dnsRuntime = null
                dnsActive = false
                delay(300)
                if (!stopping) startCore()
            } finally {
                startingSecond = false
            }
        }
    }

    private fun rotate(list: List<String>, shift: Int): List<String> {
        if (list.isEmpty()) return list
        val n = Math.floorMod(shift, list.size)
        return list.drop(n) + list.take(n)
    }

    // ---------------------------------------------------------------- status
    private fun attachStatus() {
        val handler = object : CommandClientHandler {
            override fun writeStatus(message: StatusMessage) {
                Core.update {
                    it.copy(
                        upSpeed = message.uplink, downSpeed = message.downlink,
                        totalUp = message.uplinkTotal, totalDown = message.downlinkTotal
                    )
                }
                notifyTraffic()
            }

            override fun writeGroups(groups: OutboundGroupIterator?) {
                val it = groups ?: return
                while (it.hasNext()) {
                    val g = it.next() ?: continue
                    when (g.tag) {
                        ConfigBuilder.TAG_MAIN -> mainSelected = g.selected
                        ConfigBuilder.TAG_AUTO -> {
                            autoSelected = g.selected
                            val items = g.items ?: continue
                            var best = 0
                            var own = 0
                            var current = 0
                            while (items.hasNext()) {
                                val item = items.next() ?: continue
                                val d = item.urlTestDelay
                                if (d > 0) delays[item.tag] = d else delays.remove(item.tag)
                                if (item.tag == ConfigBuilder.TAG_OWN) own = d
                                if (item.tag == g.selected) current = d
                                if (d > 0 && (best == 0 || d < best)) best = d
                            }
                            ownDelay = own
                            currentDelay = (if (current > 0) current else best).toLong()
                            Core.update { it.copy(delayMs = currentDelay, outbound = g.selected) }
                        }
                    }
                }
            }

            override fun clearLogs() {}
            override fun connected() {}
            override fun disconnected(error: String?) {
                Core.log("core link lost: ${error.orEmpty()}")
            }
            override fun initializeClashMode(modeList: StringIterator?, current: String?) {}
            override fun setDefaultLogLevel(level: Int) {}
            override fun updateClashMode(newMode: String?) {}
            override fun writeConnectionEvents(events: ConnectionEvents?) {}
            override fun writeLogs(logs: LogIterator?) {
                while (logs != null && logs.hasNext()) {
                    val l = logs.next() ?: continue
                    if (l.level >= 4) Core.log(l.message)
                }
            }
            override fun writeOutbounds(items: OutboundGroupItemIterator?) {}
        }

        val options = CommandClientOptions().apply {
            addCommand(Libbox.CommandStatus)
            addCommand(Libbox.CommandGroup)
            statusInterval = 1_000_000_000L
        }
        val c = Libbox.newCommandClient(handler, options)
        repeat(10) {
            if (runCatching { c.connect() }.isSuccess) {
                client = c
                return
            }
            Thread.sleep(200)
        }
        Core.log("status socket connect failed")
    }

    /** Use the actual selector members, including emergency chain tags. */
    private fun candidateTags(config: String): List<String> {
        val outbounds = org.json.JSONObject(config).getJSONArray("outbounds")
        for (i in 0 until outbounds.length()) {
            val ob = outbounds.optJSONObject(i) ?: continue
            if (ob.optString("tag") != ConfigBuilder.TAG_MAIN) continue
            val members = ob.optJSONArray("outbounds") ?: return emptyList()
            return (0 until members.length()).map { members.getString(it) }
                .filter { it != ConfigBuilder.TAG_AUTO }
        }
        return emptyList()
    }

    /**
     * Free configs die every few minutes and a server that answers from a data
     * centre is often blocked on a phone.  urltest already measured every
     * server, so the ones with a real delay are tried first, then the rest.
     * Only the servers that survive a full TLS handshake through the tunnel are
     * kept.  Switching the selector costs ~200ms; reloading the whole core cost
     * ~8s, which is why the old build felt like it was thrashing.
     */
    private suspend fun pickServer(skip: String = ""): String? {
        if (mode == ConfigBuilder.MODE_STABLE) return null
        lastScanAt = System.currentTimeMillis()
        // A refused connection on 127.0.0.1 means the core is still booting.
        // Counting that as "server dead" blacklisted the whole list in a loop.
        var ready = false
        for (i in 0 until 24) {
            if (stopping) return null
            if (Net.proxyReady()) { ready = true; break }
            delay(250)
        }
        if (!ready) {
            Core.log("core is not listening yet — waiting instead of blaming servers")
            return null
        }
        val candidates = orderedTags().let { all ->
            if (skip.isNotBlank() && all.size > 1) all.filterNot { it == skip } else all
        }
        val tags = recovery.scanBatch(candidates)
        if (tags.isEmpty()) return null
        scanning = true
        Core.log("scanning ${tags.size} servers…")
        try {
            for ((i, tag) in tags.withIndex()) {
                if (stopping) return null
                // selectOutbound returns Unit, so success (not a value) is what counts
                val c = client
                val pinned = c != null && runCatching { c.selectOutbound(ConfigBuilder.TAG_MAIN, tag) }.isSuccess
                if (!pinned && i == 0) Core.log("cannot pin servers — selector has no members")
                delay(150)
                // Bound each candidate's first pass. Alternate destinations so
                // one blocked probe provider doesn't reject the whole list.
                if (pinned && (Net.tlsProbe(3_000, i, 1) || Net.tunnelDnsProbe(3_000, i, 1))) {
                    Core.log("✓ $tag (${i + 1}/${tags.size}, ${delays[tag] ?: 0}ms)")
                    return tag
                }
                if (i < 8) Core.log("✗ $tag (${i + 1}/${tags.size})")
                if (i == 0 && Net.lastError.isNotBlank()) Core.log("probe says: ${Net.lastError}")
                if (i == 0 && tags.size > 1 && !Net.proxyReady()) {
                    Core.log("core went away mid-scan — will retry")
                    return null
                }
            }
        } finally {
            scanning = false
        }
        return null
    }

    private fun orderedTags(): List<String> {
        val known = if (Prefs.goodHash(this) == currentHash)
            Prefs.goodTags(this).split(',').filter { it.isNotBlank() && it in currentTags }
        else emptyList()
        val alive = currentTags.filter { (delays[it] ?: 0) > 0 }.sortedBy { delays[it] ?: Int.MAX_VALUE }
        val rest = currentTags.filter { (delays[it] ?: 0) <= 0 }
        val preferred = listOf(pinnedTag, Prefs.lastTag(this))
            .filter { it.isNotBlank() && it in currentTags }
        return (preferred + known + alive + rest).distinct()
    }

    /** Remembers the servers that proved themselves, so the next connect is instant. */
    private fun rememberGood(tag: String) {
        if (!tag.startsWith("s")) return
        val old = if (Prefs.goodHash(this) == currentHash)
            Prefs.goodTags(this).split(',').filter { it.isNotBlank() } else emptyList()
        val next = (listOf(tag) + old).distinct().take(6)
        Prefs.setGood(this, next.joinToString(","), currentHash)
    }

    private fun online(tag: String?) {
        val wasOnline = Core.state.value.message.startsWith("Online")
        if (tag != null && tag in currentTags) {
            rememberGood(tag)
            // The whole point of "sticky": once a server has carried real traffic
            // we select THAT server, not the urltest group, so sing-box stops
            // re-ranking every minute and the IP stays put.
            if (Prefs.sticky(this)) {
                val c = client
                val ok = c != null && runCatching {
                    c.selectOutbound(ConfigBuilder.TAG_MAIN, tag)
                }.isSuccess
                if (ok) {
                    pinnedTag = tag
                    pinnedAt = System.currentTimeMillis()
                    Prefs.setLastTag(this, tag)
                    Core.log("staying on $tag — it moves only if it dies")
                }
            }
        }
        val label = when (mode) {
            ConfigBuilder.MODE_STABLE -> "Online — locked to one server"
            ConfigBuilder.MODE_EMERGENCY -> "Online — emergency mode"
            else -> "Online"
        }
        Core.update { it.copy(busy = false, message = label) }
        updateNotification(label)
        if (!wasOnline) Core.log("online${if (tag != null) " via $tag" else ""} · DNS ${recovery.resolver}")
    }

    /**
     * Refresh at a bounded rate while retaining the last usable list. Scheduled
     * server collection can be delayed; it is not assumed to run on time.
     */
    private fun autoRefreshAndRetry() {
        // A failing list download must not discard the offline cache.
        val code = Prefs.subKey(this)
        val free = Prefs.freeMode(this)
        val bases = Endpoint.load(this)
        if (!free) {
            if (code.isBlank()) {
                fail("Enter your subscription code (menu ☰)")
                return
            }
            if (bases.isEmpty()) {
                fail("App is not set up — contact the seller")
                return
            }
            if (!Gate.canStart(this)) {
                fail("Your code is not active — check it in the app")
                return
            }
        }
        if (refreshing) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastRefreshAttemptAt > 0 && now - lastRefreshAttemptAt < 4 * 60_000) return
        lastRefreshAttemptAt = now
        refreshing = true
        scope.launch {
            try {
            Core.log("nothing works — pulling a fresh list…")
            var links = emptyList<String>()
            if (free) {
                for (base in bases) {
                    links = runCatching { Sources.fetchLocked(Endpoint.free(base)) { Core.log(it) } }
                        .getOrElse { emptyList() }
                    if (links.isNotEmpty()) {
                        Core.log("free list from $base")
                        break
                    }
                }
                if (links.isEmpty())
                    links = Sources.fetchPublicFallback { Core.log(it) }
            } else {
                links = runCatching { Sources.fetchLocked(Endpoint.sub(bases.first(), code)) { Core.log(it) } }
                    .getOrNull()
                    .orEmpty()
            }
            if (stopping) { refreshing = false; return@launch }
            if (links.isEmpty()) {
                refreshing = false
                if (!Core.state.value.message.startsWith("Online"))
                    fail("No usable update — retrying cached servers")
                return@launch
            }
            val merged = (links + Sources.loadLinks(filesDir)).distinct().take(200)
            if (merged == Sources.loadLinks(filesDir)) {
                refreshing = false
                Core.log("list unchanged — continuing with cached servers")
                return@launch
            }
            pendingTag = "" // tags may refer to different links after a refresh
            currentTags = emptyList()
            mainSelected = ""
            autoSelected = ""
            windowStart = 0
            Sources.save(filesDir, merged)
            Prefs.setLastRefresh(this@PvVpnService, System.currentTimeMillis())
            Prefs.setDnsStage(this@PvVpnService, 0)
            Core.log("${links.size} fresh configs — retrying")
            excluded.clear()
            delays.clear()
            refreshing = false
            reloadCore()
            } catch (e: Exception) {
                if (!stopping) Core.log("server update failed: ${e.javaClass.simpleName}")
            } finally {
                refreshing = false
            }
        }
    }

    private fun fail(label: String) {
        Core.update { it.copy(busy = false, message = label) }
        updateNotification(label)
        Core.log(label)
    }

    // ---------------------------------------------------------------- watchdog
    /** One recovery loop owns verification, resolver changes and server scans. */
    private fun startWatchdog() {
        loopJob?.cancel()
        loopJob = scope.launch {
            delay(1_500)
            while (isActive && !stopping) {
                if (dnsActive && dnsRuntime?.alive() != true) {
                    Core.log("DNS tunnel engine stopped — no connection")
                    fail("DNS tunnel unavailable")
                    return@launch
                }
                if (!Net.proxyReady()) {
                    if (recovery.failed()) {
                        recovery.clearFailures()
                        Core.log("local VPN core is not responding — restarting")
                        reloadCore()
                        return@launch
                    }
                    delay(4_000)
                    continue
                }

                if (Net.tunnelDnsProbe(4_000)) {
                    recovery.healthy()
                    val tag = if (mainSelected == ConfigBuilder.TAG_AUTO) autoSelected else mainSelected
                    if (!Core.state.value.message.startsWith("Online")) online(tag.ifBlank { null })
                    delay(12_000)
                    continue
                }

                if (!recovery.failed()) { delay(4_000); continue }
                recovery.clearFailures()
                Core.update { it.copy(busy = false, message = "Checking connection…") }
                updateNotification("Checking connection…")

                // MasterDNS itself tests and rotates the resolver pool. Never
                // replace its profile with unrelated free servers on failure.
                if (dnsActive) {
                    delay(12_000)
                    continue
                }
                val relayWorks = Net.tlsProbe(4_000)
                if (relayWorks) {
                    val next = recovery.nextResolver()
                    if (next != null) {
                        Core.log("DNS test failed — trying encrypted DNS $next through the tunnel")
                        reloadCore()
                        return@launch
                    }
                }

                if (mode == ConfigBuilder.MODE_STABLE) {
                    Core.log("selected server is unavailable — retrying it")
                    recovery.newServer()
                    reloadCore()
                    return@launch
                }

                val previous = if (mainSelected == ConfigBuilder.TAG_AUTO) autoSelected else mainSelected
                val next = pickServer(if (relayWorks) previous else "")
                if (stopping) return@launch
                if (next != null) {
                    val oldDns = recovery.resolver
                    pendingTag = next
                    recovery.newServer()
                    Core.log("testing another path: $next")
                    if (oldDns != recovery.resolver) {
                        reloadCore()
                        return@launch
                    }
                    pendingTag = "" // no restart; the selector is already set
                    // Do not claim success until the next complete HTTPS probe.
                    delay(1_000)
                } else {
                    Core.log("no verified path in this batch — retaining cached servers")
                    if (recovery.consumeScanCycle() && availableCount > 40) {
                        windowStart = (windowStart + 40) % availableCount
                        pendingTag = ""
                        currentTags = emptyList()
                        recovery.newServer()
                        Core.log("trying the next cached server batch")
                        reloadCore()
                        return@launch
                    }
                    autoRefreshAndRetry()
                    delay(12_000)
                }
            }
        }
    }

    private fun teardown() {
        stopping = true
        starting = false
        dnsActive = false
        runCatching { dnsRuntime?.close() }
        dnsRuntime = null
        loopJob?.cancel()
        loopJob = null
        runCatching { client?.disconnect() }
        client = null
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        server = null
        runCatching { tunPfd?.close() }
        tunPfd = null
        alive = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        Core.update { it.copy(running = false, busy = false, message = "Disconnected", upSpeed = 0, downSpeed = 0) }
    }

    fun stopEverything() {
        scope.launch { teardown(); stopSelf() }
    }

    /**
     * onRevoke means the system took the tunnel away from us: either the user
     * cleared the VPN permission, or another VPN app asked for the tunnel and
     * Android let it win. Either way the tunnel is already gone, so we must not
     * leave the UI showing "Online" over a dead pipe.
     */
    override fun onRevoke() {
        Core.log("VPN taken away by the system or another VPN app")
        Core.update {
            it.copy(running = false, busy = false, delayMs = 0,
                message = "VPN was taken over by another app - tap START")
        }
        stopEverything()
    }

    override fun onDestroy() {
        teardown()
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- TUN
    private fun makeTun(options: TunOptions): Int {
        if (prepare(this) != null) throw IllegalStateException("no VPN permission")
        val builder = Builder()
            .setSession("Jungle VPN")
            .setMtu(options.mtu)
            .setMetered(false)

        var has4 = false
        var has6 = false
        val v4 = options.inet4Address
        while (v4.hasNext()) v4.next()?.let { builder.addAddress(it.address(), it.prefix()); has4 = true }
        val v6 = options.inet6Address
        while (v6.hasNext()) v6.next()?.let { builder.addAddress(it.address(), it.prefix()); has6 = true }

        var dnsCount = 0
        var routeCount = 0
        if (options.autoRoute) {
            if (options.dnsMode.value != Libbox.DNSModeDisabled) {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) dns.next()?.let { builder.addDnsServer(it); dnsCount++ }
            }
            if (dnsCount == 0) {
                // the phone must never be left without a resolver
                builder.addDnsServer("1.1.1.1")
                builder.addDnsServer("8.8.8.8")
                dnsCount = 2
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val r4 = options.inet4RouteAddress
                while (r4.hasNext()) r4.next()?.let { builder.addRoute(it.toIpPrefix()); routeCount++ }
                val r6 = options.inet6RouteAddress
                while (r6.hasNext()) r6.next()?.let { builder.addRoute(it.toIpPrefix()); routeCount++ }
                val x4 = options.inet4RouteExcludeAddress
                while (x4.hasNext()) x4.next()?.let { runCatching { builder.excludeRoute(it.toIpPrefix()) } }
                val x6 = options.inet6RouteExcludeAddress
                while (x6.hasNext()) x6.next()?.let { runCatching { builder.excludeRoute(it.toIpPrefix()) } }
            } else {
                val r4 = options.inet4RouteRange
                while (r4.hasNext()) r4.next()?.let { builder.addRoute(it.address(), it.prefix()); routeCount++ }
                val r6 = options.inet6RouteRange
                while (r6.hasNext()) r6.next()?.let { builder.addRoute(it.address(), it.prefix()); routeCount++ }
            }

            // The fix: take every IPv4 packet no matter what the core handed us.
            // On Android 12 and older an empty route list leaves the VPN icon on
            // screen while no app traffic ever enters the tunnel.
            builder.addRoute("0.0.0.0", 0)
            if (has6) builder.addRoute("::", 0)

            val includes = mutableListOf<String>()
            val include = options.includePackage
            while (include.hasNext()) include.next()?.let { includes += it }
            if (includes.isEmpty()) {
                val exclude = options.excludePackage
                while (exclude.hasNext()) {
                    runCatching { builder.addDisallowedApplication(exclude.next()) }
                        .onFailure { if (it !is PackageManager.NameNotFoundException) throw it }
                }
                // our own app stays outside the tunnel, so the health probe and
                // the download never travel through the tunnel they are testing
                runCatching { builder.addDisallowedApplication(packageName) }
            } else {
                includes.forEach {
                    runCatching { builder.addAllowedApplication(it) }
                        .onFailure { if (it !is PackageManager.NameNotFoundException) throw it }
                }
            }
        }

        runCatching { tunPfd?.close() }
        tunPfd = null
        val pfd = builder.establish() ?: throw IllegalStateException("could not build the VPN interface")
        tunPfd = pfd
        // the default routes are ours, not the core's: count what is really installed
        val realRoutes = if (options.autoRoute) routeCount + 1 + (if (has6) 1 else 0) else routeCount
        Core.log("tun ready · dns=$dnsCount routes=$realRoutes v4=$has4 v6=$has6")
        return pfd.fd
    }

    // only reached on Android 13+, where Builder.addRoute takes an IpPrefix
    private fun RoutePrefix.toIpPrefix() = IpPrefix(InetAddress.getByName(address()), prefix())

    // ---------------------------------------------------------------- notification
    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VPN status", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, Class.forName("com.personalvpn.free.MainActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, PvVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("Jungle VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stop)
            .setOngoing(true)
            .build()
    }

    /** live traffic in the shade, refreshed at most every 2 s */
    @Volatile private var lastNotifAt = 0L
    private fun notifyTraffic() {
        val now = System.currentTimeMillis()
        if (now - lastNotifAt < 2000) return
        lastNotifAt = now
        val s = Core.state.value
        if (!s.running) return
        val server = s.outbound.ifBlank { "auto" }
        val text = "↓ ${human(s.downSpeed)}  ↑ ${human(s.upSpeed)}  ·  $server"
        updateNotification(text)
    }

    private fun human(b: Long): String {
        val kb = b / 1024.0
        return if (kb < 1024) String.format("%.0f KB/s", kb) else String.format("%.1f MB/s", kb / 1024)
    }

    private fun updateNotification(text: String) {
        runCatching {
            (getSystemService(NotificationManager::class.java)).notify(NOTIF_ID, buildNotification(text))
        }
    }

    // ---------------------------------------------------------------- CommandServerHandler
    override fun serviceStop() {
        Core.log("core asked to stop")
        stopEverything()
    }

    override fun serviceReload() {}
    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String?) { if (message != null) Log.d(TAG, message) }
    override fun connectSSHAgent(): Int = -1

    companion object {
        const val ACTION_STOP = "com.personalvpn.free.STOP"

        /**
         * Nothing is hard-coded here any more. The only address the app knows
         * is in assets/endpoint.txt (the seller's Worker), and every request
         * to it carries the customer's code — see core/Endpoint.kt.
         */

        /** true while the service is up; the Quick Settings tile reads this */
        @Volatile var alive = false
        private const val TAG = "PvVpnService"
        private const val CHANNEL_ID = "vpn_status"
        private const val NOTIF_ID = 1001
        private const val STOP_FOREGROUND_REMOVE = 1

        fun start(ctx: android.content.Context) {
            val i = Intent(ctx, PvVpnService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: android.content.Context) {
            ctx.startService(Intent(ctx, PvVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}
