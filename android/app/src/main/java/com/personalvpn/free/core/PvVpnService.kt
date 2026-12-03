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
    // emergency: rotate the order on every retry
    private var emergencyShift = 0
    private var pinnedIndex = 0

    override fun onCreate() {
        super.onCreate()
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
            val imported = Subs.links(this)
            // paid/bought configs first — trusted, usually the fastest —
            // then whatever the free list holds; never a refresh can remove them
            val all = (imported + Sources.loadLinks(filesDir)).distinct()
            if (imported.isNotEmpty()) Core.log("imported configs in play: ${imported.size}")

            val picked = when (mode) {
                ConfigBuilder.MODE_STABLE -> listOfNotNull(all.getOrNull(pinnedIndex))
                ConfigBuilder.MODE_EMERGENCY -> rotate(all, emergencyShift)
                else -> all.withIndex().filterNot { it.index in excluded }.map { it.value }
            }.take(40)

            if (own == null && picked.isEmpty()) {
                Core.update { it.copy(busy = false, message = "No configs — tap UPDATE") }
                stopSelf()
                return
            }

            Core.update { it.copy(mode = mode) }
            Core.log("mode $mode — ${picked.size} options${if (own != null) " + own server" else ""}")
            dnsStage = Prefs.dnsStage(this).coerceIn(0, ConfigBuilder.DNS_STAGES - 1)
            val config = ConfigBuilder.build(
                mode, own, picked, pinnedIndex, aggressive, dnsStage,
                Prefs.routing(this), Prefs.appsMode(this), Prefs.apps(this),
                Prefs.dnsServer(this), Prefs.mux(this)
            )

            val s = Libbox.newCommandServer(this, platform)
            s.start()
            server = s
            s.startOrReloadService(config, OverrideOptions())
            attachStatus()
            starting = false
            Core.update { it.copy(running = true, busy = true, message = "Checking the tunnel…") }
            updateNotification("Checking…")
            currentTags = candidateTags(picked.size, own != null)
            currentHash = all.joinToString("\n").hashCode()
            delays.clear()
            startWatchdog()
            verifyTunnel()
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            Core.log("Connect failed: ${e.message}")
            Core.update { it.copy(running = false, busy = false, message = "Failed: ${e.message}") }
            teardown()
        }
    }

    /** reloads the core with the current settings (used by failover) */
    private fun reloadCore() {
        if (startingSecond) return
        startingSecond = true
        scope.launch {
            try {
                runCatching { client?.disconnect() }
                client = null
                loopJob?.cancel()
                loopJob = null
                runCatching { server?.closeService() }
                runCatching { server?.close() }
                server = null
                delay(300)
                startCore()
            } finally {
                startingSecond = false
            }
        }
    }

    private fun rotate(list: List<String>, shift: Int): List<String> {
        if (list.isEmpty()) return list
        val n = shift % list.size
        val (head, tail) = list.partition { list.indexOf(it) >= n }
        return tail + head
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
                                if (d > 0) delays[item.tag] = d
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

    /** Tags of the servers that went into this build, in order. */
    private fun candidateTags(count: Int, withOwn: Boolean): List<String> {
        val tags = mutableListOf<String>()
        if (withOwn) tags += ConfigBuilder.TAG_OWN
        for (i in 0 until count) tags += "s$i"
        return tags
    }

    /**
     * Free configs die every few minutes and a server that answers from a data
     * centre is often blocked on a phone.  urltest already measured every
     * server, so the ones with a real delay are tried first, then the rest.
     * Only the servers that survive a full TLS handshake through the tunnel are
     * kept.  Switching the selector costs ~200ms; reloading the whole core cost
     * ~8s, which is why the old build felt like it was thrashing.
     */
    private suspend fun pickServer(): String? {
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
        val tags = orderedTags().take(12)
        if (tags.isEmpty()) return null
        scanning = true
        Core.log("scanning ${tags.size} servers…")
        try {
            for ((i, tag) in tags.withIndex()) {
                if (stopping) return null
                // selectOutbound returns Unit, so success (not a value) is what counts
                val pinned = runCatching { client?.selectOutbound(ConfigBuilder.TAG_MAIN, tag) }.isSuccess &&
                    client != null
                if (!pinned && i == 0) Core.log("cannot pin servers — selector has no members")
                delay(150)
                if (Net.tlsProbe(4_000)) {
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

    /**
     * ONLINE is only reported after a TLS handshake and a name lookup have both
     * travelled the tunnel.  If names are the only broken part, the DNS ladder
     * is climbed and the core is reloaded once per step.
     */
    private fun verifyTunnel() {
        scope.launch {
            delay(1_500)
            if (Net.tlsProbe() && Net.tunnelDnsProbe()) {
                // autoSelected is the server that really carried this probe
                online(autoSelected.ifBlank { null })
                return@launch
            }

            // urltest measures all 27 servers in parallel; waiting for its
            // numbers turns a 40s blind scan into a 2s pick
            for (i in 1..12) {
                if (delays.values.any { it > 0 }) break
                delay(1_000)
            }
            val tag = pickServer()
            if (tag == null) {
                fail("No server works — fetching a fresh list…")
                autoRefreshAndRetry()
                return@launch
            }
            if (Net.tunnelDnsProbe()) {
                online(tag)
                return@launch
            }
            // the pipe works, names do not: climb the DNS ladder
            if (dnsStage < ConfigBuilder.DNS_STAGES - 1) {
                dnsStage += 1
                Prefs.setDnsStage(this@PvVpnService, dnsStage)
                Core.log("DNS ladder → stage $dnsStage")
                Core.update { it.copy(busy = true, message = "Trying another DNS…") }
                reloadCore()
            } else {
                fail("Tunnel up — DNS failing")
                Core.log("self test:")
                Net.selfTest().forEach { Core.log(it) }
            }
        }
    }

    private fun online(tag: String?) {
        if (tag != null) {
            rememberGood(tag)
            // The whole point of "sticky": once a server has carried real traffic
            // we select THAT server, not the urltest group, so sing-box stops
            // re-ranking every minute and the IP stays put.
            if (Prefs.sticky(this)) {
                val ok = runCatching {
                    client?.selectOutbound(ConfigBuilder.TAG_MAIN, tag)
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
        Core.log("online${if (tag != null) " via $tag" else ""} · dns stage $dnsStage")
    }

    /**
     * Nothing in the list answers.  Instead of asking the user to go and tap
     * things on GitHub, fetch a fresh list once and try again — the bot rebuilds
     * it every 15 minutes anyway.
     */
    private fun autoRefreshAndRetry() {
        // Never leave the app with nothing to try: the bot publishes a
        // pre-tested, latency-sorted list every 15 minutes.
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
        if (System.currentTimeMillis() - Prefs.lastRefresh(this) < 4 * 60_000) {
            fail("No server works — tap FULL TEST")
            return
        }
        refreshing = true
        scope.launch {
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
                if (links.isEmpty()) links = Sources.fetchPublicFallback { Core.log(it) }
            } else {
                links = runCatching { Sources.fetchLocked(Endpoint.sub(bases.first(), code)) { Core.log(it) } }
                    .getOrNull()
                    .orEmpty()
            }
            if (links.isNullOrEmpty()) {
                refreshing = false
                fail("No server works — tap FULL TEST")
                return@launch
            }
            Sources.save(filesDir, links)
            Prefs.setLastRefresh(this@PvVpnService, System.currentTimeMillis())
            Prefs.setDnsStage(this@PvVpnService, 0)
            Core.log("${links.size} fresh configs — retrying")
            excluded.clear()
            delays.clear()
            refreshing = false
            reloadCore()
        }
    }

    private fun fail(label: String) {
        Core.update { it.copy(busy = false, message = label) }
        updateNotification(label)
        Core.log(label)
    }

    // ---------------------------------------------------------------- watchdog
    private fun startWatchdog() {
        loopJob?.cancel()
        loopJob = scope.launch {
            var fails = 0
            var okStreak = 0
            var tick = 0
            val currentMode = mode
            while (isActive && !stopping) {
                delay(if (currentMode == ConfigBuilder.MODE_FAST) 3_000 else 6_000)
                if (scanning) continue
                tick++
                val alive = Net.relayProbe(if (currentMode == ConfigBuilder.MODE_FAST) 3_500 else 5_000)

                if (alive) {
                    fails = 0
                    okStreak++
                    if (tick % 4 == 0) upgradeIfFaster()
                    if (okStreak == 5 && currentMode == ConfigBuilder.MODE_FAST &&
                        !Prefs.sticky(this@PvVpnService)
                    ) excluded.clear()
                    if (okStreak >= 15 && ConfigBuilder.fragBoost > 0) {
                        ConfigBuilder.fragBoost = 0          // this network is fine again
                        Core.log("fragmentation back to normal")
                    }
                    if (tick % 5 == 0) Net.exitIp()?.let { ip -> Core.update { it.copy(exitIp = ip) } }
                    if (mainSelected == ConfigBuilder.TAG_AUTO && ownDelay > 0 &&
                        Prefs.ownLink(this@PvVpnService).isNotBlank()
                    ) {
                        runCatching { client?.selectOutbound(ConfigBuilder.TAG_MAIN, ConfigBuilder.TAG_OWN) }
                    }
                    continue
                }

                fails++
                okStreak = 0
                if (currentMode != ConfigBuilder.MODE_STABLE && ConfigBuilder.fragBoost < 2) {
                    // the next rebuild splits the ClientHello harder; costs a few ms,
                    // saves a connection that DPI keeps cutting
                    ConfigBuilder.fragBoost++
                    Core.log("handshakes dying - fragment boost ${ConfigBuilder.fragBoost}")
                }
                val needed = if (currentMode == ConfigBuilder.MODE_STABLE) 3
                    else if (Prefs.sticky(this@PvVpnService)) 3 else 2
                if (fails < needed) continue
                // never abandon a server we just attached to: mobile networks
                // drop single packets all the time, that is not a dead server
                val dwell = System.currentTimeMillis() - pinnedAt
                if (Prefs.sticky(this@PvVpnService) && pinnedAt > 0 && dwell < 45_000) {
                    Core.log("no answer ${dwell / 1000}s — holding on to $pinnedTag")
                    continue
                }
                fails = 0
                if (System.currentTimeMillis() - lastScanAt < 6_000) continue

                when (currentMode) {
                    ConfigBuilder.MODE_FAST -> {
                        // drop the server that just died and switch to a live one
                        val tag = autoSelected
                        if (tag.startsWith("s")) {
                            tag.removePrefix("s").toIntOrNull()?.let { excluded.add(it) }
                            delays.remove(tag)
                        }
                        if (excluded.size >= 30) excluded.clear()
                        if (pinnedTag.isNotBlank()) {
                            Core.log("$pinnedTag is gone — moving to the next best server")
                            pinnedTag = ""
                            pinnedAt = 0
                        } else {
                            Core.log("server died — switching…")
                        }
                        when (val next = pickServer()) {
                            null -> if (!Net.proxyReady()) reloadCore() else {
                                fail("No live server right now — searching again…")
                                autoRefreshAndRetry()
                            }
                            else -> online(next)      // pin the new server for good
                        }
                    }
                    ConfigBuilder.MODE_STABLE -> {
                        Core.log("pinned server did not answer; re-dialing the same one (IP stays)")
                        reloadCore()
                    }
                    else -> {
                        emergencyShift += 3
                        Core.log("rotating emergency path…")
                        reloadCore()
                    }
                }
            }
        }
    }

    /**
     * urltest keeps measuring every server every minute, so when another server
     * becomes clearly faster we hop to it — without a disconnect, because only
     * the selector changes.
     */
    private fun upgradeIfFaster() {
        if (scanning || stopping) return
        if (Prefs.sticky(this)) return      // user asked to stay put until it dies
        val current = autoSelected.ifEmpty { mainSelected }
        val currentDelay = delays[current] ?: 0
        val best = delays.entries
            .filter { it.value > 0 && it.key in currentTags }
            .minByOrNull { it.value } ?: return
        if (best.key == current) return
        if (currentDelay in 1..Int.MAX_VALUE && best.value > currentDelay * 0.75) return
        Core.log("faster: ${best.key} (${best.value}ms) — hopping")
        runCatching { client?.selectOutbound(ConfigBuilder.TAG_MAIN, best.key) }
    }

    private fun teardown() {
        stopping = true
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
