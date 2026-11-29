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
    const val TAG_MAIN = "main"
    const val TAG_AUTO = "auto"
    private const val TEST_URL = "http://cp.cloudflare.com/generate_204"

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
        val tls = copy.optJSONObject("tls") ?: return copy
        if (!tls.optBoolean("enabled")) return copy
        tls.put("record_fragment", true)          // works on every platform
        if (aggressive) {                          // splits the ClientHello harder
            tls.put("fragment", true)
            tls.put("fragment_fallback_delay", "300ms")
        }
        return copy
    }

    private fun chained(ob: JSONObject, detour: String, tag: String): JSONObject {
        val copy = JSONObject(ob.toString())
        copy.put("detour", detour)
        copy.put("tag", tag)
        return copy
    }

    private fun dns(finalTag: String): JSONObject = JSONObject()
        .put("servers", JSONArray()
            .put(JSONObject().put("type", "local").put("tag", "dns-local"))
            .put(JSONObject().put("type", "https").put("tag", "dns-remote")
                .put("server", "1.1.1.1").put("path", "/dns-query").put("detour", finalTag)))
        .put("final", "dns-remote")

    private fun inbounds(): JSONArray = JSONArray()
        // TUN: everything on the phone goes through us
        .put(JSONObject()
            .put("type", "tun").put("tag", "tun-in")
            .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 9000).put("auto_route", true).put("strict_route", false)
            .put("stack", "gvisor"))
        // local mixed port: health probe, exit-IP readout, and other apps
        .put(JSONObject()
            .put("type", "mixed").put("tag", "mixed-in")
            .put("listen", "127.0.0.1").put("listen_port", MIXED_PORT))

    private fun wrap(outbounds: JSONArray, finalTag: String): String = JSONObject()
        .put("log", JSONObject().put("level", "info").put("timestamp", true))
        .put("dns", dns(finalTag))
        .put("inbounds", inbounds())
        .put("outbounds", outbounds)
        .put("route", JSONObject()
            .put("default_domain_resolver", "dns-local")
            .put("auto_detect_interface", true)
            .put("rules", JSONArray()
                .put(JSONObject().put("action", "sniff"))
                // every DNS query goes through the tunnel: no poisoned answers
                .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
                .put(JSONObject().put("action", "resolve")))
            .put("final", finalTag))
        .toString()

    private fun selector(members: JSONArray, defaultTag: String): JSONObject = JSONObject()
        .put("type", "selector").put("tag", TAG_MAIN)
        .put("outbounds", members).put("default", defaultTag)
        .put("interrupt_exist_connections", true)

    private fun urltest(members: JSONArray, tolerance: Int): JSONObject = JSONObject()
        .put("type", "urltest").put("tag", TAG_AUTO)
        .put("outbounds", members).put("url", TEST_URL)
        .put("interval", "1m").put("tolerance", tolerance)
        .put("interrupt_exist_connections", true)

    // -------------------------------------------------------------------- modes
    fun build(
        mode: String,
        ownLink: String?,
        candidates: List<String>,
        pinnedIndex: Int = 0,
        aggressive: Boolean = false
    ): String {
        val own = ownLink?.takeIf { it.isNotBlank() }?.let { tagged(TAG_OWN, it) }

        if (mode == MODE_STABLE) {
            val link = candidates.getOrNull(pinnedIndex) ?: candidates.firstOrNull()
                ?: return emptySafe(own)
            val pinned = tagged("p0", link) ?: return emptySafe(own)
            val list = JSONArray()
            if (own != null) list.put(own)
            list.put(pinned)
            list.put(JSONObject().put("type", "direct").put("tag", "direct"))
            return wrap(list, if (own != null) TAG_OWN else "p0")
        }

        if (mode == MODE_EMERGENCY) return buildEmergency(own, candidates, aggressive)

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
                outbounds.put(it)
                members.put(tag)
            }
        }
        if (members.length() == 0) return emptySafe(own)

        outbounds.put(urltest(members, 25))
        val selMembers = JSONArray()
        if (own != null) selMembers.put(TAG_OWN)
        selMembers.put(TAG_AUTO)
        outbounds.put(selector(selMembers, if (own != null) TAG_OWN else TAG_AUTO))
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return wrap(outbounds, TAG_MAIN)
    }

    private fun buildEmergency(own: JSONObject?, candidates: List<String>, aggressive: Boolean): String {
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
        if (members.length() == 0) return emptySafe(own)

        outbounds.put(urltest(members, 100))
        val selMembers = JSONArray()
        if (own != null) selMembers.put(TAG_OWN)
        selMembers.put(TAG_AUTO)
        outbounds.put(selector(selMembers, if (own != null) TAG_OWN else TAG_AUTO))
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return wrap(outbounds, TAG_MAIN)
    }

    /** Nothing to route with: still produce a valid config (direct only). */
    private fun emptySafe(own: JSONObject?): String {
        val list = JSONArray()
        if (own != null) list.put(own)
        list.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return wrap(list, if (own != null) TAG_OWN else "direct")
    }
}
