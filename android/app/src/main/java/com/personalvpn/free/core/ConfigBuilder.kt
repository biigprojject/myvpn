package com.personalvpn.free.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the sing-box config for the three modes.
 *
 *  fast       every server in one urltest group -> sing-box always uses the
 *             fastest healthy one and re-measures every minute
 *  stable     exactly one server, pinned: no switching, IP stays put
 *  emergency  TLS fragmentation + double-hop chains + DNS forced through the
 *             tunnel; slower, but it survives heavy filtering
 */
object ConfigBuilder {

    const val MIXED_PORT = 2080
    const val TAG_OWN = "own"
    const val TAG_DNS_LOCAL = "dns-local"
    const val TAG_DNS_REMOTE = "dns-remote"
    const val DNS_STAGES = 3
    const val TAG_MAIN = "main"
    const val TAG_AUTO = "auto"
    private const val TEST_URL = "https://cp.cloudflare.com/generate_204"

    /** 0..2, raised by the service when handshakes keep dying on this network */
    @Volatile var fragBoost = 0

    const val MODE_FAST = "fast"
    const val MODE_STABLE = "stable"
    const val MODE_EMERGENCY = "emergency"

    // ------------------------------------------------------------------ helpers
    private fun tagged(tag: String, link: String): JSONObject? {
        val ob = LinkParser.toOutbound(link, tag) ?: return null
        ob.put("tag", tag)
        return ob
    }

    private fun frag(ob: JSONObject, aggressive: Boolean): JSONObject {
        val copy = JSONObject(ob.toString())
        // TLS record fragmentation applies to stream TLS, not QUIC over UDP.
        if (copy.optString("type") in setOf("hysteria2", "tuic")) return copy
        val tls = copy.optJSONObject("tls") ?: return copy
        if (!tls.optBoolean("enabled")) return copy
        // fragBoost climbs when this network keeps eating handshakes (see
        // PvVpnService.noteFailure): 1 = split the ClientHello, 2 = split sooner.
        tls.put("record_fragment", true)          // works on every platform
        if (aggressive || fragBoost >= 1) {                          // splits the ClientHello harder
            tls.put("fragment", true)
            tls.put("fragment_fallback_delay", if (aggressive || fragBoost >= 2) "100ms" else "300ms")
        }
        return copy
    }

    private fun chained(ob: JSONObject, detour: String, tag: String): JSONObject {
        val copy = JSONObject(ob.toString())
        copy.put("detour", detour)
        copy.put("tag", tag)
        return copy
    }

    /**
     * Name resolution, in three escalating stages.  Stage 0 encrypts DNS and
     * sends it through the tunnel (best: no poisoning).  Stage 1 does the same
     * over the phone's own network.  Stage 2 simply asks the phone's resolver.
     * The service walks the ladder until names resolve again.
     */
    private fun dns(finalTag: String, stage: Int, server: String = "cf"): JSONObject {
        val effStage = if (server == "local") 2 else stage
        val ip = when (server) {
            "google" -> "8.8.8.8"
            "quad9" -> "9.9.9.9"
            else -> "1.1.1.1"
        }
        val servers = JSONArray()
        servers.put(JSONObject().put("type", "local").put("tag", TAG_DNS_LOCAL))
        if (effStage <= 1) {
            val remote = JSONObject()
                .put("type", "https").put("tag", TAG_DNS_REMOTE)
                .put("server", ip).put("path", "/dns-query")
            if (effStage == 0) remote.put("detour", finalTag)
            servers.put(remote)
        }
        return JSONObject()
            .put("servers", servers)
            .put("final", if (effStage <= 1) TAG_DNS_REMOTE else TAG_DNS_LOCAL)
    }

    /** 3 Pro: multiplexing — several streams over one TCP/TLS connection */
    private fun applyMux(outbounds: JSONArray) {
        for (i in 0 until outbounds.length()) {
            val ob = outbounds.optJSONObject(i) ?: continue
            if (!ob.has("server") || ob.optString("type") in setOf("hysteria2", "tuic")) continue
            ob.put("multiplex", JSONObject()
                .put("enabled", true).put("protocol", "smux")
                .put("max_connections", 4).put("min_streams", 2)
                .put("max_streams", 4).put("padding", true))
        }
    }

    private fun inbounds(appsMode: String = "off", apps: List<String> = emptyList()): JSONArray {
        val tun = JSONObject()
            .put("type", "tun").put("tag", "tun-in")
            .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 1500).put("auto_route", true).put("strict_route", false)
            .put("stack", "gvisor")
            .put("endpoint_independent_nat", true)
            .put("udp_timeout", "5m")
        // 3 Pro: per-app proxy. "allow" = only these apps use the tunnel,
        // "deny" = these apps stay on the normal internet.
        if (appsMode != "off" && apps.isNotEmpty()) {
            val arr = JSONArray()
            apps.forEach { arr.put(it) }
            tun.put(if (appsMode == "allow") "include_package" else "exclude_package", arr)
        }
        return JSONArray()
            .put(tun)
            // local mixed port: health probe, exit-IP readout, and other apps
            .put(JSONObject()
                .put("type", "mixed").put("tag", "mixed-in")
                .put("listen", "127.0.0.1").put("listen_port", MIXED_PORT))
    }

    private fun wrap(
        outbounds: JSONArray,
        finalTag: String,
        stage: Int,
        routing: String = "all",
        appsMode: String = "off",
        apps: List<String> = emptyList(),
        dnsServer: String = "cf",
        mux: Boolean = false
    ): String {
        if (mux) applyMux(outbounds)
        val rules = JSONArray()
            .put(JSONObject().put("action", "sniff"))
            // every DNS query goes through the tunnel: no poisoned answers
            .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(JSONObject().put("action", "resolve"))
        val route = JSONObject()
            .put("default_domain_resolver", TAG_DNS_LOCAL)
            .put("auto_detect_interface", true)
        // 3 Pro routing: keep local / Iranian traffic on the normal internet
        if (routing == "bypasslan") {
            rules.put(JSONObject().put("ip_is_private", true).put("action", "route").put("outbound", "direct"))
        } else if (routing == "bypassiran") {
            rules.put(JSONObject().put("ip_is_private", true).put("action", "route").put("outbound", "direct"))
            rules.put(JSONObject().put("rule_set", JSONArray().put("geoip-ir").put("geosite-ir"))
                .put("action", "route").put("outbound", "direct"))
            route.put("rule_set", JSONArray()
                .put(JSONObject().put("type", "remote").put("tag", "geoip-ir").put("format", "binary")
                    .put("url", "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geoip-ir.srs")
                    .put("download_detour", finalTag))
                .put(JSONObject().put("type", "remote").put("tag", "geosite-ir").put("format", "binary")
                    .put("url", "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-ir.srs")
                    .put("download_detour", finalTag)))
        }
        route.put("rules", rules).put("final", finalTag)
        return JSONObject()
            .put("log", JSONObject().put("level", "info").put("timestamp", true))
            .put("dns", dns(finalTag, stage, dnsServer))
            .put("inbounds", inbounds(appsMode, apps))
            .put("outbounds", outbounds)
            .put("route", route)
            .toString()
    }

    private fun selector(members: JSONArray, defaultTag: String): JSONObject = JSONObject()
        .put("type", "selector").put("tag", TAG_MAIN)
        .put("outbounds", members).put("default", defaultTag)
        .put("interrupt_exist_connections", true)

    private fun urltest(members: JSONArray, tolerance: Int): JSONObject = JSONObject()
        .put("type", "urltest").put("tag", TAG_AUTO)
        .put("outbounds", members).put("url", TEST_URL)
        .put("interval", "15s").put("tolerance", tolerance)
        // never chop streams that are already flowing because the probe flipped
        .put("interrupt_exist_connections", false)

    /** Route the device through the local MasterDNS SOCKS endpoint. */
    internal fun buildMasterDns(routing: String, appsMode: String, apps: List<String>, dnsServer: String): String {
        val endpoint = JSONObject().put("type", "socks").put("tag", "dns-path")
            .put("server", "127.0.0.1").put("server_port", MasterDnsConfig.SOCKS_PORT).put("version", "5")
        val members = JSONArray().put("dns-path")
        val outbounds = JSONArray().put(endpoint).put(selector(members, "dns-path"))
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
        // Mux and stream TLS fragmentation are not applied to this local hop.
        return wrap(outbounds, TAG_MAIN, 0, routing, appsMode, apps, dnsServer, false)
    }

    // -------------------------------------------------------------------- modes
    fun build(
        mode: String,
        ownLink: String?,
        candidates: List<String>,
        pinnedIndex: Int = 0,
        aggressive: Boolean = false,
        dnsStage: Int = 0,
        routing: String = "all",
        appsMode: String = "off",
        apps: List<String> = emptyList(),
        dnsServer: String = "cf",
        mux: Boolean = false
    ): String {
        val own = ownLink?.takeIf { it.isNotBlank() }?.let { tagged(TAG_OWN, it) }

        if (mode == MODE_STABLE) {
            val link = candidates.getOrNull(pinnedIndex) ?: candidates.firstOrNull()
                ?: return emptySafe(own, dnsStage, routing, appsMode, apps, dnsServer, mux)
            val pinned = tagged("p0", link) ?: return emptySafe(own, dnsStage, routing, appsMode, apps, dnsServer, mux)
            val list = JSONArray()
            if (own != null) list.put(if (aggressive) frag(own, true) else own)
            list.put(if (aggressive) frag(pinned, true) else pinned)
            list.put(JSONObject().put("type", "direct").put("tag", "direct"))
            return wrap(list, if (own != null) TAG_OWN else "p0", dnsStage, routing, appsMode, apps, dnsServer, mux)
        }

        if (mode == MODE_EMERGENCY) return buildEmergency(own, candidates, aggressive, dnsStage, routing, appsMode, apps, dnsServer, mux)

        // ---- fast
        val outbounds = JSONArray()
        val members = JSONArray()
        if (own != null) {
            outbounds.put(own)
            members.put(TAG_OWN)
        }
        candidates.forEachIndexed { i, link ->
            val tag = "s$i"
            tagged(tag, link)?.let {
                // Preserve the server's normal transport in fast mode. Optional
                // fragmentation can affect compatibility; emergency mode uses it.
                outbounds.put(if (aggressive) frag(it, true) else it)
                members.put(tag)
            }
        }
        if (members.length() == 0) return emptySafe(own, dnsStage, routing, appsMode, apps, dnsServer, mux)

        outbounds.put(urltest(members, 50))
        // every server is a member, so the app can pin one by hand; the urltest
        // group stays in the list and is still the default
        val selMembers = JSONArray()
        for (i in 0 until members.length()) selMembers.put(members.getString(i))
        selMembers.put(TAG_AUTO)
        outbounds.put(selector(selMembers, if (own != null) TAG_OWN else TAG_AUTO))
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return wrap(outbounds, TAG_MAIN, dnsStage, routing, appsMode, apps, dnsServer, mux)
    }

    private fun buildEmergency(
        own: JSONObject?,
        candidates: List<String>,
        aggressive: Boolean,
        dnsStage: Int,
        routing: String = "all",
        appsMode: String = "off",
        apps: List<String> = emptyList(),
        dnsServer: String = "cf",
        mux: Boolean = false
    ): String {
        val outbounds = JSONArray()
        val members = JSONArray()

        val fragList = candidates.mapIndexedNotNull { i, link ->
            tagged("s$i", link)?.let { "s$i" to frag(it, aggressive) }
        }.take(10)

        if (own != null) {
            outbounds.put(frag(own, aggressive))
            members.put(TAG_OWN)
        }
        fragList.forEach { (tag, ob) ->
            outbounds.put(ob)
            members.put(tag)
        }
        // double hop: a working server becomes the transport to the next one
        val top = fragList.take(4)
        top.forEachIndexed { i, (tagA, obA) ->
            val transport = fragList.getOrNull(fragList.size - 1 - i)?.first
            val detour = if (i == 0 && own != null) TAG_OWN else transport
            if (detour == null || detour == tagA) return@forEachIndexed
            outbounds.put(chained(obA, detour, "chain$i"))
            members.put("chain$i")
        }
        if (members.length() == 0) return emptySafe(own, dnsStage, routing, appsMode, apps, dnsServer, mux)

        outbounds.put(urltest(members, 100))
        val selMembers = JSONArray()
        for (i in 0 until members.length()) selMembers.put(members.getString(i))
        selMembers.put(TAG_AUTO)
        outbounds.put(selector(selMembers, if (own != null) TAG_OWN else TAG_AUTO))
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return wrap(outbounds, TAG_MAIN, dnsStage, routing, appsMode, apps, dnsServer, mux)
    }

    /** Nothing to route with: still produce a valid config (direct only). */
    private fun emptySafe(
        own: JSONObject?,
        stage: Int = 0,
        routing: String = "all",
        appsMode: String = "off",
        apps: List<String> = emptyList(),
        dnsServer: String = "cf",
        mux: Boolean = false
    ): String {
        val list = JSONArray()
        if (own != null) list.put(own)
        list.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return wrap(list, if (own != null) TAG_OWN else "direct", stage, routing, appsMode, apps, dnsServer, mux)
    }
}
